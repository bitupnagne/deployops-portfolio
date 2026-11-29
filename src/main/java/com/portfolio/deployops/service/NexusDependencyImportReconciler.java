package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.domain.NexusDependencyImportBatch;
import com.portfolio.deployops.domain.NexusDependencyImportItem;
import com.portfolio.deployops.repository.NexusDependencyImportRepository;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * 미확정(VERIFY_REQUIRED) 결과의 재조정. 원격 조회만 하며 PUT·DELETE 를 하지 않는다.
 * <ul>
 *   <li>원격 없음은 같은 저장소 목록 조회가 성공해 읽기 권한이 확인된 경우에만 믿는다(404 가 권한 부족일 수 있음).</li>
 *   <li>결정적 결과는 확정한다: 없음 → FAILED(선택 재시도), 같은 내용+checksum 일치 → COMPLETED/SKIPPED,
 *       checksum 누락 → FAILED(MISSING), 다른 본문 → CONFLICT, checksum 불일치 → CONFLICT(CHECKSUM_CONFLICT).</li>
 *   <li>조회 오류(403·연결 실패)는 미해결로 남긴다. 계속 풀리지 않으면 SUPER_ADMIN 의 감사되는 '미해결 종료'를 쓴다.</li>
 *   <li>item 결과·batch 상태·감사는 한 트랜잭션이다. 감사 실패 시 모두 되돌린다.</li>
 * </ul>
 */
@Service
public class NexusDependencyImportReconciler {
    private final NexusDependencyImportRepository imports;
    private final NexusDependencyImportPreflightService preflight;
    private final NexusMetadataService nexus;
    private final NexusDependencyImportExecutor executor;
    private final TransactionTemplate transaction;
    private final AuditLogService audit;
    private final Set<String> reconciling = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public NexusDependencyImportReconciler(NexusDependencyImportRepository imports, NexusDependencyImportPreflightService preflight,
            NexusMetadataService nexus, NexusDependencyImportExecutor executor, TransactionTemplate transaction, AuditLogService audit) {
        this.imports = imports; this.preflight = preflight; this.nexus = nexus; this.executor = executor;
        this.transaction = transaction; this.audit = audit;
    }

    private record Result(NexusDependencyImportItem item, String expected) {}

    public NexusDependencyImportBatch reconcile(String batchId) {
        imports.expireLeases();
        if (executor.running(batchId)) throw conflict("게시가 진행 중입니다. 끝난 뒤 결과를 확인하세요.");
        NexusDependencyImportBatch batch = imports.findBatch(batchId);
        if (batch == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "반입 batch 를 찾을 수 없습니다.");
        if ("APPROVED".equals(batch.getStatus())) {   // 실행기 재시작·대기 뒤 재개. 아직 원격 쓰기를 시작하지 않은 상태다.
            executor.submit(batchId);
            return imports.findBatch(batchId);
        }
        if (!"VERIFY_REQUIRED".equals(batch.getStatus())) throw conflict("결과 확인이 필요한 batch 가 아닙니다.");
        if (!reconciling.add(batchId)) throw conflict("결과 확인이 이미 진행 중입니다.");
        try {
            boolean readable = readable(batch);
            List<Result> results = new ArrayList<>();
            int unresolved = 0;
            for (NexusDependencyImportItem item : imports.items(batchId)) {
                if (!Set.of("VERIFY_REQUIRED", "PUBLISHING").contains(item.getStatus())) continue;
                String expected = item.getStatus();
                if (check(batch, item, readable)) results.add(new Result(item, expected)); else unresolved++;
            }
            final int remaining = unresolved;
            transaction.executeWithoutResult(tx -> {
                for (Result result : results)
                    if (imports.saveItemIf(result.item(), result.expected()) != 1)
                        throw conflict("다른 요청이 같은 파일 상태를 바꿨습니다. 다시 결과 확인하세요.");
                if (remaining == 0)   // 중단된 실행이 남긴 미게시 항목: 원격에 쓰지 않았으므로 선택 재시도 대상으로 둔다.
                    imports.transitionItems(batchId, "QUEUED", "FAILED", "게시되지 않음 · 선택 재시도 가능");
                var counts = new HashMap<String, Long>();
                imports.itemCounts(batchId).forEach(c -> counts.merge(c.getStatus(), c.getCnt(), Long::sum));
                long total = counts.values().stream().mapToLong(Long::longValue).sum();
                long done = counts.getOrDefault("COMPLETED", 0L) + counts.getOrDefault("SKIPPED", 0L);
                String next = remaining > 0 ? null : done == total ? "COMPLETED" : done > 0 ? "PARTIAL" : "FAILED";
                if (next == null) {
                    imports.transition(batchId, "VERIFY_REQUIRED", "VERIFY_REQUIRED", readable ? "RECONCILE_UNAVAILABLE" : "REPOSITORY_UNREADABLE",
                        "원격 조회로 확정하지 못한 파일 " + remaining + "개가 있습니다." + (readable ? "" : " 저장소 목록 조회 권한·연결을 확인하세요.")
                            + " Nexus 를 확인한 뒤 다시 결과 확인하거나, 관리자가 '미해결로 종료'할 수 있습니다.");
                } else if (imports.finish(batchId, "VERIFY_REQUIRED", next, "COMPLETED".equals(next) ? null : "RECONCILED",
                        "COMPLETED".equals(next) ? "결과 확인 완료 · 모든 파일 등록 또는 동일 내용 확인"
                            : "결과 확인 완료 · 원격 없음이 확인된 파일만 선택 재시도할 수 있습니다.") != 1) {
                    throw conflict("batch 상태가 바뀌었습니다. 다시 조회하세요.");
                }
                audit.recordCurrentRequired("의존성 반입 결과 확인", "NexusDependencyImport", batchId,
                    "result=" + (next == null ? "VERIFY_REQUIRED" : next) + " done=" + done + "/" + total + " unresolved=" + remaining,
                    AuditResult.SUCCESS);
            });
            NexusDependencyImportBatch after = imports.findBatch(batchId);
            if ("COMPLETED".equals(after.getStatus())) executor.closeSessions(batchId, true);
            return after;
        } finally { reconciling.remove(batchId); }
    }

    /** 404 를 '없음'으로 믿기 전에 같은 저장소의 목록 조회가 되는지 확인한다. */
    private boolean readable(NexusDependencyImportBatch batch) {
        try { nexus.dependencyComponentPage(batch.getRepositoryName(), null, Map.of()); return true; }
        catch (Exception e) { return false; }
    }

    /** true=확정됨(item 필드 갱신). 조회 실패·읽기 권한 미확인 부재는 false(미해결). */
    private boolean check(NexusDependencyImportBatch batch, NexusDependencyImportItem item, boolean readable) {
        try {
            var remote = preflight.remote(batch, item.getTargetPath(), item.getSha256(), () -> {});
            switch (remote.state()) {
                case "ABSENT" -> {
                    if (!readable) return false;
                    item.setStatus("FAILED"); item.setChecksumStatus(null);
                    item.setMessage("원격 없음 확인 · 선택 재시도로 다시 보낼 수 있습니다.");
                }
                case "DIFFERENT" -> { item.setStatus("CONFLICT"); item.setRemoteSha256(remote.sha256());
                    item.setMessage("원격에 다른 내용이 있습니다. 덮어쓰지 않습니다."); }
                default -> {
                    item.setRemoteSha256(remote.sha256());
                    boolean sidecars = !"npm".equals(batch.getRepositoryFormat()) && !item.getTargetPath().toLowerCase(Locale.ROOT).matches(".*\\.(sha1|sha256|sha512|md5|asc)$");
                    Map<String, String> state = sidecars ? nexus.dependencyChecksumState(batch.getNexusBaseUrl(), batch.getRepositoryName(),
                        item.getTargetPath(), remote.hashes()) : Map.of();
                    if (state.containsValue("MISMATCH")) {
                        item.setStatus("CONFLICT"); item.setChecksumStatus("MISMATCH");
                        item.setMessage("[CHECKSUM_CONFLICT] 원격 Maven checksum 이 본문과 다릅니다(" + state + "). 덮어쓰지 않습니다.");
                    } else if (state.containsValue("MISSING")) {
                        item.setStatus("FAILED"); item.setChecksumStatus("MISSING");
                        item.setMessage("본문은 일치하나 Maven checksum 이 없습니다. 선택 재시도로 checksum 만 등록합니다.");
                    } else {
                        item.setStatus(NexusDependencyImportPreflightService.NEW.equals(item.getAction()) ? "COMPLETED" : "SKIPPED");
                        item.setChecksumStatus(sidecars ? "VERIFIED" : "NOT_APPLICABLE");
                        item.setMessage("결과 확인 · 원격 SHA-256 일치" + (sidecars ? "·checksum 확인" : ""));
                    }
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }
}
