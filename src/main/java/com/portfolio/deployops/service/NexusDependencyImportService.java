package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.repository.ExecutionGuardRepository;
import com.portfolio.deployops.repository.NexusDependencyImportRepository;
import com.portfolio.deployops.repository.NexusDependencyUploadRepository;
import com.portfolio.deployops.service.NexusDependencyManifestService.InventoryItem;
import com.portfolio.deployops.service.NexusDependencyManifestService.ManifestException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.time.LocalDateTime;
import java.util.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * 의존성 패키지 수신·분석·승인 batch (spec 6).
 *
 * <p>요청자: OPERATOR/SUPER_ADMIN + 프로젝트 CI_VARIABLE_MANAGE. 승인자: APPROVER/SUPER_ADMIN + DEPENDENCY_IMPORT_APPROVE,
 * batch 생성자·승인 요청자와 다른 사람. 승인은 manifestHash(요청 시)·preflightHash·bindingGeneration(승인 시) CAS 로 결속한다.
 * 메타데이터 부족·차단 제외·원격 충돌이 있으면 승인 가능 상태로 올리지 않는다.
 */
@Slf4j
@Service
public class NexusDependencyImportService {
    static final Set<String> TERMINAL = Set.of("COMPLETED", "REJECTED", "CANCELLED", "CLOSED_UNRESOLVED");
    private final NexusDependencyImportRepository imports;
    private final NexusDependencyUploadRepository uploadRows;
    private final NexusDependencyUploadService uploads;
    private final NexusDependencyManifestService manifests;
    private final NexusDependencyImportPreflightService preflight;
    private final NexusDependencyImportExecutor executor;
    private final ProjectPermissionService permissions;
    private final ExecutionGuardRepository guard;
    private final SystemSettingService settings;
    private final TransactionTemplate transaction;
    private final AuditLogService audit;
    private final ObjectMapper json = new ObjectMapper();

    public NexusDependencyImportService(NexusDependencyImportRepository imports, NexusDependencyUploadRepository uploadRows,
            NexusDependencyUploadService uploads, NexusDependencyManifestService manifests,
            NexusDependencyImportPreflightService preflight, NexusDependencyImportExecutor executor,
            ProjectPermissionService permissions, ExecutionGuardRepository guard, SystemSettingService settings,
            TransactionTemplate transaction, AuditLogService audit) {
        this.imports = imports; this.uploadRows = uploadRows; this.uploads = uploads; this.manifests = manifests;
        this.preflight = preflight; this.executor = executor; this.permissions = permissions; this.guard = guard;
        this.settings = settings; this.transaction = transaction; this.audit = audit;
    }

    public record ImportView(String batchId, Long projectId, String status, String manifestHash, String reportHash,
                             String bindingGeneration, String preflightHash, String approvedPreflightHash, String repository,
                             String namespace, int fileCount, long totalBytes, Map<String, Long> counts, String errorCode,
                             String message, Long createdById, Long requesterId, Long approverId, String requestReason,
                             String decisionReason, String clientStatus, String serverStatus, boolean remoteStarted,
                             boolean running, LocalDateTime createdAt, LocalDateTime updatedAt, LocalDateTime approvedAt,
                             LocalDateTime finishedAt) {}
    public record ItemView(String itemId, String path, long size, String sha256, String role, String origins, String action,
                           String status, String remoteSha256, String checksumStatus, int attempts, String message, String uploadId) {}
    public record ImportReport(ImportView batch, List<ItemView> items, boolean itemsTruncated, Map<String, Object> analysis) {}

    // ---- permissions -------------------------------------------------------------------------------------------

    public boolean canRequest(SecurityUserDetails user, Long projectId) {
        return user != null && ("OPERATOR".equals(user.getRole()) || "SUPER_ADMIN".equals(user.getRole()))
            && permissions.hasPermission(user, projectId, ProjectPermissionType.CI_VARIABLE_MANAGE);
    }
    public boolean canApprove(SecurityUserDetails user, Long projectId) {
        return user != null && ("APPROVER".equals(user.getRole()) || "SUPER_ADMIN".equals(user.getRole()))
            && permissions.hasExplicitPermission(user, projectId, ProjectPermissionType.DEPENDENCY_IMPORT_APPROVE);   // SUPER_ADMIN 도 명시 부여 필요
    }
    private void assertRequest(SecurityUserDetails user, Long projectId) {
        if (!canRequest(user, projectId)) throw forbidden("운영자 역할과 프로젝트 CI 관리 권한이 필요합니다.");
    }
    private void assertApprove(SecurityUserDetails user, Long projectId) {
        if (!canApprove(user, projectId)) throw forbidden("승인자 역할과 프로젝트 의존성 반입 승인 권한(DEPENDENCY_IMPORT_APPROVE)이 필요합니다.");
    }

    // ---- create / receive ----------------------------------------------------------------------------------------

    public ImportView create(Long projectId, String manifestJson, SecurityUserDetails actor) throws Exception {
        assertRequest(actor, projectId);
        NexusDependencyManifestService.ParsedManifest parsed;
        try { parsed = manifests.parse(manifestJson, limits()); }
        catch (ManifestException e) { throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "[" + e.code() + "] " + e.getMessage()); }
        var binding = uploads.importBinding(projectId, parsed.format());
        if (!parsed.format().equals(binding.format()) || binding.repository() == null || binding.repository().isBlank())
            throw conflict("BINDING_REQUIRED", "프로젝트에 해당 형식의 hosted 저장소를 먼저 연결하세요.");
        for (InventoryItem item : parsed.inventory()) {
            try {
                if (!"npm".equals(parsed.format()) && !NexusDependencyPolicy.target("maven2", binding.namespace(), item.path()).equals(item.path()))
                    throw new IllegalArgumentException("경로가 바뀌었습니다.");
            } catch (IllegalArgumentException e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "[NAMESPACE_MISMATCH] 프로젝트 경로(" + binding.namespace()
                    + ") 밖의 파일이 있습니다: " + item.path());
            }
        }
        uploads.assertRepository(binding.repository(), binding.format());
        NexusDependencyImportBatch open = imports.findOpen(projectId, actor.getId(), parsed.manifestHash());
        if (open != null) return view(open);   // 새로고침 뒤 같은 패키지 선택: 기존 batch 를 이어서 수신한다.
        NexusDependencyImportBatch batch = new NexusDependencyImportBatch();
        batch.setId(UUID.randomUUID().toString()); batch.setProjectId(projectId); batch.setCreatedById(actor.getId());
        batch.setStatus("RECEIVING"); batch.setMessage("패키지 파일 수신 대기");
        batch.setManifestHash(parsed.manifestHash()); batch.setReportHash(parsed.reportHash());
        batch.setCollectorVersion(parsed.collectorVersion()); batch.setClientStatus(parsed.clientStatus());
        batch.setServerStatus(parsed.serverStatus()); batch.setAnalysisJson(analysisJson(parsed));
        batch.setRepositoryName(binding.repository()); batch.setRepositoryFormat(binding.format());
        batch.setNexusBaseUrl(uploads.dependencyBaseUrl()); batch.setPathNamespace(binding.namespace() == null ? "" : binding.namespace());
        batch.setBindingGeneration(uploads.importBindingGeneration(projectId,binding.format()));
        batch.setFileCount(parsed.inventory().size()); batch.setTotalBytes(parsed.totalBytes());
        List<NexusDependencyImportItem> items = new ArrayList<>();
        for (InventoryItem source : parsed.inventory()) {
            NexusDependencyImportItem item = new NexusDependencyImportItem();
            item.setId(UUID.randomUUID().toString()); item.setBatchId(batch.getId()); item.setTargetPath(source.path());
            item.setPathSha256(NexusDependencyManifestService.sha256(source.path())); item.setSizeBytes(source.size());
            item.setSha256(source.sha256()); item.setItemRole(source.role());
            item.setCoordGroup(source.coordinates().groupId()); item.setCoordArtifact(source.coordinates().artifactId());
            item.setCoordVersion(source.coordinates().version()); item.setCoordClassifier(source.coordinates().classifier());
            item.setCoordExtension(source.coordinates().extension()); item.setOrigins(String.join(",", source.origins()));
            item.setStatus("PENDING");
            items.add(item);
        }
        transaction.executeWithoutResult(tx -> {
            imports.insertBatch(batch);
            for (int i = 0; i < items.size(); i += 500) imports.insertItems(items.subList(i, Math.min(items.size(), i + 500)));
            audit.recordCurrentRequired("의존성 패키지 반입 batch 생성", "NexusDependencyImport", batch.getId(),
                "project=" + projectId + " repository=" + binding.repository() + " manifest=" + parsed.manifestHash()
                    + " files=" + items.size() + " bytes=" + parsed.totalBytes() + " server=" + parsed.serverStatus(),
                AuditResult.SUCCESS);
        });
        return view(imports.findBatch(batch.getId()));
    }

    /** item 하나의 전송 세션(기존 청크 전송 재사용). 같은 item 의 미완료 세션이 있으면 그것을 돌려 재개한다. */
    public NexusDependencyUpload itemUpload(Long projectId, String batchId, String itemId, SecurityUserDetails actor) throws Exception {
        assertRequest(actor, projectId);
        NexusDependencyImportBatch batch = require(projectId, batchId);
        if (!"RECEIVING".equals(batch.getStatus())) throw conflict("NOT_RECEIVING", "파일을 받을 수 있는 상태가 아닙니다.");
        if (!batch.getCreatedById().equals(actor.getId())) throw forbidden("batch 를 만든 사용자만 파일을 전송할 수 있습니다.");
        if (!uploads.importBindingGeneration(projectId,batch.getRepositoryFormat()).equals(batch.getBindingGeneration()))
            throw conflict("BINDING_CHANGED", "프로젝트 저장소 연결이 바뀌었습니다. 이 batch 를 취소하고 다시 만드세요.");
        NexusDependencyImportItem item = imports.item(batchId, requireId(itemId));
        if (item == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "반입 파일을 찾을 수 없습니다.");
        if (!"PENDING".equals(item.getStatus())) throw conflict("ITEM_RECEIVED", "이미 수신을 확인한 파일입니다.");
        if (item.getUploadId() != null) {
            NexusDependencyUpload existing = uploadRows.find(item.getUploadId());
            if (existing != null && Set.of("RECEIVING", "READY").contains(existing.getStatus())) return existing;
        }
        NexusDependencyUpload session = uploads.createForImport(projectId, batch.getCreatedById(), batch.getRepositoryName(),
            batch.getRepositoryFormat(), batch.getNexusBaseUrl(), item.getTargetPath(), item.getSizeBytes(), batchId, item.getId());
        if (imports.bindUpload(item.getId(), item.getUploadId(), session.getId()) != 1) {
            uploads.closeImportSession(session, false);
            throw conflict("ITEM_CHANGED", "다른 요청이 같은 파일 전송을 시작했습니다. 다시 조회하세요.");
        }
        return session;
    }

    // ---- analysis -------------------------------------------------------------------------------------------------

    static final Set<String> ANALYZABLE = Set.of("RECEIVING", "ANALYZING", "BLOCKED", "READY_FOR_APPROVAL", "PENDING_APPROVAL", "FAILED");

    /** 수신 확인·재해시·원격 사전검사를 백그라운드에서 한다. 응답은 ANALYZING 상태다. */
    public ImportView startFinalize(Long projectId, String batchId, SecurityUserDetails actor) {
        assertRequest(actor, projectId);
        beginAnalysis(projectId, batchId, actor);
        executor.submitTask("analyze:" + batchId, () -> analyze(batchId));
        return view(imports.findBatch(batchId));
    }

    /** 동기 버전(시험·도구). 서버에서 모든 수신 파일 inventory/hash 를 다시 검증한다. */
    public ImportReport finalizeReception(Long projectId, String batchId, SecurityUserDetails actor) {
        assertRequest(actor, projectId);
        beginAnalysis(projectId, batchId, actor);
        analyze(batchId);
        return report(projectId, batchId);
    }

    private void beginAnalysis(Long projectId, String batchId, SecurityUserDetails actor) {
        NexusDependencyImportBatch batch = require(projectId, batchId);
        if (!ANALYZABLE.contains(batch.getStatus()) || ("FAILED".equals(batch.getStatus()) && batch.isRemoteStarted()))
            throw conflict("NOT_ANALYZABLE", "지금 상태(" + batch.getStatus() + ")에서는 분석할 수 없습니다.");
        if (executor.running("analyze:" + batchId)) throw conflict("ANALYZING", "분석이 이미 진행 중입니다.");
        if ("RECEIVING".equals(batch.getStatus())) {
            long missing = imports.items(batchId).stream().filter(i -> "PENDING".equals(i.getStatus()))
                .filter(i -> { var s = i.getUploadId() == null ? null : uploadRows.find(i.getUploadId());
                    return s == null || !"READY".equals(s.getStatus()) || s.getReceivedBytes() != s.getTotalBytes(); }).count();
            if (missing > 0) throw conflict("RECEPTION_INCOMPLETE", "아직 수신하지 않은 파일이 " + missing + "개 있습니다. 전송을 이어서 진행하세요.");
        }
        String from = batch.getStatus();
        transaction.executeWithoutResult(tx -> {
            if (!"ANALYZING".equals(from) && imports.transition(batchId, from, "ANALYZING", null, "수신 파일 재검증·원격 사전검사 중") != 1)
                throw conflict("STATE_CHANGED", "batch 상태가 바뀌었습니다. 다시 조회하세요.");
            audit.recordCurrentRequired("의존성 반입 batch 분석 요청", "NexusDependencyImport", batchId,
                "from=" + from + " manifest=" + batch.getManifestHash(), AuditResult.SUCCESS);
        });
    }

    void analyze(String batchId) {
        NexusDependencyImportBatch batch = imports.findBatch(batchId);
        try {
            if (!batch.isRemoteStarted()) {
                // 원격에 쓴 적 없는 batch 의 재분석: 이전 실행·사전검사가 남긴 FAILED/CONFLICT/QUEUED 를 다시 판정 대상으로 돌린다.
                for (String status : List.of("FAILED", "CONFLICT", "QUEUED"))
                    imports.transitionItems(batchId, status, "RECEIVED", "재분석 대상");
            }
            int mismatched = 0;
            for (NexusDependencyImportItem item : imports.items(batchId)) {
                if (!"PENDING".equals(item.getStatus())) continue;
                NexusDependencyUpload session = item.getUploadId() == null ? null : uploadRows.find(item.getUploadId());
                boolean ok = session != null && "READY".equals(session.getStatus()) && session.getTotalBytes() == item.getSizeBytes()
                    && Files.isRegularFile(uploads.payload(session), LinkOption.NOFOLLOW_LINKS)
                    && Files.size(uploads.payload(session)) == item.getSizeBytes()
                    && item.getSha256().equals(NexusDependencyUploadService.hash(uploads.payload(session), () -> {}));
                if (ok && "npm".equals(batch.getRepositoryFormat())) {
                    try {
                        Map<?,?> integrity=analysis(batch).get("integrities") instanceof Map<?,?> map?map:Map.of();
                        NpmDependencyManifestService.validate(uploads.payload(session),item.getTargetPath(),(String)integrity.get(item.getTargetPath()));
                    } catch (Exception invalid) {
                        imports.analyzed(batchId,"BLOCKED","NPM_CONTENT_INVALID","npm 원본 tgz·package.json·SRI를 확인할 수 없습니다. 새 패키지를 만드세요.",null);
                        return;
                    }
                }
                if (ok) imports.transitionItem(item.getId(), "PENDING", "RECEIVED", "수신 파일 SHA-256 일치");
                else {
                    mismatched++;
                    if (session != null) uploads.closeImportSession(session, false);
                    imports.resetUpload(item.getId(), "수신 파일이 manifest SHA-256·크기와 다릅니다. 패키지 원본 파일을 다시 전송하세요.");
                }
            }
            if (mismatched > 0) {
                imports.transition(batchId, "ANALYZING", "RECEIVING", "HASH_MISMATCH",
                    "manifest 와 다른 파일 " + mismatched + "개를 버렸습니다. 같은 패키지 폴더로 다시 전송하세요.");
                return;
            }
            if (!uploads.importBindingGeneration(batch.getProjectId(),batch.getRepositoryFormat()).equals(batch.getBindingGeneration())) {
                imports.analyzed(batchId, "BLOCKED", "BINDING_CHANGED", "프로젝트 저장소 연결이 바뀌었습니다. batch 를 취소하고 다시 만드세요.", null);
                return;
            }
            var result = preflight.preflight(batchId);
            long conflicts = result.counts().getOrDefault(NexusDependencyImportPreflightService.CONFLICT, 0L);
            String next, code = null, message;
            if (!"COMPLETE".equals(batch.getServerStatus())) {
                next = "BLOCKED";
                code = analysis(batch).get("missingMetadata") instanceof List<?> l && !l.isEmpty() ? "MISSING_METADATA" : "BLOCKING_OMISSION";
                message = "메타데이터 부족 또는 차단 제외 항목이 있어 승인할 수 없습니다. 외부 PC 에서 보완한 새 패키지를 만드세요.";
            } else if (conflicts > 0) {
                next = "BLOCKED"; code = "REMOTE_CONFLICT";
                message = "원격에 다른 내용이 있는 파일 " + conflicts + "개가 있어 승인할 수 없습니다. 덮어쓰지 않습니다.";
            } else {
                next = "READY_FOR_APPROVAL";
                message = "분석 완료 · 새 파일 " + result.counts().get(NexusDependencyImportPreflightService.NEW) + "개, 동일 내용 "
                    + result.counts().get(NexusDependencyImportPreflightService.SAME_CONTENT) + "개";
            }
            imports.analyzed(batchId, next, code, message, result.preflightHash());
        } catch (Exception e) {
            log.warn("의존성 반입 batch {} 분석 실패: {}", batchId, e.toString());
            imports.analyzed(batchId, "BLOCKED", "PREFLIGHT_UNAVAILABLE",
                "원격 사전검사를 끝내지 못했습니다. Nexus 연결·권한을 확인한 뒤 다시 분석하세요.", null);
        }
    }

    // ---- approval ---------------------------------------------------------------------------------------------------

    public ImportView requestApproval(Long projectId, String batchId, String manifestHash, String reason, SecurityUserDetails actor) {
        assertRequest(actor, projectId);
        String why = reason(reason);
        NexusDependencyImportBatch batch = require(projectId, batchId);
        if (manifestHash == null || !manifestHash.equals(batch.getManifestHash()))
            throw conflict("MANIFEST_CHANGED", "검토한 manifest 와 다릅니다. 다시 조회하세요.");
        transaction.executeWithoutResult(tx -> {
            if (imports.requestApproval(batchId, manifestHash, actor.getId(), why) != 1)
                throw conflict("STATE_CHANGED", "승인을 요청할 수 있는 상태가 아닙니다(분석 완료·충돌 없음 필요).");
            audit.recordCurrentRequired("의존성 반입 승인 요청", "NexusDependencyImport", batchId,
                "manifest=" + manifestHash + " preflight=" + batch.getPreflightHash() + " reason=" + why, AuditResult.SUCCESS);
        });
        return view(imports.findBatch(batchId));
    }

    public ImportView approve(Long projectId, String batchId, String expectedPreflightHash, SecurityUserDetails actor) {
        assertApprove(actor, projectId);
        NexusDependencyImportBatch batch = require(projectId, batchId);
        if (actor.getId().equals(batch.getRequesterId()) || actor.getId().equals(batch.getCreatedById()))
            throw conflict("SELF_APPROVAL", "요청자 본인은 승인할 수 없습니다. 다른 승인자가 승인해야 합니다.");
        if (!"PENDING_APPROVAL".equals(batch.getStatus())) throw conflict("STATE_CHANGED", "승인 대기 상태가 아닙니다.");
        if (expectedPreflightHash == null || !expectedPreflightHash.equals(batch.getPreflightHash()))
            throw conflict("PREFLIGHT_CHANGED", "검토한 사전검사 결과와 다릅니다. 다시 조회해 검토하세요.");
        String generation = uploads.importBindingGeneration(projectId,batch.getRepositoryFormat());
        if (!generation.equals(batch.getBindingGeneration()))
            throw conflict("BINDING_CHANGED", "요청 후 프로젝트 저장소 연결이 바뀌었습니다. 승인하지 않았습니다.");
        transaction.executeWithoutResult(tx -> {
            if (guard.lockSingleton() == null) throw conflict("NO_GUARD", "실행 잠금이 없습니다.");
            guard.assertNoNexusMaintenance();
            if (imports.approve(batchId, actor.getId(), expectedPreflightHash, generation) != 1)
                throw conflict("STATE_CHANGED", "이미 처리됐거나 승인 조건이 바뀌었습니다. 다시 조회하세요.");
            imports.transitionItems(batchId, "RECEIVED", "QUEUED", "승인됨 · 게시 대기");
            audit.recordCurrentRequired("의존성 반입 승인", "NexusDependencyImport", batchId,
                "manifest=" + batch.getManifestHash() + " preflight=" + expectedPreflightHash + " binding=" + generation
                    + " repository=" + batch.getRepositoryName(), AuditResult.SUCCESS);
        });
        try { executor.submit(batchId); }
        catch (RuntimeException e) { log.warn("승인 batch {} 실행 예약 실패: {}", batchId, e.toString()); }
        return view(imports.findBatch(batchId));
    }

    public ImportView reject(Long projectId, String batchId, String reason, SecurityUserDetails actor) {
        assertApprove(actor, projectId);
        String why = reason(reason);
        NexusDependencyImportBatch batch = require(projectId, batchId);
        if (actor.getId().equals(batch.getRequesterId()) || actor.getId().equals(batch.getCreatedById()))
            throw conflict("SELF_APPROVAL", "요청자 본인은 반려할 수 없습니다. 요청을 취소하세요.");
        transaction.executeWithoutResult(tx -> {
            if (imports.decide(batchId, "PENDING_APPROVAL", "REJECTED", actor.getId(), why, "반려됨") != 1)
                throw conflict("STATE_CHANGED", "승인 대기 상태가 아닙니다.");
            audit.recordCurrentRequired("의존성 반입 반려", "NexusDependencyImport", batchId, "reason=" + why, AuditResult.SUCCESS);
        });
        executor.closeSessions(batchId, false);
        return view(imports.findBatch(batchId));
    }

    static final Set<String> CANCELLABLE = Set.of("RECEIVING", "BLOCKED", "READY_FOR_APPROVAL", "PENDING_APPROVAL", "APPROVED", "FAILED");

    /** 게시 전이면 즉시 취소, 게시 중이면 다음 파일 전에 멈추도록 요청한다. 이미 등록한 원격 파일은 삭제하지 않는다. */
    public ImportView cancel(Long projectId, String batchId, SecurityUserDetails actor) {
        if (!canRequest(actor, projectId) && !canApprove(actor, projectId)) throw forbidden("반입 batch 를 취소할 권한이 없습니다.");
        NexusDependencyImportBatch batch = require(projectId, batchId);
        if (!"SUPER_ADMIN".equals(actor.getRole()) && !actor.getId().equals(batch.getCreatedById())
                && !actor.getId().equals(batch.getRequesterId()))
            throw forbidden("batch 를 만든 사용자나 승인 요청자만 취소할 수 있습니다.");
        boolean[] closed = {false};
        transaction.executeWithoutResult(tx -> {
            if (guard.lockSingleton() == null) throw conflict("NO_GUARD", "실행 잠금이 없습니다.");
            NexusDependencyImportBatch current = imports.lockBatch(batchId);
            if ("PUBLISHING".equals(current.getStatus())) {
                imports.requestCancel(batchId);
                audit.recordCurrentRequired("의존성 반입 게시 중 취소 요청", "NexusDependencyImport", batchId,
                    "다음 파일 전 중단 · 등록된 원격 파일 유지", AuditResult.SUCCESS);
                return;
            }
            if (!CANCELLABLE.contains(current.getStatus()) || ("FAILED".equals(current.getStatus()) && current.isRemoteStarted()))
                throw conflict("STATE_CHANGED", "지금 상태(" + current.getStatus() + ")에서는 취소할 수 없습니다. 결과 확인 또는 선택 재시도를 사용하세요.");
            if (imports.decide(batchId, current.getStatus(), "CANCELLED", null, null, "취소됨 · 원격에 쓴 파일 없음") != 1)
                throw conflict("STATE_CHANGED", "batch 상태가 바뀌었습니다. 다시 조회하세요.");
            audit.recordCurrentRequired("의존성 반입 batch 취소", "NexusDependencyImport", batchId,
                "from=" + current.getStatus(), AuditResult.SUCCESS);
            closed[0] = true;
        });
        if (closed[0]) executor.closeSessions(batchId, false);
        return view(imports.findBatch(batchId));
    }

    /**
     * SUPER_ADMIN 전용 감사 출구: 원격 결과를 확정할 수 없는 batch(VERIFY_REQUIRED) 또는 원격 쓰기 뒤 멈춘 PARTIAL/FAILED 를
     * 사유와 함께 닫는다. 미확정 item 은 UNRESOLVED 로 남기고 서버 임시 파일을 정리한다. 원격 파일은 삭제하지 않는다.
     * 유지보수 guard 차단이 풀리므로 Nexus 상태는 운영자가 직접 확인해야 한다.
     */
    public ImportView closeUnresolved(Long projectId, String batchId, String reason, SecurityUserDetails actor) {
        if (actor == null || !"SUPER_ADMIN".equals(actor.getRole())) throw forbidden("최고 관리자만 미해결로 종료할 수 있습니다.");
        String why = reason(reason);
        NexusDependencyImportBatch batch = require(projectId, batchId);
        if (executor.running(batchId)) throw conflict("RUNNING", "게시가 진행 중입니다. 끝난 뒤 다시 시도하세요.");
        transaction.executeWithoutResult(tx -> {
            if (guard.lockSingleton() == null) throw conflict("NO_GUARD", "실행 잠금이 없습니다.");
            NexusDependencyImportBatch current = imports.lockBatch(batchId);
            boolean closable = "VERIFY_REQUIRED".equals(current.getStatus())
                || (Set.of("PARTIAL", "FAILED").contains(current.getStatus()) && current.isRemoteStarted());
            if (!closable) throw conflict("NOT_CLOSABLE", "결과 미확정이거나 원격 쓰기 뒤 멈춘 batch 만 미해결로 종료할 수 있습니다.");
            int unresolved = imports.transitionItems(batchId, "VERIFY_REQUIRED", "UNRESOLVED", "관리자 미해결 종료 · 원격 상태 직접 확인 필요")
                + imports.transitionItems(batchId, "PUBLISHING", "UNRESOLVED", "관리자 미해결 종료 · 원격 상태 직접 확인 필요");
            if (imports.decide(batchId, current.getStatus(), "CLOSED_UNRESOLVED", actor.getId(), why,
                    "관리자 미해결 종료 · 원격 파일은 삭제하지 않음") != 1)
                throw conflict("STATE_CHANGED", "batch 상태가 바뀌었습니다. 다시 조회하세요.");
            audit.recordCurrentRequired("의존성 반입 미해결 종료", "NexusDependencyImport", batchId,
                "from=" + current.getStatus() + " unresolvedItems=" + unresolved + " reason=" + why, AuditResult.SUCCESS);
        });
        executor.closeSessions(batchId, false);
        return view(imports.findBatch(batchId));
    }

    /** 원격 없음(또는 checksum 누락)이 확인된 FAILED 항목만 같은 승인으로 다시 보낸다. CONFLICT 는 재시도하지 않는다. */
    public ImportView retrySelected(Long projectId, String batchId, List<String> itemIds, SecurityUserDetails actor) {
        assertRequest(actor, projectId);
        if (itemIds == null || itemIds.isEmpty() || itemIds.size() > 20_000 || new HashSet<>(itemIds).size() != itemIds.size())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "재시도할 파일을 선택하세요.");
        itemIds.forEach(NexusDependencyImportService::requireId);
        NexusDependencyImportBatch batch = require(projectId, batchId);
        if (!Set.of("PARTIAL", "FAILED").contains(batch.getStatus()) || !batch.isRemoteStarted() || batch.getApprovedAt() == null)
            throw conflict("NOT_RETRYABLE", "결과 확인으로 확정된 부분 완료·실패 batch 만 선택 재시도할 수 있습니다.");
        String generation = uploads.importBindingGeneration(projectId,batch.getRepositoryFormat());
        if (!generation.equals(batch.getBindingGeneration()))
            throw conflict("BINDING_CHANGED", "승인 후 프로젝트 저장소 연결이 바뀌었습니다. 새 batch 로 다시 승인받으세요.");
        transaction.executeWithoutResult(tx -> {
            if (guard.lockSingleton() == null) throw conflict("NO_GUARD", "실행 잠금이 없습니다.");
            guard.assertNoNexusMaintenance();
            for (String id : itemIds) {
                NexusDependencyImportItem item = imports.item(batchId, id);
                if (item == null || !"FAILED".equals(item.getStatus()))
                    throw conflict("ITEM_NOT_RETRYABLE", "원격 없음이 확인된 실패 파일만 재시도할 수 있습니다.");
                if (imports.transitionItem(id, "FAILED", "QUEUED", "선택 재시도 · 게시 전 원격 재확인") != 1)
                    throw conflict("STATE_CHANGED", "파일 상태가 바뀌었습니다. 다시 조회하세요.");
            }
            if (imports.transition(batchId, batch.getStatus(), "APPROVED", null, "선택 재시도 " + itemIds.size() + "개 · 게시 대기") != 1)
                throw conflict("STATE_CHANGED", "batch 상태가 바뀌었습니다. 다시 조회하세요.");
            audit.recordCurrentRequired("의존성 반입 선택 재시도", "NexusDependencyImport", batchId,
                "items=" + itemIds.size() + " approvedPreflight=" + batch.getApprovedPreflightHash(), AuditResult.SUCCESS);
        });
        try { executor.submit(batchId); }
        catch (RuntimeException e) { log.warn("재시도 batch {} 실행 예약 실패: {}", batchId, e.toString()); }
        return view(imports.findBatch(batchId));
    }

    // ---- views ------------------------------------------------------------------------------------------------------

    public List<ImportView> list(Long projectId, SecurityUserDetails actor) {
        permissions.assertPermission(actor, projectId, ProjectPermissionType.PROJECT_VIEW);
        imports.expireLeases();
        return imports.recentBatches(projectId).stream().map(this::view).toList();
    }

    public ImportView get(Long projectId, String batchId, SecurityUserDetails actor) {
        permissions.assertPermission(actor, projectId, ProjectPermissionType.PROJECT_VIEW);
        imports.expireLeases();
        return view(require(projectId, batchId));
    }

    public ImportReport report(Long projectId, String batchId, SecurityUserDetails actor) {
        permissions.assertPermission(actor, projectId, ProjectPermissionType.PROJECT_VIEW);
        imports.expireLeases();
        return report(projectId, batchId);
    }

    private ImportReport report(Long projectId, String batchId) {
        NexusDependencyImportBatch batch = require(projectId, batchId);
        List<NexusDependencyImportItem> all = imports.items(batchId);
        Comparator<NexusDependencyImportItem> problemsFirst = Comparator.comparingInt(i -> rank(i));
        List<ItemView> items = all.stream().sorted(problemsFirst.thenComparing(NexusDependencyImportItem::getTargetPath)).limit(5000)
            .map(i -> new ItemView(i.getId(), i.getTargetPath(), i.getSizeBytes(), i.getSha256(), i.getItemRole(), i.getOrigins(),
                i.getAction(), i.getStatus(), i.getRemoteSha256(), i.getChecksumStatus(), i.getAttempts(), i.getMessage(), i.getUploadId()))
            .toList();
        return new ImportReport(view(batch), items, all.size() > items.size(), analysis(batch));
    }

    private static int rank(NexusDependencyImportItem item) {
        return switch (item.getStatus()) {
            case "CONFLICT", "VERIFY_REQUIRED", "FAILED", "PUBLISHING", "REAPPROVAL_REQUIRED", "UNRESOLVED" -> 0;
            case "PENDING" -> 1;
            default -> NexusDependencyImportPreflightService.CONFLICT.equals(item.getAction()) ? 0
                : NexusDependencyImportPreflightService.SAME_CONTENT.equals(item.getAction()) ? 2 : 3;
        };
    }

    public ImportView view(NexusDependencyImportBatch batch) {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String key : List.of("PENDING", "RECEIVED", "QUEUED", "PUBLISHING", "COMPLETED", "SKIPPED", "VERIFY_REQUIRED", "FAILED",
                "CONFLICT", "REAPPROVAL_REQUIRED", "UNRESOLVED", "NEW", "SAME_CONTENT", "REMOTE_CONFLICT")) counts.put(key, 0L);
        for (var c : imports.itemCounts(batch.getId())) {
            counts.merge(c.getStatus(), c.getCnt(), Long::sum);
            if (c.getAction() != null)
                counts.merge(NexusDependencyImportPreflightService.CONFLICT.equals(c.getAction()) ? "REMOTE_CONFLICT" : c.getAction(), c.getCnt(), Long::sum);
        }
        return new ImportView(batch.getId(), batch.getProjectId(), batch.getStatus(), batch.getManifestHash(), batch.getReportHash(),
            batch.getBindingGeneration(), batch.getPreflightHash(), batch.getApprovedPreflightHash(), batch.getRepositoryName(),
            batch.getPathNamespace(), batch.getFileCount(), batch.getTotalBytes(), counts, batch.getErrorCode(), batch.getMessage(),
            batch.getCreatedById(), batch.getRequesterId(), batch.getApproverId(), batch.getRequestReason(), batch.getDecisionReason(),
            batch.getClientStatus(), batch.getServerStatus(), batch.isRemoteStarted(),
            executor.running(batch.getId()) || executor.running("analyze:" + batch.getId()),
            batch.getCreatedAt(), batch.getUpdatedAt(), batch.getApprovedAt(), batch.getFinishedAt());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> analysis(NexusDependencyImportBatch batch) {
        String text = batch.getAnalysisJson();
        if (text == null) {
            NexusDependencyImportBatch full = imports.findBatch(batch.getId());
            text = full == null ? null : full.getAnalysisJson();
        }
        try { return text == null ? Map.of() : json.readValue(text, LinkedHashMap.class); }
        catch (Exception e) { return Map.of("error", "분석 결과를 읽을 수 없습니다."); }
    }

    private String analysisJson(NexusDependencyManifestService.ParsedManifest parsed) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("integrities", parsed.integrities());
        value.put("format", parsed.format());
        value.put("serverStatus", parsed.serverStatus());
        value.put("clientStatus", parsed.clientStatus());
        value.put("clientStatusDisagrees", parsed.clientStatusDisagrees());
        value.put("missingMetadata", parsed.missingMetadata().stream().limit(1000).toList());
        value.put("missingMetadataTotal", parsed.missingMetadata().size());
        value.put("blockingOmissions", parsed.blockingOmissions().stream().limit(1000).toList());
        value.put("blockingOmissionsTotal", parsed.blockingOmissions().size());
        value.put("omissionsListed", parsed.omissions());
        value.put("unresolvedReferences", parsed.unresolvedReferences());
        value.put("warnings", parsed.warnings());
        value.put("note", "패키지 검사와 Nexus 등록은 빌드 성공을 뜻하지 않습니다. 전이 의존성 완전성은 빈 캐시 CI 로 확인하세요.");
        return json.writeValueAsString(value);
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    NexusDependencyManifestService.Limits limits() {
        return new NexusDependencyManifestService.Limits(
            positive("nexus.dependency.import.max-files", 20_000),
            positive("nexus.dependency.import.max-total-bytes", 10L << 30),
            positive("nexus.dependency.import.max-file-bytes", 2L << 30));
    }

    private long positive(String key, long fallback) {
        try {
            long value = Long.parseLong(settings.get(key, String.valueOf(fallback)).trim());
            if (value <= 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException e) { throw new IllegalStateException(key + " 설정은 양의 정수여야 합니다."); }
    }

    NexusDependencyImportBatch require(Long projectId, String batchId) {
        NexusDependencyImportBatch batch = imports.findBatch(requireId(batchId));
        if (batch == null || !projectId.equals(batch.getProjectId()))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "반입 batch 를 찾을 수 없습니다.");
        return batch;
    }

    static String requireId(String id) {
        if (id == null || !id.matches("[0-9a-f-]{36}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "식별자가 올바르지 않습니다.");
        return id;
    }

    private static String reason(String reason) {
        String value = reason == null ? "" : reason.trim();
        if (value.isEmpty() || value.length() > 500) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "사유를 1~500자로 입력하세요.");
        return value;
    }

    private static ResponseStatusException conflict(String code, String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
    private static ResponseStatusException forbidden(String message) { return new ResponseStatusException(HttpStatus.FORBIDDEN, message); }
}
