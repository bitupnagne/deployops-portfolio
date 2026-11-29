package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.repository.*;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** Checks every currently runnable tagged Runner; no implicit restricted pool. */
@Service
public class RunnerToolchainPreparationService implements RunnerToolchainPreparation {
    private static final String BINDINGS = "toolchain.runner.bindings";
    private final ProjectRepository projects;
    private final ServerRepository servers;
    private final GitlabService gitlab;
    private final AgentDispatchService dispatch;
    private final AgentQueueService queue;
    private final SystemSettingService settings;
    private final AuditLogService audit;
    private final RunnerToolchainAvailabilityRepository evidence;
    private final ObjectMapper json = new ObjectMapper();

    public RunnerToolchainPreparationService(ProjectRepository projects, ServerRepository servers, GitlabService gitlab,
        AgentDispatchService dispatch, AgentQueueService queue, SystemSettingService settings, AuditLogService audit,
        RunnerToolchainAvailabilityRepository evidence) {
        this.projects = projects; this.servers = servers; this.gitlab = gitlab; this.dispatch = dispatch; this.queue = queue;
        this.settings = settings; this.audit = audit; this.evidence = evidence;
    }

    public record RunnerBinding(Long runnerId, Long serverId, String agentBindingId) { }

    @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image) {
        return pending("프로젝트의 실행 Runner 범위를 지정해 확인해야 합니다.");
    }
    @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image, Long projectId) {
        return inspect(image, projectId, true);
    }
    @Override public Result verifyReady(ToolchainVerificationService.VerifiedToolchain image, Long projectId) {
        return inspect(image, projectId, false);
    }

    private Result inspect(ToolchainVerificationService.VerifiedToolchain image, Long projectId, boolean pull) {
        if (image == null || image.repository() == null || !image.reference().matches("[a-z0-9][a-z0-9.:/_-]*@sha256:[0-9a-f]{64}")
                || image.configDigest() == null || !image.configDigest().matches("sha256:[0-9a-f]{64}"))
            return new Result(Status.FAILED, "검증된 이미지 digest 정보가 없습니다.");
        try {
            Project project = projectId == null ? null : projects.findById(projectId).orElse(null);
            if (project == null || !project.isActive() || project.getGitlabProjectId() == null)
                return pending("프로젝트의 GitLab 연결을 확인하세요.");
            String token = gitlab.resolveAccessToken(null, AutomaticDispatchService.SYSTEM_ACTOR);
            List<Long> runnable = runnableIds(token, project.getGitlabProjectId());
            if (runnable.isEmpty()) return pending("온라인 상태이며 deploy 태그가 일치하는 실행 Runner가 없습니다.");
            Map<Long, RunnerBinding> bindings = bindingMap();
            // Require complete host coverage before beginning potentially slow pulls.
            for (Long runnerId : runnable) if (!bindings.containsKey(runnerId))
                return pending("Runner #" + runnerId + "의 실행 호스트 Agent 연결이 필요합니다.");
            for (Long runnerId : runnable) {
                // A reused registration token can run several managers/daemons.
                // This adapter supports exactly one known online manager, never
                // assumes a single host covers every manager under that ID.
                // stale/offline 으로 남은 예전 manager 기록은 job 을 받지 않으므로 세지 않는다. 온라인 manager 는 정확히 1개여야 한다.
                var managers = onlineManagers(gitlab.getRunnerManagers(token, null, runnerId));
                if (managers.size() != 1)
                    return pending("Runner #" + runnerId + "는 단일 온라인 manager 연결이 확인돼야 합니다. 다중/동적 manager는 지원하지 않습니다.");
                String managerId = String.valueOf(managers.getFirst().get("system_id"));
                if (!managerId.matches("[A-Za-z0-9_-]{8,128}")) return pending("Runner manager system_id를 확인하지 못했습니다.");
                RunnerBinding binding = bindings.get(runnerId);
                Server server = server(binding.serverId());
                if (!Objects.equals(binding.agentBindingId(), server.getAgentBindingId()))
                    return pending("Runner #" + runnerId + "의 Agent 등록이 바뀌었습니다. 연결을 다시 확인하세요.");
                var registration = queue.status(server.getId());
                if (!Boolean.TRUE.equals(registration.get("connected")) || !"ACTIVE".equals(registration.get("registrationState")))
                    return pending("Runner #" + runnerId + "의 승인된 Agent 연결이 필요합니다.");
                String nonce = UUID.randomUUID().toString().replace("-", "");
                byte[] payload = json.writeValueAsBytes(Map.of("runnerId", runnerId, "reference", image.reference(),
                    "configDigest", image.configDigest(), "platform", image.platform(), "family", image.family(),
                    "nonce", nonce, "pull", pull));
                if (pull) audit.record(AutomaticDispatchService.SYSTEM_ACTOR, "RUNNER_TOOLCHAIN_PREPARE", "Server",
                    server.getId().toString(), "runner=" + runnerId + " reference=" + image.reference(), AuditResult.SUCCESS, "(system)");
                var result = dispatch.execute(server, List.of("/usr/local/deploy/bin/deploy-infrastructure.sh", "runner-toolchain"),
                    payload, false, 240);
                // 도우미는 실패해도(종료 코드 1) 고정 코드만 담은 {"ok":false,"error":CODE} 를 낸다. 코드는 화면에 보여도 안전하다(r17 D5).
                Result refusal = refusal(runnerId, result.stdout());
                if (refusal != null) return refusal;
                if (result.exitCode() != 0 || result.stdout() == null || result.stdout().length() > 8192)
                    return new Result(Status.PENDING, "Runner #" + runnerId + "의 digest/pull 정책/실행 확인에 실패했습니다(INFRASTRUCTURE_OPERATION_FAILED). "
                        + "Runner 호스트의 Agent 작업 기록과 Runner 설정(pull_policy=never, 로컬 docker.sock)을 확인하세요.", true);
                var proof = json.readTree(result.stdout());
                String daemon = proof.path("daemonId").asText(), configHash = proof.path("runnerConfigHash").asText();
                if (proof.path("schemaVersion").asInt() != 1 || !proof.path("ready").asBoolean()
                        || proof.path("runnerId").asLong() != runnerId || !nonce.equals(proof.path("nonce").asText())
                        || !image.reference().equals(proof.path("reference").asText())
                        || !image.configDigest().equals(proof.path("configDigest").asText())
                        || !image.platform().equals(proof.path("platform").asText())
                        || !"never".equals(proof.path("pullPolicy").asText())
                        || !"never".equals(proof.path("probePullPolicy").asText())
                        || !managerId.equals(proof.path("managerSystemId").asText())
                        || !daemon.matches("[A-Za-z0-9:._-]{1,128}") || !configHash.matches("[0-9a-f]{64}"))
                    return pending("Runner #" + runnerId + "의 실행 daemon 증적이 요청과 일치하지 않습니다.");
                var afterManagers = onlineManagers(gitlab.getRunnerManagers(token, null, runnerId));
                if (afterManagers.size() != 1 || !managerId.equals(afterManagers.getFirst().get("system_id")))
                    return pending("확인 중 Runner manager가 바뀌었습니다. 다시 확인합니다.");
                if (!Objects.equals(server.getAgentBindingId(), server(binding.serverId()).getAgentBindingId()))
                    return pending("확인 중 Runner Agent 등록이 바뀌었습니다. 다시 연결해 주세요.");
                evidence.save(new RunnerToolchainAvailability(projectId, image.specHash(), runnerId, server.getId(),
                    server.getAgentBindingId(), managerId, daemon, image.reference(), image.configDigest(), image.platform(), configHash, LocalDateTime.now()));
            }
            // Detect Runner registration/pool changes during the checks; new hosts
            // must be proved on the next pass rather than silently omitted.
            Project currentProject = projects.findById(projectId).orElse(null);
            if (currentProject == null || !currentProject.isActive()
                    || !Objects.equals(project.getGitlabProjectId(), currentProject.getGitlabProjectId())
                    || !runnable.equals(runnableIds(token, project.getGitlabProjectId())) || !bindings.equals(bindingMap()))
                return pending("확인 중 실행 Runner 범위가 바뀌었습니다. 다시 확인합니다.");
            return new Result(Status.PREPARED, "실행 Runner " + runnable.size() + "개의 실제 Docker daemon에서 digest 실행을 확인했습니다.");
        } catch (Exception unavailable) {
            // Remote stdout/config/token/error bodies must not become UI messages.
            return pending("Runner 준비를 확인하지 못했습니다. GitLab 조회 권한, Agent 연결, 내부 registry 및 호스트 설정을 확인하세요.");
        }
    }

    private List<Long> runnableIds(String token, long projectId) throws Exception {
        if (token == null || token.isBlank()) throw new IllegalStateException("GitLab token unavailable");
        List<Map<String, Object>> listed = gitlab.getProjectRunners(token, null, projectId, GitlabCiContract.runnerTag());
        // Existing gateway lists a bounded page. Refuse an ambiguous full page.
        if (listed == null || listed.size() >= 100) throw new IllegalStateException("Runner inventory incomplete");
        Set<Long> result = new TreeSet<>();
        for (Map<String, Object> runner : listed) {
            if (!online(runner) || Boolean.TRUE.equals(runner.get("paused"))) continue;
            long id = ((Number) runner.get("id")).longValue();
            var detail = gitlab.getRunnerDetails(token, null, id);
            if (detail == null || !online(detail) || Boolean.TRUE.equals(detail.get("paused"))) continue;
            if (!(detail.get("tagList") instanceof List<?> tags)) throw new IllegalStateException("Runner tags unavailable");
            if (!tags.contains(GitlabCiContract.runnerTag())) continue;
            if (!Set.of("ref_protected", "not_protected").contains(String.valueOf(detail.get("accessLevel"))))
                throw new IllegalStateException("Runner access policy unavailable");
            result.add(id);
        }
        return List.copyOf(result);
    }

    /**
     * 호스트 도우미의 고정 거부 코드 → 화면 문구. 코드 목록은 installer/infrastructure/deploy-infrastructure.py 의
     * HostRefusal.CODES 와 같아야 한다(테스트가 대조). 다시 시도해도 바뀌지 않는 원인은 FAILED 로 끝낸다.
     */
    static final Map<String, String> REFUSALS = Map.of(
        "TOOLCHAIN_REGISTRY_ALLOWLIST_MISSING", "호스트의 /etc/deploy-system/infrastructure.json 에 toolchainRegistries(허용할 내부 registry host 목록)가 없습니다. "
            + "업그레이드한 호스트는 관리자가 직접 추가해야 합니다(RUNNER-READINESS.md 참고).",
        "TOOLCHAIN_FAMILY_UNSUPPORTED", "호스트 도우미가 이 빌드 환경 종류의 실행 확인 방법을 모릅니다. Runner 호스트의 Deploy 설치 파일(deploy-infrastructure)을 같은 버전으로 갱신하세요.",
        "TOOLCHAIN_IMAGE_NOT_LOCAL", "Runner 호스트 Docker 에 승인 이미지(digest)가 없습니다. 프로젝트 상세의 '빌드 환경 준비'에서 [환경 준비 요청]을 "
            + "다시 하면 digest 로 다시 받습니다. 급하면 Runner 호스트에서 승인 이미지를 digest 로 직접 받아 주세요.",
        "TOOLCHAIN_IMAGE_PULL_FAILED", "Runner 호스트가 내부 registry 에서 승인 이미지(digest)를 받지 못했습니다. 호스트의 registry 로그인·네트워크·저장소 권한을 확인하세요.",
        "TOOLCHAIN_IMAGE_IDENTITY_MISMATCH", "Runner 호스트에 받은 이미지의 digest·플랫폼이 승인 이미지와 다릅니다.",
        "TOOLCHAIN_PROBE_FAILED", "승인 이미지를 Runner 호스트에서 비root·네트워크 없이 실행 확인(java -version / node --version)하지 못했습니다.");
    private static final Set<String> PERMANENT_REFUSALS = Set.of("TOOLCHAIN_FAMILY_UNSUPPORTED", "TOOLCHAIN_IMAGE_IDENTITY_MISMATCH");

    private Result refusal(Long runnerId, String stdout) {
        if (stdout == null || stdout.isBlank() || stdout.length() > 512) return null;
        String code;
        try {
            var body = json.readTree(stdout.trim());
            if (body == null || !body.path("ok").isBoolean() || body.path("ok").asBoolean()) return null;
            code = body.path("error").asText("");
        } catch (RuntimeException notJson) {
            return null;
        }
        String message = REFUSALS.get(code);
        if (message == null) return null;
        String note = "Runner #" + runnerId + " 준비 확인 실패(" + code + "): " + message;
        return new Result(PERMANENT_REFUSALS.contains(code) ? Status.FAILED : Status.PENDING, note, true, code);
    }

    private static List<Map<String, Object>> onlineManagers(List<Map<String, Object>> managers) {
        if (managers == null) throw new IllegalStateException("Runner managers unavailable");
        return managers.stream().filter(manager -> "online".equals(manager.get("status"))).toList();
    }

    /** 최근 Runner 준비 관찰(증적) 조회. 사용 가능 판정이 아니며 최고 관리자 진단용이다. */
    public List<RunnerToolchainAvailability> observations(Long projectId, String specHash, SecurityUserDetails actor) {
        requireAdmin(actor);
        if (projectId == null || specHash == null || !specHash.matches("[0-9a-f]{64}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "프로젝트와 specHash 를 확인하세요.");
        return evidence.observations(projectId, specHash);
    }

    private static boolean online(Map<String, Object> row) {
        return Boolean.TRUE.equals(row.get("online")) || "online".equals(row.get("status"));
    }

    private Map<Long, RunnerBinding> bindingMap() {
        List<RunnerBinding> list = json.readValue(settings.get(BINDINGS, "[]"), new TypeReference<List<RunnerBinding>>() {});
        Map<Long, RunnerBinding> result = new TreeMap<>();
        for (RunnerBinding binding : list) {
            if (binding.runnerId() == null || binding.runnerId() <= 0 || binding.serverId() == null || binding.serverId() <= 0
                    || binding.agentBindingId() == null || binding.agentBindingId().isBlank()
                    || result.putIfAbsent(binding.runnerId(), binding) != null) throw new IllegalArgumentException("Runner bindings invalid");
        }
        return result;
    }

    private Server server(Long id) {
        Server server = servers.findById(id).orElseThrow();
        if (!server.isAgentControlled() || server.getAgentBindingId() == null
                || !Set.of(ServerType.RUNNER, ServerType.GITLAB).contains(server.getServerType()))
            throw new IllegalArgumentException("등록된 RUNNER/GITLAB 호스트 Agent가 필요합니다.");
        return server;
    }

    public List<RunnerBinding> bindings(SecurityUserDetails actor) { requireAdmin(actor); return List.copyOf(bindingMap().values()); }

    public List<RunnerBinding> updateBindings(List<RunnerBinding> requested, SecurityUserDetails actor) {
        requireAdmin(actor);
        if (requested == null || requested.size() > 100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Runner 연결 목록을 확인하세요.");
        Map<Long, RunnerBinding> normalized = new TreeMap<>();
        for (var binding : requested) {
            if (binding.runnerId() == null || binding.runnerId() <= 0 || binding.serverId() == null)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Runner ID와 호스트 서버를 확인하세요.");
            Server server = server(binding.serverId());
            if (normalized.putIfAbsent(binding.runnerId(), new RunnerBinding(binding.runnerId(), server.getId(), server.getAgentBindingId())) != null)
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Runner ID가 중복됩니다.");
        }
        audit.recordCurrentRequired("RUNNER_TOOLCHAIN_BINDINGS_UPDATE", "ToolchainRunner", "bindings",
            "runnerIds=" + normalized.keySet(), AuditResult.SUCCESS);
        settings.saveAll("toolchain", Map.of(BINDINGS, json.writeValueAsString(normalized.values())));
        return List.copyOf(normalized.values());
    }

    private static void requireAdmin(SecurityUserDetails actor) {
        if (actor == null || !"SUPER_ADMIN".equals(actor.getRole())) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    private static Result pending(String note) { return new Result(Status.PENDING, note); }
}
