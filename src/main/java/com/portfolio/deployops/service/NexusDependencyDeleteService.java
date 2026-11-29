package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.domain.NexusDependencyDeleteRequest;
import com.portfolio.deployops.domain.ProjectPermissionType;
import com.portfolio.deployops.repository.ExecutionGuardRepository;
import com.portfolio.deployops.repository.NexusDependencyDeleteRequestRepository;
import com.portfolio.deployops.repository.NexusDependencyImportRepository;
import com.portfolio.deployops.repository.NexusDependencyUploadRepository;
import com.portfolio.deployops.service.NexusDependencyCatalogService.AssetView;
import com.portfolio.deployops.service.NexusDependencyCatalogService.ComponentView;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * 의존성 승인 삭제(spec 6.1). 실제 hosted·component/asset ID·정렬 asset inventory 의 contentsFingerprint 를 요청 시 고정하고,
 * 요청자와 다른 승인자가 같은 fingerprint 로 승인할 때만 삭제한다. 승인 직전 Nexus 를 다시 읽어 바뀌었으면 STALE,
 * 정책 차단이면 BLOCKED. DELETE 응답 성공은 완료가 아니며 원격 부재 조회로만 COMPLETED 가 된다. 응답 유실은 VERIFY_REQUIRED 로
 * 남기고 조회 없이 DELETE 를 반복하지 않는다. 일괄·검색 결과 전체·좌표 wildcard 삭제는 없다.
 */
@Slf4j
@Service
public class NexusDependencyDeleteService {
    private final NexusDependencyDeleteRequestRepository requests;
    private final NexusDependencyImportRepository imports;
    private final NexusDependencyUploadRepository uploadRows;
    private final NexusDependencyCatalogService catalog;
    private final NexusMetadataService nexus;
    private final ProjectPermissionService permissions;
    private final ExecutionGuardRepository guard;
    private final SystemSettingService settings;
    private final TransactionTemplate transaction;
    private final AuditLogService audit;
    private final ObjectMapper json = new ObjectMapper();
    private SharedDependencyCacheService sharedCache;

    @org.springframework.beans.factory.annotation.Autowired(required=false)
    public void setSharedDependencyCache(SharedDependencyCacheService sharedCache) { this.sharedCache=sharedCache; }

    public NexusDependencyDeleteService(NexusDependencyDeleteRequestRepository requests, NexusDependencyImportRepository imports,
            NexusDependencyUploadRepository uploadRows, NexusDependencyCatalogService catalog, NexusMetadataService nexus,
            ProjectPermissionService permissions, ExecutionGuardRepository guard, SystemSettingService settings,
            TransactionTemplate transaction, AuditLogService audit) {
        this.requests = requests; this.imports = imports; this.uploadRows = uploadRows; this.catalog = catalog; this.nexus = nexus;
        this.permissions = permissions; this.guard = guard; this.settings = settings; this.transaction = transaction; this.audit = audit;
    }

    public record DeleteTargetForm(String repository, String componentId, String targetKind, String assetId, String reason) {}
    public record DeleteRequestView(String id, Long projectId, String repository, String targetKind, String componentId, String assetId,
                                    String groupId, String artifactId, String version, Object inventory, String contentsFingerprint,
                                    Object policy, String status, String errorCode, String message, Object result, Long requesterId,
                                    Long approverId, String reason, String decisionReason, LocalDateTime createdAt,
                                    LocalDateTime approvedAt, LocalDateTime finishedAt) {}

    public boolean canRequest(SecurityUserDetails user, Long projectId) {
        return user != null && ("OPERATOR".equals(user.getRole()) || "SUPER_ADMIN".equals(user.getRole()))
            && permissions.hasPermission(user, projectId, ProjectPermissionType.CI_VARIABLE_MANAGE);
    }
    public boolean canApprove(SecurityUserDetails user, Long projectId) {
        return user != null && ("APPROVER".equals(user.getRole()) || "SUPER_ADMIN".equals(user.getRole()))
            && permissions.hasExplicitPermission(user, projectId, ProjectPermissionType.DEPENDENCY_DELETE_APPROVE);   // SUPER_ADMIN 도 명시 부여 필요
    }

    record Snapshot(ComponentView component, List<Map<String, Object>> inventory, String fingerprint, boolean trustworthy,String format) {}

    Snapshot snapshot(String repository, String componentId, String kind, String assetId) throws Exception {
        ComponentView component = catalog.current(repository, componentId,format(kind));
        if (component == null) return null;
        if ("NPM_VERSION".equals(kind)) NexusDependencyCatalogService.npmName(component);
        List<AssetView> targets = "ASSET".equals(kind)
            ? component.assets().stream().filter(a -> a.assetId().equals(assetId)).toList() : component.assets();
        if ("ASSET".equals(kind) && targets.isEmpty()) return null;
        List<Map<String, Object>> inventory = new ArrayList<>();
        boolean trustworthy = !targets.isEmpty();
        for (AssetView asset : targets) {
            Map<String,String> checksums=asset.checksums();
            boolean checksumKnown=asset.checksumKnown();
            if("NPM_VERSION".equals(kind)&&!checksumKnown&&asset.sizeKnown()) {
                String name=NexusDependencyCatalogService.npmName(component);
                var verified=nexus.npmRegistry(nexus.dependencyBaseUrl(),repository)
                    .remote(name,component.version(),asset.path(),asset.size(),()->{});
                if(verified==null)throw new IllegalStateException("npm 버전의 원격 내용을 확인할 수 없습니다.");
                for(String algorithm:List.of("sha1","sha256")) {
                    if(checksums.containsKey(algorithm)&&!checksums.get(algorithm).equals(verified.get(algorithm)))
                        throw new IllegalStateException("npm asset checksum과 실제 tarball이 다릅니다.");
                }
                checksums=verified;checksumKnown=true;
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("assetId", asset.assetId()); entry.put("path", asset.path());
            entry.put("size", asset.size()); entry.put("sha1", checksums.get("sha1"));
            entry.put("sha256", checksums.get("sha256")); entry.put("md5", asset.checksums().get("md5"));
            entry.put("blobCreated", asset.blobCreated());
            if (!asset.sizeKnown() || !checksumKnown) trustworthy = false;
            inventory.add(entry);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("v", 1); body.put("repository", repository); body.put("targetKind", kind); body.put("componentId", componentId);
        body.put("assetId", assetId == null ? "" : assetId); body.put("group", component.groupId());
        body.put("name", component.artifactId()); body.put("version", component.version());
        body.put("assets", inventory.stream().map(e -> { var copy = new LinkedHashMap<>(e); copy.remove("blobCreated"); return copy; }).toList());
        return new Snapshot(component, inventory, NexusDependencyManifestService.sha256(NexusDependencyManifestService.pythonJson(body)), trustworthy,format(kind));
    }

    /** 확인 가능한 보호 정책. 차단 사유가 하나라도 있으면 승인할 수 없다. 영향(연결 프로젝트·미확인 범위)은 별도 표시. */
    Map<String, Object> policy(Long projectId, String repository, Snapshot snapshot, String excludeRequestId) {
        List<String> blocked = new ArrayList<>();
        if (!snapshot.trustworthy()) blocked.add("Nexus 가 크기 또는 checksum(sha1·sha256)을 제공하지 않는 파일이 있어 내용을 고정할 수 없습니다.");
        if(sharedCache!=null) {
            try { sharedCache.assertDeletionAllowed(repository,snapshot.inventory().stream().map(asset->String.valueOf(asset.get("path"))).toList()); }
            catch(ResponseStatusException referenced) {
                blocked.add(referenced.getStatusCode().value()==409&&referenced.getReason()!=null?referenced.getReason():"공유 캐시 참조를 확인하지 못해 삭제를 차단했습니다.");
            }
            catch(RuntimeException unavailable) { blocked.add("공유 캐시 참조를 확인하지 못해 삭제를 차단했습니다."); }
        }
        long open = requests.openFor(repository, snapshot.component().componentId());
        if (open > (excludeRequestId == null ? 0 : 1)) blocked.add("같은 구성요소에 처리 중인 다른 삭제 요청이 있습니다.");
        if (imports.pendingWritesTo(repository) > 0) blocked.add("같은 저장소에 승인 대기·게시 중·결과 미확정인 반입 batch 가 있습니다.");
        long graceDays = graceDays();
        if (graceDays > 0) {
            Instant limit = Instant.now().minusSeconds(graceDays * 86_400);
            for (var asset : snapshot.inventory()) {
                Instant created = instant((String) asset.get("blobCreated"));
                if (created == null) { blocked.add("파일 생성 시각을 확인할 수 없어 유예 기간(" + graceDays + "일)을 판단할 수 없습니다."); break; }
                if (created.isAfter(limit)) { blocked.add("최근 " + graceDays + "일 안에 등록된 파일이 있어 유예 기간 중입니다."); break; }
            }
        }
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("blocked", blocked);
        policy.put("graceDays", graceDays);
        policy.put("linkedProjects", catalog.linkedProjects(repository));
        policy.put("usageKnown", false);
        policy.put("usageNotice", NexusDependencyCatalogService.USAGE_NOTICE);
        List<String> impact = new ArrayList<>();
        impact.add("확인 범위: 같은 hosted 를 반입 저장소로 연결한 Deploy 프로젝트. 공용 group·외부 CI·과거 snapshot 사용은 확인하지 않았습니다.");
        if (snapshot.inventory().size() < snapshot.component().assets().size())
            impact.add("단일 파일 삭제는 같은 구성요소의 POM·.module·checksum 관계를 깨뜨릴 수 있습니다. 남는 파일: "
                + (snapshot.component().assets().size() - snapshot.inventory().size()) + "개.");
        impact.add("Docker 이미지 보호 정책은 Maven·npm 의존성을 보호하지 않습니다.");
        if("npm".equals(snapshot.format()))impact.add("npm 패키지 버전 전체를 삭제합니다. 해당 버전을 고정한 lock의 새 설치·과거 소스 재빌드가 실패할 수 있습니다. 다른 버전은 삭제하지 않습니다.");
        policy.put("impact", impact);
        return policy;
    }

    public DeleteRequestView create(Long projectId, DeleteTargetForm form, SecurityUserDetails actor) throws Exception {
        if (!canRequest(actor, projectId)) throw forbidden("운영자 역할과 프로젝트 CI 관리 권한이 필요합니다.");
        if (form == null) throw bad("삭제 대상을 지정하세요.");
        String kind = form.targetKind() == null ? "" : form.targetKind();
        if (!Set.of("COMPONENT", "ASSET", "NPM_VERSION").contains(kind)) throw bad("삭제 범위는 COMPONENT, ASSET 또는 npm 버전 전체(NPM_VERSION)입니다.");
        if ("ASSET".equals(kind) == (form.assetId() == null || form.assetId().isBlank()))
            throw bad("ASSET 삭제에는 asset ID 하나가 필요하고, COMPONENT 삭제에는 asset ID 를 지정하지 않습니다.");
        String reason = reason(form.reason());
        String repository = "NPM_VERSION".equals(kind)?catalog.allowedNpmRepository(projectId,form.repository()):catalog.allowedRepository(projectId, form.repository());
        Snapshot snapshot = snapshot(repository, form.componentId(), kind, "ASSET".equals(kind) ? form.assetId() : null);
        if (snapshot == null || (!"NPM_VERSION".equals(kind) && !catalog.inNamespace(projectId, snapshot.component().groupId(), snapshot.component().artifactId())))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nexus 에 해당 ID 가 없습니다(프로젝트 경로 밖 포함). 목록을 새로고침하세요.");
        Map<String, Object> policy = policy(projectId, repository, snapshot, null);
        if (!((List<?>) policy.get("blocked")).isEmpty())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "삭제를 요청할 수 없습니다: " + String.join(" / ", castList(policy.get("blocked"))));
        guard.assertNoNexusMaintenance();
        NexusDependencyDeleteRequest request = new NexusDependencyDeleteRequest();
        request.setId(UUID.randomUUID().toString()); request.setProjectId(projectId); request.setRequesterId(actor.getId());
        request.setReason(reason); request.setRepositoryName(repository); request.setNexusBaseUrl(nexus.dependencyBaseUrl());
        request.setTargetKind(kind); request.setComponentId(snapshot.component().componentId());
        request.setAssetId("ASSET".equals(kind) ? form.assetId() : null);
        request.setCoordGroup(nz(snapshot.component().groupId())); request.setCoordArtifact(nz(snapshot.component().artifactId()));
        request.setCoordVersion(nz(snapshot.component().version()));
        request.setInventoryJson(json.writeValueAsString(snapshot.inventory())); request.setContentsFingerprint(snapshot.fingerprint());
        request.setPolicyJson(json.writeValueAsString(policy)); request.setStatus("PENDING_APPROVAL");
        request.setMessage("승인 대기 · 사용 관계 미확인 영향 검토 필요");
        transaction.executeWithoutResult(tx -> {
            requests.insert(request);
            audit.recordCurrentRequired("의존성 삭제 승인 요청", "NexusDependencyDelete", request.getId(),
                repository + " " + kind + " component=" + request.getComponentId() + (request.getAssetId() == null ? "" : " asset=" + request.getAssetId())
                    + " fingerprint=" + snapshot.fingerprint() + " files=" + snapshot.inventory().size() + " reason=" + reason, AuditResult.SUCCESS);
        });
        return view(requests.find(request.getId()));
    }

    public DeleteRequestView approve(Long projectId, String id, String expectedFingerprint, boolean acknowledgeUnknownUsage,
                                     SecurityUserDetails actor) throws Exception {
        if (!canApprove(actor, projectId)) throw forbidden("승인자 역할과 프로젝트 의존성 삭제 승인 권한(DEPENDENCY_DELETE_APPROVE)이 필요합니다.");
        NexusDependencyDeleteRequest request = require(projectId, id);
        if (actor.getId().equals(request.getRequesterId())) throw conflict("요청자 본인은 삭제를 승인할 수 없습니다.");
        if (!"PENDING_APPROVAL".equals(request.getStatus())) throw conflict("승인 대기 상태가 아닙니다.");
        if (expectedFingerprint == null || !expectedFingerprint.equals(request.getContentsFingerprint()))
            throw conflict("검토한 대상 내용과 다릅니다. 다시 조회하세요.");
        if (!acknowledgeUnknownUsage) throw bad("사용 관계 미확인·공용 영향을 확인했다는 표시가 필요합니다. 자동 승인은 없습니다.");
        // 실행 잠금 안에서 범위(프로젝트 연결 저장소·namespace·Nexus 주소)·대상 내용·보호 정책을 다시 확인한다(TOCTOU 방지).
        String decision = transaction.execute(tx -> {
            if (guard.lockSingleton() == null) throw conflict("실행 잠금이 없습니다.");
            guard.assertNoNexusMaintenance();
            if (guard.dependencyWritesInProgress() != 0 || uploadRows.active() != 0)
                throw conflict("다른 Nexus 게시·삭제·결과 확인이 진행 중입니다. 끝난 뒤 승인하세요.");
            String scope = scopeProblem(projectId, request);
            if (scope != null) { closeInTx(request, "STALE", actor, "SCOPE_CHANGED", scope); return "STALE"; }
            Snapshot now;
            try { now = snapshot(request.getRepositoryName(), request.getComponentId(), request.getTargetKind(), request.getAssetId()); }
            catch (Exception e) { throw conflict("Nexus 를 다시 조회하지 못했습니다. 연결을 확인한 뒤 승인하세요."); }
            if (now == null || !now.fingerprint().equals(request.getContentsFingerprint())) {
                closeInTx(request, "STALE", actor, "TARGET_CHANGED", now == null ? "승인 직전 조회에서 대상이 Nexus 에 없습니다. 삭제하지 않았습니다."
                    : "승인 직전 대상 내용이 바뀌었습니다. 삭제하지 않았습니다. 새로 요청하세요.");
                return "STALE";
            }
            Map<String, Object> policy = policy(projectId, request.getRepositoryName(), now, id);
            if (!((List<?>) policy.get("blocked")).isEmpty()) {
                closeInTx(request, "BLOCKED", actor, "POLICY_BLOCKED", "보호 정책으로 삭제하지 않았습니다: " + String.join(" / ", castList(policy.get("blocked"))));
                return "BLOCKED";
            }
            if (requests.startDelete(id, actor.getId(), expectedFingerprint) != 1) throw conflict("이미 처리됐거나 대상이 바뀌었습니다.");
            audit.recordCurrentRequired("의존성 삭제 승인", "NexusDependencyDelete", id,
                request.getRepositoryName() + " " + request.getTargetKind() + " component=" + request.getComponentId()
                    + " fingerprint=" + expectedFingerprint + " 사용관계 미확인 확인=true", AuditResult.SUCCESS);
            return "DELETE";
        });
        if (!"DELETE".equals(decision)) return view(requests.find(id));
        int code;
        try {
            code = "ASSET".equals(request.getTargetKind()) ? nexus.deleteDependencyAsset(request.getAssetId())
                : nexus.deleteDependencyComponent(request.getComponentId());
        } catch (Exception lost) {
            finish(id, "DELETING", "VERIFY_REQUIRED", "DELETE_UNCONFIRMED",
                "삭제 응답을 확인하지 못했습니다. 결과 확인으로 원격 부재를 조회하세요(자동 재삭제 없음).", Map.of("delete", "NO_RESPONSE"));
            return view(requests.find(id));
        }
        confirm(id, "DELETING", code);
        return view(requests.find(id));
    }

    /** 승인·실행 시점 범위 재확인. 문제가 있으면 사유 문자열, 없으면 null. */
    private String scopeProblem(Long projectId, NexusDependencyDeleteRequest request) {
        if (!nexus.dependencyBaseUrl().equals(request.getNexusBaseUrl()))
            return "요청 후 Nexus 접속 주소가 바뀌었습니다. 삭제하지 않았습니다. 새로 요청하세요.";
        try {
            if("NPM_VERSION".equals(request.getTargetKind()))catalog.allowedNpmRepository(projectId,request.getRepositoryName());
            else catalog.allowedRepository(projectId, request.getRepositoryName());
        }
        catch (ResponseStatusException e) { return "요청 후 프로젝트 저장소 연결이 바뀌었습니다(" + e.getReason() + "). 삭제하지 않았습니다."; }
        catch (Exception e) { return "프로젝트 저장소 범위를 확인하지 못했습니다. 삭제하지 않았습니다."; }
        if (!"NPM_VERSION".equals(request.getTargetKind()) && !catalog.inNamespace(projectId, request.getCoordGroup(), request.getCoordArtifact()))
            return "프로젝트 경로(namespace) 밖의 구성요소입니다. 삭제하지 않았습니다.";
        return null;
    }

    /** 원격 부재로만 완료. 남아 있으면 같은 내용인지로 실패/미확정을 나눈다. */
    private void confirm(String id, String expected, Integer deleteStatus) {
        NexusDependencyDeleteRequest request = requests.find(id);
        Map<String, Object> result = new LinkedHashMap<>();
        if (deleteStatus != null) result.put("deleteHttpStatus", deleteStatus);
        if (!nexus.dependencyBaseUrl().equals(request.getNexusBaseUrl())) {
            finish(id, expected, "VERIFY_REQUIRED", "BASE_URL_CHANGED", "Nexus 접속 주소가 바뀌어 원래 저장소의 부재를 확인할 수 없습니다.", result);
            return;
        }
        try {
            boolean absent = "ASSET".equals(request.getTargetKind()) ? nexus.dependencyAsset(request.getAssetId()) == null
                : nexus.dependencyComponent(request.getComponentId()) == null;
            result.put("checkedAt", Instant.now().toString());
            if (absent) {
                // 404 가 권한 부족일 수 있으므로 같은 저장소 목록 조회가 되는지 확인한 뒤에만 부재로 믿는다.
                try { nexus.dependencyComponentPage(request.getRepositoryName(), null, Map.of()); }
                catch (Exception unreadable) {
                    result.put("repositoryReadable", false);
                    finish(id, expected, "VERIFY_REQUIRED", "REPOSITORY_UNREADABLE",
                        "대상은 조회되지 않지만 저장소 목록도 읽을 수 없어 부재를 확정하지 않았습니다. 권한·연결을 확인한 뒤 결과 확인하세요.", result);
                    return;
                }
                result.put("remoteAbsent", true);
                if("NPM_VERSION".equals(request.getTargetKind())) {
                    ComponentView identity=new ComponentView(request.getRepositoryName(),request.getComponentId(),request.getCoordGroup(),request.getCoordArtifact(),request.getCoordVersion(),List.of());
                    String name=NexusDependencyCatalogService.npmName(identity);
                    boolean versionAbsent=nexus.npmRegistry(request.getNexusBaseUrl(),request.getRepositoryName()).remote(name,request.getCoordVersion(),()->{})==null;
                    boolean assetsAbsent=true;
                    Object rawInventory=parse(request.getInventoryJson());
                    if(!(rawInventory instanceof List<?> inventory)||inventory.isEmpty())throw new IllegalStateException("npm 삭제 대상 inventory가 없습니다.");
                    for(Object entry:inventory) {
                        if(!(entry instanceof Map<?,?> asset)||!(asset.get("path")instanceof String path))throw new IllegalStateException("npm 삭제 대상 경로가 없습니다.");
                        if(nexus.dependencyExists(request.getNexusBaseUrl(),request.getRepositoryName(),path))assetsAbsent=false;
                    }
                    result.put("npmVersionAbsent",versionAbsent);result.put("npmAssetsAbsent",assetsAbsent);
                    if(!versionAbsent||!assetsAbsent) {
                        result.put("remoteAbsent",false);
                        finish(id,expected,"VERIFY_REQUIRED","NPM_VERSION_STILL_READABLE","component ID는 없지만 npm metadata 또는 tarball이 남아 있습니다. 자동 재삭제하지 않고 결과 확인으로만 재조회합니다.",result);
                        return;
                    }
                }
                finish(id, expected, "COMPLETED", null, "원격 부재 확인 · 삭제 완료", result);
                return;
            }
            result.put("remoteAbsent", false);
            Snapshot still = snapshot(request.getRepositoryName(), request.getComponentId(), request.getTargetKind(), request.getAssetId());
            boolean same = still != null && still.fingerprint().equals(request.getContentsFingerprint());
            finish(id, expected, "FAILED", same ? "NOT_DELETED" : "TARGET_CHANGED",
                same ? "Nexus 에 대상이 그대로 있습니다(삭제 응답 HTTP " + deleteStatus + "). 다시 삭제하려면 새 요청·승인이 필요합니다."
                    : "대상 내용이 바뀌어 남아 있습니다. 새로 조회해 요청하세요.", result);
        } catch (Exception e) {
            result.put("checkError", "원격 조회 실패");
            finish(id, expected, "VERIFY_REQUIRED", "VERIFY_UNAVAILABLE", "삭제 결과를 조회하지 못했습니다. Nexus 연결을 확인한 뒤 결과 확인하세요.", result);
        }
    }

    public DeleteRequestView verify(Long projectId, String id, SecurityUserDetails actor) {
        if (!canRequest(actor, projectId) && !canApprove(actor, projectId)) throw forbidden("삭제 요청 또는 승인 권한이 필요합니다.");
        requests.expireLeases();
        NexusDependencyDeleteRequest request = require(projectId, id);
        if (!"VERIFY_REQUIRED".equals(request.getStatus())) throw conflict("결과 확인이 필요한 요청이 아닙니다.");
        confirm(id, "VERIFY_REQUIRED", null);
        return view(requests.find(id));
    }

    public DeleteRequestView reject(Long projectId, String id, String reason, SecurityUserDetails actor) {
        if (!canApprove(actor, projectId)) throw forbidden("승인자 역할과 프로젝트 의존성 삭제 승인 권한이 필요합니다.");
        String why = reason(reason);
        NexusDependencyDeleteRequest request = require(projectId, id);
        if (actor.getId().equals(request.getRequesterId())) throw conflict("요청자 본인은 반려할 수 없습니다. 요청을 취소하세요.");
        transaction.executeWithoutResult(tx -> {
            if (requests.transition(id, "PENDING_APPROVAL", "REJECTED", actor.getId(), why, null, "반려됨", null) != 1)
                throw conflict("승인 대기 상태가 아닙니다.");
            audit.recordCurrentRequired("의존성 삭제 반려", "NexusDependencyDelete", id, "reason=" + why, AuditResult.SUCCESS);
        });
        return view(requests.find(id));
    }

    public DeleteRequestView cancel(Long projectId, String id, SecurityUserDetails actor) {
        NexusDependencyDeleteRequest request = require(projectId, id);
        if (!actor.getId().equals(request.getRequesterId()) && !"SUPER_ADMIN".equals(actor.getRole()))
            throw forbidden("요청자만 취소할 수 있습니다.");
        transaction.executeWithoutResult(tx -> {
            if (requests.transition(id, "PENDING_APPROVAL", "CANCELLED", null, null, null, "요청 취소", null) != 1)
                throw conflict("승인 대기 상태가 아닙니다.");
            audit.recordCurrentRequired("의존성 삭제 요청 취소", "NexusDependencyDelete", id, "requester", AuditResult.SUCCESS);
        });
        return view(requests.find(id));
    }

    public List<DeleteRequestView> list(Long projectId, SecurityUserDetails actor) {
        permissions.assertPermission(actor, projectId, ProjectPermissionType.PROJECT_VIEW);
        requests.expireLeases();
        return requests.recent(projectId).stream().map(this::view).toList();
    }

    private void closeInTx(NexusDependencyDeleteRequest request, String next, SecurityUserDetails actor, String code, String message) {
        if (requests.transition(request.getId(), "PENDING_APPROVAL", next, actor.getId(), null, code, message, null) != 1)
            throw conflict("요청 상태가 바뀌었습니다.");
        audit.recordCurrentRequired("의존성 삭제 승인 차단", "NexusDependencyDelete", request.getId(), next + " " + message, AuditResult.FAIL);
    }

    private void finish(String id, String expected, String next, String code, String message, Map<String, Object> result) {
        transaction.executeWithoutResult(tx -> {
            requests.transition(id, expected, next, null, null, code, message, json.writeValueAsString(result));
            audit.recordCurrentRequired("의존성 삭제 결과", "NexusDependencyDelete", id, next + " " + message,
                "COMPLETED".equals(next) ? AuditResult.SUCCESS : "VERIFY_REQUIRED".equals(next) ? AuditResult.UNKNOWN : AuditResult.FAIL);
        });
    }

    DeleteRequestView view(NexusDependencyDeleteRequest r) {
        return new DeleteRequestView(r.getId(), r.getProjectId(), r.getRepositoryName(), r.getTargetKind(), r.getComponentId(), r.getAssetId(),
            r.getCoordGroup(), r.getCoordArtifact(), r.getCoordVersion(), parse(r.getInventoryJson()), r.getContentsFingerprint(),
            parse(r.getPolicyJson()), r.getStatus(), r.getErrorCode(), r.getMessage(), parse(r.getResultJson()), r.getRequesterId(),
            r.getApproverId(), r.getReason(), r.getDecisionReason(), r.getCreatedAt(), r.getApprovedAt(), r.getFinishedAt());
    }

    private Object parse(String text) {
        try { return text == null ? null : json.readValue(text, Object.class); } catch (Exception e) { return null; }
    }

    private NexusDependencyDeleteRequest require(Long projectId, String id) {
        if (id == null || !id.matches("[0-9a-f-]{36}")) throw bad("요청 식별자가 올바르지 않습니다.");
        NexusDependencyDeleteRequest request = requests.find(id);
        if (request == null || !projectId.equals(request.getProjectId())) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "삭제 요청을 찾을 수 없습니다.");
        return request;
    }

    private long graceDays() {
        try {
            long value = Long.parseLong(settings.get("nexus.dependency.delete.grace-days", "0").trim());
            if (value < 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException e) { throw new IllegalStateException("nexus.dependency.delete.grace-days 는 0 이상의 정수여야 합니다."); }
    }

    private static Instant instant(String value) {
        try { return value == null ? null : OffsetDateTime.parse(value.replaceFirst("([+-]\\d\\d)(\\d\\d)$", "$1:$2")).toInstant(); }
        catch (Exception e) { return null; }
    }
    @SuppressWarnings("unchecked") private static List<String> castList(Object value) { return (List<String>) value; }
    private static String nz(String value) { return value == null ? "" : value; }
    private static String format(String targetKind) { return "NPM_VERSION".equals(targetKind)?"npm":"maven2"; }
    private static String reason(String reason) {
        String value = reason == null ? "" : reason.trim();
        if (value.isEmpty() || value.length() > 500) throw bad("사유를 1~500자로 입력하세요.");
        return value;
    }
    private static ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
    private static ResponseStatusException forbidden(String message) { return new ResponseStatusException(HttpStatus.FORBIDDEN, message); }
}
