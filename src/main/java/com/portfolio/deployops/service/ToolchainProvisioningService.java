package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.repository.ToolchainCatalogRepository;
import com.portfolio.deployops.repository.ToolchainMaterialRepository;
import java.lang.management.ManagementFactory;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * 빌드 환경 준비 요청과 중앙 factory 생성 시도의 영속 상태기계(spec 7.2).
 *
 * <ul>
 *   <li>같은 specHash 의 검증 이미지가 있으면 trigger 0회로 재사용하고 binding 만 CAS 로 바꾼다.</li>
 *   <li>없으면 진행 중 시도를 DB UNIQUE(active_spec_hash)로 하나만 만들고 여러 프로젝트 요청을 그 시도에 붙인다.</li>
 *   <li>trigger 전에 시도·correlation(attemptId)·factory commit 을 durable 저장(SENDING)한 뒤에만 GitLab 을 부른다.
 *       응답 유실·중간 재시작이면 UNKNOWN 으로 두고 GitLab pipeline 변수(TOOLCHAIN_ATTEMPT_ID)로 찾는다. 다시 보내지 않는다.</li>
 *   <li>lease 를 가진 worker 하나만 단계를 진행하며 모든 전이는 기대 상태 + lease 소유자 CAS 다.</li>
 *   <li>완료 시 binding 은 요청 시점 generation 이 그대로일 때만 바꾼다(늦게 끝난 예전 조합이 새 선택을 덮지 않는다).</li>
 * </ul>
 */
@Slf4j
@Service
public class ToolchainProvisioningService {
    private static final Pattern IDEMPOTENCY = Pattern.compile("[A-Za-z0-9._-]{8,64}");
    private static final Set<String> PIPELINE_FAILED = Set.of("failed", "canceled", "skipped");
    static final long LEASE_SECONDS = 120;

    private final ToolchainCatalogRepository catalog;
    private final ToolchainMaterialRepository materials;
    private final ToolchainCatalogService plans;
    private final ToolchainFactoryTemplateService factory;
    private final ToolchainFactoryGateway gateway;
    private final ToolchainVerificationService verification;
    private final RunnerToolchainPreparation runners;
    private final ProjectPermissionService permissions;
    private final SystemSettingService settings;
    private final AuditLogService audit;
    private final TransactionTemplate transaction;
    private final ObjectMapper json = new ObjectMapper();
    private final String instance = ManagementFactory.getRuntimeMXBean().getName();
    private Clock clock = Clock.systemDefaultZone();
    private final java.util.concurrent.ScheduledExecutorService heartbeats = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "toolchain-lease-heartbeat"); thread.setDaemon(true); return thread;
    });
    /** 요청 커밋 뒤 시도를 바로 진행시키는 경로(운영: 비동기 executor, 시험: 직접 호출 또는 없음). */
    private Consumer<String> kick = id -> {};

    public ToolchainProvisioningService(ToolchainCatalogRepository catalog, ToolchainMaterialRepository materials,
                                        ToolchainCatalogService plans, ToolchainFactoryTemplateService factory,
                                        ToolchainFactoryGateway gateway, ToolchainVerificationService verification,
                                        RunnerToolchainPreparation runners, ProjectPermissionService permissions,
                                        SystemSettingService settings, AuditLogService audit, TransactionTemplate transaction) {
        this.catalog = catalog; this.materials = materials; this.plans = plans; this.factory = factory; this.gateway = gateway;
        this.verification = verification; this.runners = runners; this.permissions = permissions; this.settings = settings;
        this.audit = audit; this.transaction = transaction;
    }

    void setClock(Clock clock) { this.clock = clock; }

    private com.portfolio.deployops.repository.ExecutionGuardRepository executionGuard;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setExecutionGuard(com.portfolio.deployops.repository.ExecutionGuardRepository executionGuard) {
        this.executionGuard = executionGuard;
    }
    private com.portfolio.deployops.repository.UserRepository users;
    /** APPLYING 에서 요청자의 현재 역할·권한을 다시 확인할 때 쓴다(없으면 적용하지 않는다 — fail closed). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setUsers(com.portfolio.deployops.repository.UserRepository users) { this.users = users; }

    @jakarta.annotation.PreDestroy
    void stopHeartbeats() { heartbeats.shutdownNow(); }

    /** 분 단위 설정: 빈 값·숫자 아님은 기본값, 숫자만 추출해 [min, max] 로 제한한다. */
    long minutes(String key, long defaultValue, long min, long max) {
        String raw = settings.get(key, String.valueOf(defaultValue));
        String digits = raw == null ? "" : raw.replaceAll("[^0-9]", "");
        long value;
        try { value = digits.isEmpty() || digits.length() > 9 ? defaultValue : Long.parseLong(digits); }
        catch (NumberFormatException e) { value = defaultValue; }
        return Math.max(min, Math.min(max, value));
    }

    void renewLease(String id, String owner) {
        catalog.renewLease(id, owner, LocalDateTime.now(clock).plusSeconds(LEASE_SECONDS));
    }
    public void setKick(Consumer<String> kick) { this.kick = kick == null ? id -> {} : kick; }

    public record RequestForm(ToolchainCatalogService.Selection selection, String planHash, Long expectedGeneration,
                              String idempotencyKey, String reason) {}

    public record ToolchainRequestView(String requestId, Long projectId, String scopeKey, String kind, String specHash,
                                       String status, String attemptId, String attemptStatus, Long pipelineId,
                                       String verifiedImage, String runnerPreparation, String errorCode, String message,
                                       LocalDateTime createdAt, LocalDateTime finishedAt) {}

    // ---- 권한 ------------------------------------------------------------------------------------------------------

    public boolean canRequest(SecurityUserDetails user, Long projectId) {
        return user != null && ("OPERATOR".equals(user.getRole()) || "SUPER_ADMIN".equals(user.getRole()))
            && permissions.hasPermission(user, projectId, ProjectPermissionType.CI_VARIABLE_MANAGE);
    }

    // ---- 요청 ------------------------------------------------------------------------------------------------------

    public ToolchainRequestView request(Long projectId, RequestForm form, SecurityUserDetails actor) {
        if (!canRequest(actor, projectId))
            throw status(HttpStatus.FORBIDDEN, "운영자 역할과 프로젝트 CI 관리 권한(CI_VARIABLE_MANAGE)이 필요합니다.");
        if (form == null || form.selection() == null) throw status(HttpStatus.BAD_REQUEST, "준비할 조합을 선택하세요.");
        if (form.idempotencyKey() == null || !IDEMPOTENCY.matcher(form.idempotencyKey()).matches())
            throw status(HttpStatus.BAD_REQUEST, "요청 식별자(idempotencyKey)는 영문·숫자·._- 8~64자입니다.");
        String reason = form.reason() == null ? "" : form.reason().trim();
        if (reason.isEmpty() || reason.length() > 500) throw status(HttpStatus.BAD_REQUEST, "사유를 1~500자로 입력하세요.");
        ToolchainRequest previous = catalog.requestByKey(projectId, form.idempotencyKey());
        if (previous != null) {
            if (!previous.getPlanHash().equals(form.planHash()))
                throw status(HttpStatus.CONFLICT, "같은 요청 식별자로 다른 계획이 이미 요청되었습니다.");
            return view(previous);
        }
        ToolchainCatalogService.ToolchainPlan plan = plans.plan(projectId, form.selection());
        if ("BLOCKED".equals(plan.reuse()))
            throw status(HttpStatus.CONFLICT, "준비할 수 없습니다: " + String.join(" / ", plan.materialIssues()));
        if (!plan.planHash().equals(form.planHash()))
            throw status(HttpStatus.CONFLICT, "미리보기 이후 재료·선택·recipe 가 바뀌었습니다. 다시 미리보기 하세요.");
        if (form.expectedGeneration() == null || form.expectedGeneration() != plan.generation())
            throw status(HttpStatus.CONFLICT, "프로젝트 선택이 그 사이 바뀌었습니다. 다시 미리보기 하세요.");
        ToolchainSpec spec = ToolchainSpec.fromCanonicalJson(plan.canonicalSpec());
        List<ToolchainCatalogService.SelectedMaterial> selected =
            new ArrayList<>(plans.resolve(spec.family(), form.selection(), new ArrayList<>()).values());
        LocalDateTime now = LocalDateTime.now(clock);

        ToolchainRequest request = new ToolchainRequest();
        request.setId(UUID.randomUUID().toString()); request.setProjectId(projectId); request.setScopeKey(plan.scopeKey());
        request.setKind(spec.kind()); request.setSpecHash(spec.specHash()); request.setPlanHash(plan.planHash());
        request.setIdempotencyKey(form.idempotencyKey()); request.setRequesterId(actor.getId()); request.setReason(reason);
        request.setExpectedGeneration(plan.generation()); request.setCreatedAt(now);

        // MariaDB 실측(ToolchainCatalogConcurrencyTest): 없는 active_spec_hash 에 SELECT ... FOR UPDATE 를 걸면 gap lock 끼리
        // INSERT 가 교착된다. 그래서 plain read → 있으면 PK 로 행 잠금·재확인, 없으면 INSERT(UNIQUE 가 정본)하고,
        // 교착·중복·그 사이 끝난 시도는 새 트랜잭션(새 snapshot)으로 다시 시도한다.
        String attemptToKick = null;
        for (int round = 1; ; round++) {
            try {
                attemptToKick = attach(request, spec, selected, plan, projectId, actor, now);
                break;
            } catch (RetryAttach | org.springframework.dao.PessimisticLockingFailureException e) {
                if (round >= 5) throw status(HttpStatus.CONFLICT, "같은 조합 요청이 몰려 처리하지 못했습니다. 다시 요청하세요.");
            }
        }
        if (attemptToKick != null) {
            try { kick.accept(attemptToKick); } catch (RuntimeException e) { log.warn("toolchain attempt kick failed: {}", e.toString()); }
        }
        return view(catalog.request(request.getId()));
    }

    /** 경쟁으로 다시 시도해야 하는 경우(트랜잭션은 롤백된다). */
    private static final class RetryAttach extends RuntimeException {
        RetryAttach() { super(null, null, false, false); }
    }

    private String attach(ToolchainRequest request, ToolchainSpec spec, List<ToolchainCatalogService.SelectedMaterial> selected,
                          ToolchainCatalogService.ToolchainPlan plan, Long projectId, SecurityUserDetails actor, LocalDateTime now) {
        return transaction.execute(tx -> {
            ToolchainImage image = catalog.imageBySpec(spec.specHash());
            // Cached registry verification is not Runner readiness. Reuse joins a
            // durable attempt; RESOLVING adopts the image without another build.
            request.setImageId(image == null ? null : image.getId());
            ToolchainBuildAttempt attempt = catalog.activeAttempt(spec.specHash());
            if (attempt != null) {
                // PK 행 잠금: 붙는 동안 시도가 READY/FAILED 로 끝나 요청이 영영 WAITING 으로 남지 않게 한다.
                attempt = catalog.attemptForUpdate(attempt.getId());
                if (attempt == null || !spec.specHash().equals(attempt.getActiveSpecHash())) throw new RetryAttach();
            } else {
                ToolchainBuildAttempt created = new ToolchainBuildAttempt();
                created.setId(UUID.randomUUID().toString()); created.setSpecHash(spec.specHash());
                created.setActiveSpecHash(spec.specHash()); created.setFamily(spec.family().name()); created.setKind(spec.kind());
                created.setCanonicalSpec(spec.canonicalJson()); created.setMaterialsJson(json.writeValueAsString(selected));
                created.setMaterialHash(ToolchainVerificationService.materialHash(selected));
                created.setStatus("QUEUED"); created.setRequestedById(actor.getId()); created.setCreatedAt(now);
                try {
                    catalog.insertAttempt(created);
                    attempt = created;
                } catch (DuplicateKeyException e) {
                    throw new RetryAttach();   // 다른 프로젝트가 같은 조합을 먼저 시작했다 → 새 snapshot 에서 그 시도에 붙는다.
                }
            }
            request.setAttemptId(attempt.getId()); request.setStatus("WAITING");
            request.setMessage("factory 생성 대기(" + attempt.getStatus() + ")");
            catalog.insertRequest(request);
            audit.recordCurrentRequired("빌드 환경 준비 요청", "ToolchainRequest", request.getId(),
                "project=" + projectId + " scope=" + plan.scopeKey() + " spec=" + spec.specHash() + " attempt=" + attempt.getId(),
                AuditResult.SUCCESS);
            return attempt.getId();
        });
    }

    public ToolchainRequestView get(String requestId, SecurityUserDetails actor) {
        ToolchainRequest request = requestId == null ? null : catalog.request(requestId);
        if (request == null) throw status(HttpStatus.NOT_FOUND, "준비 요청을 찾을 수 없습니다.");
        if (actor == null || !permissions.hasPermission(actor, request.getProjectId(), ProjectPermissionType.PROJECT_VIEW))
            throw status(HttpStatus.NOT_FOUND, "준비 요청을 찾을 수 없습니다.");   // 다른 프로젝트 요청의 존재를 알리지 않는다.
        return view(request);
    }

    public List<ToolchainRequestView> list(Long projectId, SecurityUserDetails actor) {
        plans.assertView(actor, projectId);
        return catalog.projectRequests(projectId).stream().map(this::view).toList();
    }

    public List<Map<String, Object>> bindings(Long projectId, SecurityUserDetails actor) {
        plans.assertView(actor, projectId);
        List<Map<String, Object>> result = new ArrayList<>();
        for (ProjectToolchainBinding binding : catalog.bindings(projectId)) {
            ToolchainImage image = catalog.image(binding.getImageId());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("scopeKey", binding.getScopeKey()); row.put("kind", binding.getKind()); row.put("generation", binding.getGeneration());
            row.put("specHash", binding.getSpecHash()); row.put("reference", image == null ? null : image.reference());
            row.put("displayName", image == null ? null : image.getDisplayName()); row.put("updatedAt", binding.getUpdatedAt());
            row.put("runnerReadiness", "REQUIRES_RECHECK");
            result.add(row);
        }
        return result;
    }

    ToolchainRequestView view(ToolchainRequest request) {
        ToolchainBuildAttempt attempt = request.getAttemptId() == null ? null : catalog.attempt(request.getAttemptId());
        ToolchainImage image = request.getImageId() != null ? catalog.image(request.getImageId())
            : attempt != null && attempt.getImageId() != null ? catalog.image(attempt.getImageId()) : null;
        return new ToolchainRequestView(request.getId(), request.getProjectId(), request.getScopeKey(), request.getKind(),
            request.getSpecHash(), request.getStatus(), request.getAttemptId(), attempt == null ? null : attempt.getStatus(),
            attempt == null ? null : attempt.getPipelineId(), image == null ? null : image.reference(),
            runnerPreparation(request, attempt, image),
            request.getErrorCode() != null ? request.getErrorCode() : attempt == null ? null : attempt.getErrorCode(),
            request.getMessage() != null && !"WAITING".equals(request.getStatus()) ? request.getMessage()
                : attempt == null ? request.getMessage() : attempt.getMessage(),
            request.getCreatedAt(), request.getFinishedAt());
    }

    /**
     * 요청 단위 Runner 준비 표시. READY 요청은 적용 직전 그 프로젝트 Runner 를 다시 확인(verifyReady)했으므로 PREPARED 이다.
     * 대기 요청에는 시도 전체의 부분 성공(PARTIAL)을 그대로 보이지 않고 미확인(PENDING)으로 보여 준다.
     */
    private static String runnerPreparation(ToolchainRequest request, ToolchainBuildAttempt attempt, ToolchainImage image) {
        if ("READY".equals(request.getStatus()) && attempt != null) return "PREPARED";
        if (attempt == null) return image == null ? null : "REUSED";
        return "PARTIAL".equals(attempt.getRunnerPreparation()) || RUNNER_RETRYING.equals(attempt.getRunnerPreparation())
            ? "PENDING" : attempt.getRunnerPreparation();
    }

    // ---- 상태기계 ---------------------------------------------------------------------------------------------------

    /**
     * lease 를 얻으면 진행 가능한 단계를 이어서 처리한다. 다른 worker 가 lease 를 가지고 있으면 false.
     * 외부 호출 실패(일시)는 상태를 유지하고 다음 주기에 다시 확인한다.
     */
    public boolean advance(String attemptId) {
        String owner = instance + "#" + Thread.currentThread().getId();
        LocalDateTime now = LocalDateTime.now(clock);
        if (catalog.claim(attemptId, owner, now, now.plusSeconds(LEASE_SECONDS)) != 1) return false;
        // lease 를 잡은(커밋한) 뒤 Nexus 유지보수 guard 를 본다. 백업·복원·전환 선점은 lease 가 있는 시도를 막으므로
        // 둘 중 하나만 진행된다. 유지보수 중이면 아무 단계도 하지 않고 lease 를 놓아 다음 주기에 다시 시도한다.
        if (nexusMaintenanceActive()) {
            catalog.release(attemptId, owner);
            return true;
        }
        var heartbeat = heartbeats.scheduleAtFixedRate(() -> {
            try { renewLease(attemptId, owner); }
            catch (RuntimeException unavailable) { log.warn("toolchain lease heartbeat unavailable for {}", attemptId); }
        }, 30, 30, java.util.concurrent.TimeUnit.SECONDS);
        try {
            for (int step = 0; step < 10; step++) {
                ToolchainBuildAttempt attempt = catalog.attempt(attemptId);
                if (attempt == null || !step(attempt, owner)) break;
            }
        } catch (RuntimeException e) {
            log.warn("toolchain attempt {} step failed: {}", attemptId, e.toString());
        } finally {
            heartbeat.cancel(false);
            catalog.release(attemptId, owner);
        }
        return true;
    }

    private boolean nexusMaintenanceActive() {
        if (executionGuard == null) return false;
        try {
            return executionGuard.nexusMaintenanceOwner() != null || executionGuard.nexusRestoreOwner() != null
                || executionGuard.nexusPromotionOwner() != null;
        } catch (RuntimeException unavailable) {
            log.warn("Nexus maintenance guard unavailable; toolchain attempt waits: {}", unavailable.toString());
            return true;
        }
    }

    /** 한 단계 처리. 다음 단계로 바로 넘어갈 수 있으면 true. */
    private boolean step(ToolchainBuildAttempt attempt, String owner) {
        LocalDateTime now = LocalDateTime.now(clock);
        String id = attempt.getId();
        switch (attempt.getStatus()) {
            case "QUEUED" -> {
                return catalog.transition(id, owner, "QUEUED", "RESOLVING", null, "재료·recipe 확인 중", now) == 1;
            }
            case "RESOLVING" -> {
                return resolveAndTrigger(attempt, owner);
            }
            case "BUILDING" -> {
                long buildDeadline = minutes("toolchain.deadline.building-minutes", 120, 5, 1440);
                if (attempt.getTriggeredAt() != null && attempt.getTriggeredAt().plusMinutes(buildDeadline).isBefore(now)) {
                    // 마감 뒤 늦게 끝난 pipeline 결과는 쓰지 않는다(끝난 시도). 새 요청은 attempt 별 새 tag 로 다시 만든다.
                    fail(attempt, owner, "BUILD_TIMEOUT", "factory pipeline 이 " + buildDeadline
                        + "분 안에 끝나지 않았습니다. GitLab 에서 pipeline 을 확인·취소한 뒤 다시 요청하세요.");
                    return false;
                }
                if (attempt.getPipelineId() == null) {
                    // SENDING 저장 뒤 응답 전 재시작: 만들어졌는지 모르므로 UNKNOWN. 다시 보내지 않는다.
                    catalog.markTriggerLost(id, owner, "TRIGGER_RESPONSE_LOST",
                        "factory 요청 결과를 확인하지 못했습니다. GitLab 에서 pipeline 을 찾는 중입니다.", now);
                    return true;
                }
                ToolchainFactoryGateway.Pipeline pipeline;
                try { pipeline = gateway.pipeline(attempt.getFactoryProjectId(), attempt.getPipelineId()); }
                catch (Exception e) { note(attempt, owner, "factory pipeline 조회 실패(다시 확인 예정): " + e.getMessage()); return false; }
                if ("success".equals(pipeline.status()))
                    return catalog.transition(id, owner, "BUILDING", "VERIFYING", null, "factory 결과 검증 중", now) == 1;
                if (PIPELINE_FAILED.contains(pipeline.status())) {
                    fail(attempt, owner, "PIPELINE_" + pipeline.status().toUpperCase(Locale.ROOT),
                        "factory pipeline #" + pipeline.id() + " 이(가) " + pipeline.status() + " 상태로 끝났습니다. "
                        + "GitLab 의 빌드 환경 생성(factory) 프로젝트에서 이 pipeline 의 job 로그로 원인을 확인하세요. "
                        + "흔한 원인: 생성 job 이미지(Docker CLI 이미지)에 bash·curl·GNU grep 이 없음(34번 문서 2.2), Nexus 로그인 실패.");
                    return false;
                }
                return false;
            }
            case "UNKNOWN" -> {
                reconcileUnknown(attempt, owner);
                return "BUILDING".equals(catalog.attempt(id).getStatus());
            }
            case "VERIFYING" -> {
                verify(attempt, owner);
                return true;
            }
            case "PREPARING_RUNNERS" -> {
                ToolchainImage image = catalog.image(attempt.getImageId());
                var verified = new ToolchainVerificationService.VerifiedToolchain(image.getSpecHash(), image.getFamily(),
                    image.getImageRepository(), image.getImageTag(), image.getManifestDigest(), image.getConfigDigest(),
                    image.getPlatform(), image.getMaterialHash(), image.getRecipeHash(), Map.of(), image.getPipelineId(),
                    image.getJobId(), image.getFactoryCommit());
                // 프로젝트마다 실행 Runner 범위가 다르다. 한 프로젝트의 미준비가 이미 확인된 다른 프로젝트 적용을 막지 않게
                // 요청(프로젝트)별로 확인하고, 하나라도 확인되면 APPLYING 에서 그 요청만 다시 확인(verifyReady)해 적용한다.
                // 확인되지 않은 요청은 WAITING 으로 남고 시도는 PREPARING_RUNNERS 로 돌아와 다음 주기에 다시 준비한다.
                // 요청별 마감: 한 프로젝트 Runner 가 오래 준비되지 않아도 그 요청만 FAILED 로 끝내고 다른 요청·시도는 계속한다.
                long runnerDeadline = minutes("toolchain.deadline.runner-minutes", 60, 5, 1440);
                List<ToolchainRequest> waiting = new ArrayList<>();
                for (ToolchainRequest request : catalog.waitingRequests(id)) {
                    LocalDateTime since = request.getCreatedAt() == null ? now : request.getCreatedAt();
                    if (image.getVerifiedAt() != null && image.getVerifiedAt().isAfter(since))
                        since = image.getVerifiedAt();   // 새로 만든 이미지는 검증된 뒤부터 Runner 준비 시간을 잰다
                    if (since.plusMinutes(runnerDeadline).isBefore(now)) {
                        if (catalog.finishRequest(request.getId(), "FAILED", image.getId(), "RUNNER_PREPARATION_TIMEOUT",
                                runnerDeadline + "분 안에 이 프로젝트의 실행 Runner 준비를 확인하지 못했습니다. Runner 연결을 확인한 뒤 다시 요청하세요.", now) == 1)
                            audit.record(AutomaticDispatchService.SYSTEM_ACTOR, "빌드 환경 Runner 준비 시간 초과", "ToolchainRequest",
                                request.getId(), "project=" + request.getProjectId() + " image=" + image.reference(), AuditResult.FAIL, "(system)");
                    } else waiting.add(request);
                }
                if (waiting.isEmpty()) {
                    // 기다리는 요청이 없으면(모두 적용·실패) 검증된 이미지만 남기고 시도를 끝낸다(active 슬롯 해제).
                    catalog.finish(id, owner, "PREPARING_RUNNERS", "READY", null, "대기 요청 없음(이미지는 검증되어 카탈로그에 있음)", now);
                    return false;
                }
                if (runnerBackoff(attempt, image, now)) return false;
                Map<Long, RunnerToolchainPreparation.Result> byProject = new LinkedHashMap<>();
                for (ToolchainRequest request : waiting)
                    byProject.computeIfAbsent(request.getProjectId(), project -> runners.prepare(verified, project));
                // 다시 확인해도 바뀌지 않는 원인(예: 호스트 도우미가 환경 종류를 모름)은 마감까지 기다리지 않고 그 요청만 끝낸다(r17 D5).
                for (ToolchainRequest request : waiting) {
                    var result = byProject.get(request.getProjectId());
                    if (result == null || result.status() != RunnerToolchainPreparation.Status.FAILED) continue;
                    String note = result.note() == null ? "Runner 준비 확인에 실패했습니다." : result.note();
                    if (catalog.finishRequest(request.getId(), "FAILED", image.getId(), "RUNNER_PREPARATION_FAILED",
                            note.length() > 1000 ? note.substring(0, 1000) : note, now) == 1)
                        audit.record(AutomaticDispatchService.SYSTEM_ACTOR, "빌드 환경 Runner 준비 실패", "ToolchainRequest",
                            request.getId(), "project=" + request.getProjectId() + " image=" + image.reference(), AuditResult.FAIL, "(system)");
                }
                if (catalog.waitingRequests(id).isEmpty()) {
                    catalog.finish(id, owner, "PREPARING_RUNNERS", "READY", null, "대기 요청 없음(이미지는 검증되어 카탈로그에 있음)", now);
                    return false;
                }
                byProject.values().removeIf(result -> result.status() == RunnerToolchainPreparation.Status.FAILED);
                var pending = byProject.values().stream()
                    .filter(result -> result.status() != RunnerToolchainPreparation.Status.PREPARED).findFirst();
                if (byProject.values().stream().noneMatch(result -> result.status() == RunnerToolchainPreparation.Status.PREPARED)) {
                    var result = pending.orElse(new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PENDING,
                        "준비할 요청이 없습니다."));
                    catalog.runnerWaiting(id, owner, result.agentFailure() ? RUNNER_RETRYING : result.status().name(),
                        result.note(), LocalDateTime.now(clock));
                    return false;
                }
                String note = pending.map(result -> "일부 프로젝트 Runner 확인 대기: " + result.note()).orElse("실행 Runner digest 준비 확인");
                return catalog.runnersPrepared(id, owner, pending.isPresent() ? "PARTIAL" : "PREPARED",
                    note.length() > 1000 ? note.substring(0, 1000) : note, LocalDateTime.now(clock)) == 1;
            }
            case "APPLYING" -> {
                ToolchainImage image = catalog.image(attempt.getImageId());
                // Agent enqueue must commit before its worker can claim it. Never
                // wait for an Agent proof inside the binding transaction.
                Set<String> checkedRequests = new HashSet<>();
                for (ToolchainRequest request : catalog.waitingRequests(id)) {
                    if (runners.verifyReady(verifiedImage(image), request.getProjectId()).status()
                            == RunnerToolchainPreparation.Status.PREPARED) checkedRequests.add(request.getId());
                }
                transaction.executeWithoutResult(tx -> {
                    ToolchainBuildAttempt locked = catalog.attemptForUpdate(id);
                    if (locked == null || !"APPLYING".equals(locked.getStatus()) || !owner.equals(locked.getLeaseOwner())) return;
                    for (ToolchainRequest request : catalog.waitingRequests(id)) {
                        if (!checkedRequests.contains(request.getId())) continue;
                        if (!requesterStillAllowed(request)) {
                            // 요청 뒤 역할·CI 관리 권한이 회수됐다: binding 을 바꾸지 않는다.
                            catalog.finishRequest(request.getId(), "STALE", image.getId(), "REQUESTER_FORBIDDEN",
                                "요청자의 운영자 역할 또는 프로젝트 CI 관리 권한이 없어져 적용하지 않았습니다. 권한 있는 사용자가 다시 요청하세요.", now);
                            audit.record(AutomaticDispatchService.SYSTEM_ACTOR, "빌드 환경 준비 완료(요청자 권한 회수로 미적용)",
                                "ToolchainRequest", request.getId(), "project=" + request.getProjectId() + " requester=" + request.getRequesterId(),
                                AuditResult.FAIL, "(system)");
                            continue;
                        }
                        String outcome = applyBinding(request, image, request.getRequesterId(), now);
                        if ("WAITING".equals(outcome)) continue;
                        audit.record(AutomaticDispatchService.SYSTEM_ACTOR, "READY".equals(outcome)
                                ? "빌드 환경 준비 완료 적용" : "빌드 환경 준비 완료(선택 변경으로 미적용)", "ToolchainRequest",
                            request.getId(), "project=" + request.getProjectId() + " scope=" + request.getScopeKey() + " image="
                                + image.reference(), AuditResult.SUCCESS, "(system)");
                    }
                    if (!catalog.waitingRequests(id).isEmpty()) {
                        catalog.transition(id, owner, "APPLYING", "PREPARING_RUNNERS", null, "Runner 준비 재확인 대기", now);
                        return;
                    }
                    if (catalog.finish(id, owner, "APPLYING", "READY", null, "Runner 준비 확인 완료(실행 시 재확인)", now) != 1)
                        throw new IllegalStateException("시도 상태가 바뀌었습니다.");
                });
                return false;
            }
            default -> {
                return false;
            }
        }
    }

    /**
     * Runner 준비 재확인 간격(r17 D5). 확인이 실패한 뒤에는 스케줄러 주기(약 18초)마다 Agent 작업을 쌓지 않고,
     * 이미지 검증 뒤 지난 시간의 1/4 만큼(최소 30초, 최대 5분) 기다렸다 다시 확인한다. 마감(runner-minutes)은 그대로다.
     */
    static long runnerRetrySeconds(LocalDateTime since, LocalDateTime lastCheck) {
        long elapsed = since == null || lastCheck == null ? 0 : Math.max(0, java.time.Duration.between(since, lastCheck).toSeconds());
        return Math.min(300, Math.max(30, elapsed / 4));
    }

    static final String RUNNER_RETRYING = "RETRYING";

    private boolean runnerBackoff(ToolchainBuildAttempt attempt, ToolchainImage image, LocalDateTime now) {
        if (!RUNNER_RETRYING.equals(attempt.getRunnerPreparation()) || attempt.getUpdatedAt() == null) return false;
        LocalDateTime since = image.getVerifiedAt() != null ? image.getVerifiedAt() : attempt.getCreatedAt();
        return attempt.getUpdatedAt().plusSeconds(runnerRetrySeconds(since, attempt.getUpdatedAt())).isAfter(now);
    }

    /** 요청 시점 generation 이 그대로면 binding 을 바꾸고 READY, 아니면 STALE. 같은 트랜잭션 안에서 호출한다. */
    private String applyBinding(ToolchainRequest request, ToolchainImage image, Long actorId, LocalDateTime now) {
        ProjectToolchainBinding current = catalog.binding(request.getProjectId(), request.getScopeKey(), request.getKind());
        long generation = current == null ? 0 : current.getGeneration();
        boolean applied = false;
        if (generation == request.getExpectedGeneration()) {
            if (generation == 0) {
                try {
                    catalog.insertBinding(request.getProjectId(), request.getScopeKey(), request.getKind(), image.getId(),
                        image.getSpecHash(), request.getId(), actorId, now);
                    applied = true;
                } catch (DuplicateKeyException ignored) {
                    applied = false;
                }
            } else {
                applied = catalog.casBinding(request.getProjectId(), request.getScopeKey(), request.getKind(), generation,
                    image.getId(), image.getSpecHash(), request.getId(), actorId, now) == 1;
            }
        }
        String outcome = applied ? "READY" : "STALE";
        catalog.finishRequest(request.getId(), outcome, image.getId(), applied ? null : "SELECTION_CHANGED",
            applied ? "Runner 준비 확인 기록(" + image.reference() + "). 실행 전 다시 확인합니다." : "준비는 끝났지만 그 사이 프로젝트 선택이 바뀌어 적용하지 않았습니다.", now);
        return outcome;
    }

    /** 요청자가 지금도 활성 OPERATOR/SUPER_ADMIN 이고 프로젝트 CI_VARIABLE_MANAGE 를 가졌는지. 확인할 수 없으면 false. */
    boolean requesterStillAllowed(ToolchainRequest request) {
        if (users == null || request.getRequesterId() == null) return false;
        try {
            var user = users.findById(request.getRequesterId()).orElse(null);
            if (user == null || !user.isActive()) return false;
            return canRequest(new SecurityUserDetails(user), request.getProjectId());
        } catch (RuntimeException e) {
            log.warn("toolchain requester recheck unavailable for {}: {}", request.getId(), e.toString());
            return false;
        }
    }

    // ---- 관리자 취소 -----------------------------------------------------------------------------------------------

    /**
     * 끝나지 않은 시도를 최고 관리자가 사유와 함께 취소한다(감사 필수). 다른 worker 가 단계를 처리 중이면 409.
     * GitLab 에서 이미 돌고 있는 pipeline 은 여기서 멈추지 않는다(늦게 끝나도 끝난 시도라 결과를 쓰지 않는다).
     */
    public Map<String, Object> cancel(String attemptId, String reason, SecurityUserDetails actor) {
        if (actor == null || !"SUPER_ADMIN".equals(actor.getRole()))
            throw status(HttpStatus.FORBIDDEN, "빌드 환경 준비 취소는 최고 관리자만 할 수 있습니다.");
        String why = reason == null ? "" : reason.trim();
        if (why.isEmpty() || why.length() > 500) throw status(HttpStatus.BAD_REQUEST, "취소 사유를 1~500자로 입력하세요.");
        ToolchainBuildAttempt attempt = attemptId == null ? null : catalog.attempt(attemptId);
        if (attempt == null) throw status(HttpStatus.NOT_FOUND, "준비 시도를 찾을 수 없습니다.");
        if (Set.of("READY", "FAILED").contains(attempt.getStatus()))
            throw status(HttpStatus.CONFLICT, "이미 끝난 시도입니다(" + attempt.getStatus() + ").");
        String owner = "cancel:" + actor.getId() + ":" + UUID.randomUUID();
        LocalDateTime now = LocalDateTime.now(clock);
        if (catalog.claim(attemptId, owner, now, now.plusSeconds(LEASE_SECONDS)) != 1)
            throw status(HttpStatus.CONFLICT, "다른 작업이 이 시도를 처리 중입니다. 잠시 뒤 다시 시도하세요.");
        try {
            ToolchainBuildAttempt current = catalog.attempt(attemptId);
            String message = "최고 관리자 취소: " + why;
            transaction.executeWithoutResult(tx -> {
                if (catalog.finish(attemptId, owner, current.getStatus(), "FAILED", "CANCELLED_BY_ADMIN", message, now) != 1)
                    throw status(HttpStatus.CONFLICT, "시도 상태가 바뀌었습니다. 다시 조회하세요.");
                for (ToolchainRequest request : catalog.waitingRequests(attemptId))
                    catalog.finishRequest(request.getId(), "FAILED", null, "CANCELLED_BY_ADMIN", message, now);
                audit.recordCurrentRequired("빌드 환경 준비 취소", "ToolchainBuildAttempt", attemptId,
                    "from=" + current.getStatus() + " spec=" + current.getSpecHash() + " pipeline=" + current.getPipelineId()
                        + " reason=" + why, AuditResult.SUCCESS);
            });
            return Map.of("attemptId", attemptId, "status", "FAILED", "errorCode", "CANCELLED_BY_ADMIN",
                "pipelineId", current.getPipelineId() == null ? "" : current.getPipelineId());
        } finally {
            catalog.release(attemptId, owner);
        }
    }

    static ToolchainVerificationService.VerifiedToolchain verifiedImage(ToolchainImage image) {
        return new ToolchainVerificationService.VerifiedToolchain(image.getSpecHash(), image.getFamily(),
            image.getImageRepository(), image.getImageTag(), image.getManifestDigest(), image.getConfigDigest(),
            image.getPlatform(), image.getMaterialHash(), image.getRecipeHash(), Map.of(), image.getPipelineId(),
            image.getJobId(), image.getFactoryCommit());
    }

    private boolean resolveAndTrigger(ToolchainBuildAttempt attempt, String owner) {
        LocalDateTime now = LocalDateTime.now(clock);
        ToolchainSpec spec = ToolchainSpec.fromCanonicalJson(attempt.getCanonicalSpec());
        ToolchainImage existing = catalog.imageBySpec(spec.specHash());
        if (existing != null) {
            return catalog.adoptExisting(attempt.getId(), owner, existing.getId(), "같은 조합 이미지가 이미 검증되어 재사용합니다.", now) == 1;
        }
        List<ToolchainCatalogService.SelectedMaterial> selected = materials(attempt);
        for (var material : selected) {
            ToolchainMaterial row = materials.find(material.id());
            if (row == null || !"APPROVED".equals(row.getStatus()) || !row.getSha256().equals(material.sha256())) {
                fail(attempt, owner, "MATERIAL_CHANGED", "재료 #" + material.id() + " 가 승인 상태가 아니거나 바뀌었습니다.");
                return false;
            }
        }
        var config = factory.config();
        if (!config.complete()) { fail(attempt, owner, "FACTORY_NOT_CONFIGURED", "factory 관리 설정이 없습니다."); return false; }
        ToolchainFactoryTemplateService.Recipe recipe;
        try { recipe = factory.recipe(config, spec.family()); }
        catch (Exception e) { note(attempt, owner, "factory recipe 조회 실패(다시 확인 예정): " + e.getMessage()); return false; }
        if (!recipe.recipeRevision().equals(spec.recipeRevision()) || !Objects.equals(recipe.configRevision(), spec.configRevision())) {
            fail(attempt, owner, "RECIPE_CHANGED", "승인된 factory recipe 가 계획 이후 바뀌었습니다. 다시 미리보기 하세요.");
            return false;
        }
        try {
            verification.verifyPipelineVariablePolicy(config.projectId());
        } catch (ToolchainVerificationService.VerificationException e) {
            if (e.definitive()) fail(attempt, owner, e.code(), e.getMessage());
            else note(attempt, owner, e.getMessage());
            return false;
        }
        String tag = ToolchainFactoryTemplateService.imageTag(spec, attempt.getId());
        Map<String, ToolchainCatalogService.SelectedMaterial> byRole = new LinkedHashMap<>();
        selected.forEach(m -> byRole.put(m.role(), m));
        Map<String, String> variables = ToolchainFactoryTemplateService.triggerVariables(attempt.getId(), spec, recipe.recipeHash(), byRole,
            config.commit());
        // durable: 이 커밋 전에는 GitLab 을 부르지 않는다.
        if (catalog.markTriggering(attempt.getId(), owner, recipe.recipeHash(), config.projectId(), config.ref(), config.commit(),
                config.imageRepository(), tag, "factory pipeline 요청 중", now) != 1) return false;
        audit.record(AutomaticDispatchService.SYSTEM_ACTOR, "빌드 환경 factory 요청", "ToolchainBuildAttempt", attempt.getId(),
            "spec=" + spec.specHash() + " factory=" + config.projectId() + "@" + config.commit(), AuditResult.SUCCESS, "(system)");
        try {
            long pipelineId = gateway.trigger(config.projectId(), config.ref(), variables);
            return catalog.bindPipeline(attempt.getId(), owner, "BUILDING", pipelineId, "factory pipeline #" + pipelineId + " 진행 중",
                LocalDateTime.now(clock)) == 1;
        } catch (ToolchainFactoryGateway.TriggerRejectedException e) {
            ToolchainBuildAttempt current = catalog.attempt(attempt.getId());
            fail(current, owner, "TRIGGER_REJECTED", e.getMessage());
            return false;
        } catch (Exception e) {
            return catalog.markTriggerLost(attempt.getId(), owner, "TRIGGER_RESPONSE_LOST",
                "factory 요청 응답을 받지 못했습니다. 다시 보내지 않고 GitLab 에서 pipeline 을 찾습니다.", LocalDateTime.now(clock)) == 1;
        }
    }

    private void reconcileUnknown(ToolchainBuildAttempt attempt, String owner) {
        LocalDateTime now = LocalDateTime.now(clock);
        List<Long> matches = new ArrayList<>();
        try {
            LocalDateTime since0 = attempt.getTriggeredAt() == null ? attempt.getCreatedAt() : attempt.getTriggeredAt();
            java.time.Instant since = (since0 == null ? now : since0).atZone(clock.getZone()).toInstant();
            for (var pipeline : gateway.pipelinesSince(attempt.getFactoryProjectId(), attempt.getFactoryRef(), since)) {
                Map<String, String> variables = gateway.pipelineVariables(attempt.getFactoryProjectId(), pipeline.id());
                if (attempt.getId().equals(variables.get("TOOLCHAIN_ATTEMPT_ID"))) matches.add(pipeline.id());
            }
        } catch (Exception e) {
            note(attempt, owner, "GitLab 재조정 실패(다시 확인 예정): " + e.getMessage());
            return;
        }
        if (matches.size() == 1) {
            catalog.bindPipeline(attempt.getId(), owner, "UNKNOWN", matches.get(0),
                "응답 유실 뒤 GitLab 에서 pipeline #" + matches.get(0) + " 을 찾았습니다.", now);
            return;
        }
        if (matches.size() > 1) {
            fail(attempt, owner, "DUPLICATE_PIPELINES", "같은 시도의 factory pipeline 이 여러 개입니다(" + matches + "). 관리자가 확인하세요.");
            return;
        }
        long grace = minutes("toolchain.trigger.unknown-grace-minutes", 30, 1, 1440);
        LocalDateTime since = attempt.getTriggeredAt() == null ? attempt.getCreatedAt() : attempt.getTriggeredAt();
        if (since != null && since.plusMinutes(grace).isBefore(now))
            fail(attempt, owner, "TRIGGER_NOT_FOUND", grace + "분 동안 GitLab 에서 이 시도의 pipeline 이 보이지 않아 생성되지 않은 것으로 봅니다. 다시 요청하세요.");
        else
            note(attempt, owner, "factory pipeline 을 찾는 중입니다(응답 유실).");
    }

    private void verify(ToolchainBuildAttempt attempt, String owner) {
        LocalDateTime now = LocalDateTime.now(clock);
        ToolchainSpec spec = ToolchainSpec.fromCanonicalJson(attempt.getCanonicalSpec());
        ToolchainVerificationService.VerifiedToolchain verified;
        try {
            verified = verification.verify(attempt, spec, factory.config().jobName(), materials(attempt));
        } catch (ToolchainVerificationService.VerificationException e) {
            if (e.definitive()) fail(attempt, owner, e.code(), e.getMessage());
            else note(attempt, owner, e.getMessage());
            return;
        }
        ToolchainImage image = new ToolchainImage();
        image.setSpecHash(spec.specHash()); image.setFamily(spec.family().name()); image.setKind(spec.kind());
        image.setCanonicalSpec(spec.canonicalJson()); image.setDisplayName(spec.displayName());
        image.setRecipeHash(verified.recipeHash()); image.setMaterialHash(verified.materialHash());
        image.setImageRepository(verified.repository()); image.setImageTag(verified.tag());
        image.setManifestDigest(verified.manifestDigest()); image.setConfigDigest(verified.configDigest());
        image.setPlatform(verified.platform()); image.setAttestedVersions(json.writeValueAsString(verified.attestedToolVersions()));
        image.setAttemptId(attempt.getId()); image.setFactoryCommit(verified.commit()); image.setPipelineId(verified.pipelineId());
        image.setJobId(verified.jobId()); image.setVerifiedAt(now);
        try {
            transaction.executeWithoutResult(tx -> {
                catalog.insertImage(image);
                if (catalog.verified(attempt.getId(), owner, image.getId(), verified.jobId(), "검증 완료: " + verified.reference(), now) != 1)
                    throw new IllegalStateException("시도 상태가 바뀌었습니다.");
                audit.record(AutomaticDispatchService.SYSTEM_ACTOR, "빌드 환경 이미지 검증", "ToolchainImage", spec.specHash(),
                    "reference=" + verified.reference() + " pipeline=" + verified.pipelineId() + " job=" + verified.jobId(),
                    AuditResult.SUCCESS, "(system)");
            });
        } catch (DuplicateKeyException e) {
            ToolchainImage other = catalog.imageBySpec(spec.specHash());
            if (other != null && other.getManifestDigest().equals(verified.manifestDigest()))
                catalog.verified(attempt.getId(), owner, other.getId(), verified.jobId(), "같은 이미지가 이미 검증되어 있습니다.", now);
            else
                fail(attempt, owner, "TAG_CONFLICT", "같은 spec 의 다른 이미지가 이미 카탈로그에 있습니다.");
        }
    }

    private List<ToolchainCatalogService.SelectedMaterial> materials(ToolchainBuildAttempt attempt) {
        return json.readValue(attempt.getMaterialsJson(), new TypeReference<List<ToolchainCatalogService.SelectedMaterial>>() {});
    }

    private void fail(ToolchainBuildAttempt attempt, String owner, String code, String message) {
        LocalDateTime now = LocalDateTime.now(clock);
        transaction.executeWithoutResult(tx -> {
            if (catalog.finish(attempt.getId(), owner, attempt.getStatus(), "FAILED", code, message, now) != 1) return;
            for (ToolchainRequest request : catalog.waitingRequests(attempt.getId()))
                catalog.finishRequest(request.getId(), "FAILED", null, code, message, now);
            audit.record(AutomaticDispatchService.SYSTEM_ACTOR, "빌드 환경 생성 실패", "ToolchainBuildAttempt", attempt.getId(),
                "spec=" + attempt.getSpecHash() + " code=" + code, AuditResult.FAIL, "(system)");
        });
    }

    private void note(ToolchainBuildAttempt attempt, String owner, String message) {
        catalog.transition(attempt.getId(), owner, attempt.getStatus(), attempt.getStatus(), attempt.getErrorCode(),
            message.length() > 1000 ? message.substring(0, 1000) : message, LocalDateTime.now(clock));
    }

    private static ResponseStatusException status(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
