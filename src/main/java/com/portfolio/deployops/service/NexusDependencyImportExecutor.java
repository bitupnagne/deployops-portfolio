package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.domain.NexusDependencyImportBatch;
import com.portfolio.deployops.domain.NexusDependencyImportItem;
import com.portfolio.deployops.domain.NexusDependencyUpload;
import com.portfolio.deployops.repository.ExecutionGuardRepository;
import com.portfolio.deployops.repository.NexusDependencyImportRepository;
import com.portfolio.deployops.repository.NexusDependencyUploadRepository;
import jakarta.annotation.PreDestroy;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * 승인된 batch 의 유일한 Maven 게시 경로. 단건 publish API 는 Maven 을 거부한다.
 *
 * <p>순서: (1) 원격 쓰기 전 모든 대상의 원격 상태를 다시 조회해 승인 시점 판정과 비교한다. 충돌이나 판정 변경이
 * 하나라도 있으면 어떤 PUT 도 하지 않고 batch 전체를 멈춘다. (2) 파일마다 PUBLISHING 을 먼저 영속한 뒤 게시 직전 원격을
 * 한 번 더 확인하고, 로컬 SHA-256 을 다시 계산해 승인한 bytes 일 때만 PUT 한다. (3) 응답 유실·확인 실패는
 * VERIFY_REQUIRED 로 남기고 즉시 멈춘다. 이후 자동 재전송은 없으며 결과 확인(원격 조회)에서 없음이 확인된 항목만
 * 선택 재시도로 다시 보낸다. 이미 성공한 파일은 자동 삭제하지 않는다.
 *
 * <p>lease: 모든 item 저장은 "item 기대 상태 + batch PUBLISHING" CAS 이다. 실행기가 오래 멈춰 lease 가 만료되면
 * (batch VERIFY_REQUIRED) 다음 저장·heartbeat 가 0행이 되어 {@link LeaseLost} 로 즉시 멈추며 더 이상 PUT 하지 않는다.
 */
@Slf4j
@Service
public class NexusDependencyImportExecutor {
    private final NexusDependencyImportRepository imports;
    private final NexusDependencyUploadRepository uploadRows;
    private final NexusDependencyUploadService uploads;
    private final NexusDependencyImportPreflightService preflight;
    private final ExecutionGuardRepository guard;
    private final TransactionTemplate transaction;
    private final AuditLogService audit;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "nexus-dependency-import"); t.setDaemon(true); return t;
    });
    private final ConcurrentMap<String, Future<?>> tasks = new ConcurrentHashMap<>();

    public NexusDependencyImportExecutor(NexusDependencyImportRepository imports, NexusDependencyUploadRepository uploadRows,
            NexusDependencyUploadService uploads, NexusDependencyImportPreflightService preflight,
            ExecutionGuardRepository guard, TransactionTemplate transaction, AuditLogService audit) {
        this.imports = imports; this.uploadRows = uploadRows; this.uploads = uploads; this.preflight = preflight;
        this.guard = guard; this.transaction = transaction; this.audit = audit;
    }

    /** lease 를 잃었다: 다른 경로(만료·결과 확인)가 상태를 소유한다. 더 쓰지 않고 멈춘다. */
    static final class LeaseLost extends RuntimeException {
        LeaseLost() { super("게시 lease 를 잃었습니다. 결과 확인으로 원격 상태를 대조하세요.", null, false, false); }
    }

    public boolean running(String batchId) { return tasks.containsKey(batchId); }

    /** 다른 batch 분석 등 읽기 작업도 같은 단일 실행기에서 순서대로 처리한다. */
    public void submitTask(String key, Runnable task) {
        FutureTask<Void> future = new FutureTask<>(() -> { try { task.run(); } finally { tasks.remove(key); } return null; });
        if (tasks.putIfAbsent(key, future) != null) throw conflict("같은 batch 작업이 이미 진행 중입니다.");
        try { worker.execute(future); }
        catch (RuntimeException e) { tasks.remove(key); throw e; }
    }

    public void submit(String batchId) {
        submitTask(batchId, () -> {
            try { executeApproved(batchId); }
            catch (Exception e) { log.warn("의존성 반입 batch {} 실행 중단: {}", batchId, e.toString()); }
        });
    }

    /** 동기 실행(시험·재개용). 선점하지 못하면 아무 원격 작업도 하지 않는다. */
    public void executeApproved(String batchId) throws Exception {
        NexusDependencyImportBatch claimed = claim(batchId);
        if (claimed == null) return;
        boolean strict = !claimed.isRemoteStarted();
        Outcome outcome = new Outcome();
        Lease lease = new Lease(batchId);
        try {
            if (!checkBeforeWrite(claimed, strict, outcome, lease)) { settle(claimed, outcome); return; }
            try {
                audit.record("system", "의존성 반입 batch 게시 시작", "NexusDependencyImport", batchId,
                    claimed.getRepositoryName() + " manifest=" + claimed.getManifestHash() + " preflight=" + claimed.getApprovedPreflightHash(),
                    AuditResult.SUCCESS, null);
            } catch (RuntimeException auditFailure) {
                outcome.stop("AUDIT_UNAVAILABLE", "감사 기록을 남기지 못해 Nexus 에 쓰지 않았습니다.");
                revertQueued(claimed, strict, "감사 기록 실패로 게시하지 않음");
                settle(claimed, outcome);
                return;
            }
            for (NexusDependencyImportItem item : imports.items(batchId)) {
                if (!"QUEUED".equals(item.getStatus())) continue;
                NexusDependencyImportBatch current = imports.findBatch(batchId);
                if (!"PUBLISHING".equals(current.getStatus())) throw new LeaseLost();
                if (current.isCancelRequested()) { outcome.stop("CANCEL_REQUESTED", "취소 요청으로 나머지 파일을 게시하지 않았습니다."); break; }
                if (!publishItem(claimed, item, outcome, lease)) break;
            }
            revertQueued(claimed, strict, outcome.code == null ? "게시되지 않음" : "앞선 파일 문제로 게시하지 않음 · 결과 확인 후 선택 재시도");
            settle(claimed, outcome);
        } catch (LeaseLost lost) {
            log.warn("의존성 반입 batch {} lease 상실: 실행 중단(추가 PUT 없음)", batchId);
        } catch (Exception unexpected) {
            // 원격 결과를 알 수 없는 항목은 이미 VERIFY_REQUIRED 로 남아 있다. 남은 QUEUED 는 게시하지 않았다.
            outcome.stop("EXECUTOR_ERROR", "실행기가 중단됐습니다. 결과 확인으로 원격 상태를 대조하세요.");
            try { revertQueued(claimed, strict, "실행기 중단으로 게시하지 않음"); settle(claimed, outcome); }
            catch (RuntimeException ignored) { /* lease expiry exposes VERIFY_REQUIRED */ }
            throw unexpected;
        }
    }

    private NexusDependencyImportBatch claim(String batchId) {
        return transaction.execute(tx -> {
            if (guard.lockSingleton() == null) throw conflict("실행 잠금이 없습니다.");
            NexusDependencyImportBatch batch = imports.lockBatch(batchId);
            if (batch == null || !"APPROVED".equals(batch.getStatus())) return null;
            try { guard.assertNoNexusMaintenance(); }
            catch (ResponseStatusException e) { imports.heartbeatApproved(batchId, "Nexus 유지보수 종료 후 실행 재개를 누르세요."); return null; }
            if (uploadRows.active() != 0 || guard.dependencyWritesInProgress() != 0) {
                imports.heartbeatApproved(batchId, "다른 Nexus 등록·삭제(또는 결과 미확정)가 정리된 뒤 실행 재개를 누르세요.");
                return null;
            }
            if (imports.transition(batchId, "APPROVED", "PUBLISHING", null, "게시 전 원격 재확인 중") != 1) return null;
            imports.clearCancel(batchId);
            return imports.findBatch(batchId);
        });
    }

    private static final class Outcome {
        String code, message;
        void stop(String code, String message) { if (this.code == null) { this.code = code; this.message = message; } }
    }

    /** batch PUBLISHING heartbeat. 2초 간격으로만 DB 를 갱신하고, 0행(lease 상실)이면 표시해 다음 확인 지점에서 멈춘다. */
    private final class Lease {
        final String batchId;
        final AtomicLong last = new AtomicLong();
        final AtomicBoolean lost = new AtomicBoolean();
        Lease(String batchId) { this.batchId = batchId; }
        Runnable beat(String message) {
            return () -> {
                long now = System.nanoTime();
                if (now - last.get() > TimeUnit.SECONDS.toNanos(2)) { touch(message); last.set(now); }
            };
        }
        void touch(String message) {
            try {
                if (imports.heartbeat(batchId, message.length() > 900 ? message.substring(0, 900) : message) == 0) lost.set(true);
            } catch (RuntimeException ignored) { /* a missed heartbeat only shortens the lease */ }
        }
        void check() { if (lost.get()) throw new LeaseLost(); }
    }

    /** 쓰기 전 전체 재확인. 충돌/판정 변경이 하나라도 있으면 false 이며 어떤 PUT 도 하지 않는다. */
    private boolean checkBeforeWrite(NexusDependencyImportBatch batch, boolean strict, Outcome outcome, Lease lease) throws Exception {
        List<NexusDependencyImportItem> queued = imports.items(batch.getId()).stream().filter(i -> "QUEUED".equals(i.getStatus())).toList();
        String binding = uploads.importBindingGeneration(batch.getProjectId(),batch.getRepositoryFormat());
        if (!binding.equals(batch.getBindingGeneration())) {
            outcome.stop("BINDING_CHANGED", "승인 후 프로젝트 저장소 연결이 바뀌었습니다. 다시 분석·승인하세요.");
            revertQueued(batch, strict, "저장소 연결 변경으로 게시하지 않음");
            return false;
        }
        try { uploads.assertRepository(batch.getRepositoryName(), batch.getRepositoryFormat()); }
        catch (Exception e) {
            outcome.stop("REPOSITORY_POLICY", "대상 저장소 정책을 확인하지 못했습니다(ALLOW_ONCE·RELEASE). 게시하지 않았습니다.");
            revertQueued(batch, strict, "저장소 정책 확인 실패로 게시하지 않음");
            return false;
        }
        boolean ok = true;
        for (NexusDependencyImportItem item : queued) {
            lease.touch("게시 전 원격 재확인 · " + item.getTargetPath());
            lease.check();
            var remote = preflight.remote(batch, item.getTargetPath(), item.getSha256(), lease.beat("게시 전 원격 재확인 · " + item.getTargetPath()));
            lease.check();
            String approved = item.getAction();
            if ("DIFFERENT".equals(remote.state())) {
                item.setStatus("CONFLICT"); item.setAction(NexusDependencyImportPreflightService.CONFLICT);
                item.setRemoteSha256(remote.sha256()); item.setMessage("게시 직전 원격에 다른 내용이 생겼습니다. 덮어쓰지 않습니다.");
                save(item, "QUEUED");
                outcome.stop("REMOTE_CONFLICT", "원격에 다른 내용이 있는 파일이 있어 batch 전체를 게시 전에 멈췄습니다.");
                ok = false;
            } else if ("SAME".equals(remote.state())) {
                if (!NexusDependencyImportPreflightService.SAME_CONTENT.equals(approved)) {
                    item.setAction(NexusDependencyImportPreflightService.SAME_CONTENT); item.setRemoteSha256(remote.sha256());
                    item.setMessage("승인 후 같은 내용이 원격에 생김 · 다시 등록하지 않음"); save(item, "QUEUED");
                }
            } else if (NexusDependencyImportPreflightService.SAME_CONTENT.equals(approved)) {
                if (strict) {
                    item.setMessage("승인 후 원격 파일이 사라졌습니다. 다시 분석·승인하세요."); save(item, "QUEUED");
                    outcome.stop("PREFLIGHT_CHANGED", "승인 후 원격 상태가 바뀌었습니다. 다시 분석해 새 승인을 받으세요.");
                    ok = false;
                } else {
                    // 승인자가 '동일 내용·쓰지 않음'으로 본 파일을 재시도에서 새로 쓰지 않는다.
                    item.setStatus("REAPPROVAL_REQUIRED");
                    item.setMessage("승인 때 동일 내용이던 파일이 원격에서 사라졌습니다. 새 패키지 batch 로 다시 승인받으세요(이 batch 에서는 쓰지 않음).");
                    save(item, "QUEUED");
                }
            }
        }
        if (!ok) revertQueued(batch, strict, "다른 파일 충돌로 batch 전체를 게시하지 않음");
        return ok;
    }

    /** true=계속, false=batch 중단. 원격 쓰기 직전에 PUBLISHING 을 영속한다. */
    private boolean publishItem(NexusDependencyImportBatch batch, NexusDependencyImportItem item, Outcome outcome, Lease lease) throws Exception {
        item.setStatus("PUBLISHING"); item.setAttempts(item.getAttempts() + 1); item.setMessage("Nexus 게시 중");
        save(item, "QUEUED");
        Runnable beat = lease.beat("게시 중 · " + item.getTargetPath());
        String path = item.getTargetPath();
        boolean sidecars = !"npm".equals(batch.getRepositoryFormat()) && !path.toLowerCase(Locale.ROOT).matches(".*\\.(sha1|sha256|sha512|md5|asc)$");
        NexusDependencyImportPreflightService.Remote remote;
        try { remote = preflight.remote(batch, path, item.getSha256(), beat); }
        catch (Exception e) { lease.check(); return finishItem(item, "FAILED", null, "게시 직전 원격 확인 실패 · PUT 하지 않음", outcome, "REMOTE_UNAVAILABLE"); }
        lease.check();
        if ("DIFFERENT".equals(remote.state())) {
            item.setAction(NexusDependencyImportPreflightService.CONFLICT); item.setRemoteSha256(remote.sha256());
            return finishItem(item, "CONFLICT", null, "게시 직전 원격에 다른 내용이 생겼습니다. 덮어쓰지 않습니다.", outcome, "REMOTE_CONFLICT");
        }
        if ("SAME".equals(remote.state())) {
            item.setAction(NexusDependencyImportPreflightService.SAME_CONTENT); item.setRemoteSha256(remote.sha256());
            return checksums(batch, item, remote.hashes(), sidecars, "SKIPPED", "동일 내용 확인 · 본문 재등록 없음", outcome, beat, lease);
        }
        if (NexusDependencyImportPreflightService.SAME_CONTENT.equals(item.getAction())) {
            item.setStatus("PUBLISHING");
            return finishItem(item, batch.isRemoteStarted() ? "REAPPROVAL_REQUIRED" : "FAILED", null,
                "승인 때 동일 내용이던 파일이 원격에서 사라짐 · 이 batch 에서는 쓰지 않음(새 승인 필요)", outcome, "PREFLIGHT_CHANGED");
        }
        NexusDependencyUpload session = item.getUploadId() == null ? null : uploadRows.find(item.getUploadId());
        if (session == null || !Files.isRegularFile(uploads.payload(session), LinkOption.NOFOLLOW_LINKS)
                || !item.getSha256().equals(NexusDependencyUploadService.hash(uploads.payload(session), beat)))
            return finishItem(item, "FAILED", null, "수신 파일이 승인한 SHA-256 과 다릅니다. PUT 하지 않음", outcome, "LOCAL_CHANGED");
        lease.touch("게시 중 · " + path);
        lease.check();
        imports.markRemoteStarted(batch.getId());   // 실제 첫 원격 쓰기 직전에만 기록한다.
        try {
            if ("npm".equals(batch.getRepositoryFormat()))
                uploads.publishNpmApproved(batch.getNexusBaseUrl(),batch.getRepositoryName(),path,uploads.payload(session),beat);
            else uploads.publishApproved(batch.getNexusBaseUrl(), batch.getRepositoryName(), path, uploads.payload(session),
                    bytes -> beat.run());
        } catch (Exception lostResponse) {
            // r19 R10: 401/403 은 Nexus 가 응답으로 분명히 거절한 것이다(본문을 쓰지 않음). 미확정이 아니라 권한 실패로 두고 할 일을 보여 준다.
            NexusRefusalException refused = refusal(lostResponse, batch.getRepositoryFormat());
            if (refused != null) {
                log.warn("의존성 반입 batch {} 파일 등록 거부(권한): {} {}", batch.getId(), batch.getRepositoryName(), path);
                return finishItem(item, "FAILED", null, refused.getMessage() + " 이 파일은 Nexus 에 쓰이지 않았습니다. 권한을 넣은 뒤 [선택 재시도]를 누르세요.",
                    outcome, "PUBLISH_REFUSED");
            }
            log.warn("의존성 반입 batch {} 파일 등록 응답 미확인: {} {} ({})", batch.getId(), batch.getRepositoryName(), path, lostResponse.getClass().getSimpleName());
            return finishItem(item, "VERIFY_REQUIRED", null, "Nexus 게시 응답을 확인하지 못했습니다. 결과 확인 전 재전송하지 않습니다.",
                outcome, "PUBLISH_UNCONFIRMED");
        }
        NexusDependencyImportPreflightService.Remote after;
        try { after = preflight.remote(batch, path, item.getSha256(), beat); }
        catch (Exception e) {
            return finishItem(item, "VERIFY_REQUIRED", null, "게시 후 원격 파일 확인 실패 · 결과 확인 필요", outcome, "VERIFY_UNAVAILABLE");
        }
        if (!"SAME".equals(after.state()))
            return finishItem(item, "VERIFY_REQUIRED", null, "게시 응답 후 원격 SHA-256 을 확인하지 못했습니다.", outcome, "VERIFY_MISMATCH");
        item.setRemoteSha256(after.sha256());
        return checksums(batch, item, after.hashes(), sidecars, "COMPLETED", "Nexus 등록·SHA-256·checksum 확인 완료", outcome, beat, lease);
    }

    /** sidecar: 기존 값이 본문과 다르면 결정적 충돌(CHECKSUM_CONFLICT), 누락만 등록, 등록 실패는 미확정. */
    private boolean checksums(NexusDependencyImportBatch batch, NexusDependencyImportItem item, Map<String, String> hashes,
                              boolean sidecars, String done, String message, Outcome outcome, Runnable beat, Lease lease) {
        if (!sidecars) return finishItem(item, done, "NOT_APPLICABLE", message, outcome, null);
        Map<String, String> state;
        try { state = uploads.checksumState(batch.getNexusBaseUrl(), batch.getRepositoryName(), item.getTargetPath(), hashes); }
        catch (Exception e) {
            lease.check();
            return finishItem(item, "VERIFY_REQUIRED", "UNCONFIRMED", "본문 일치 · Maven checksum 상태 조회 실패", outcome, "CHECKSUM_UNCONFIRMED");
        }
        lease.check();
        if (state.containsValue("MISMATCH")) {
            return finishItem(item, "CONFLICT", "MISMATCH", "[CHECKSUM_CONFLICT] 원격 Maven checksum 이 본문과 다릅니다(" + state
                + "). 덮어쓰지 않습니다. Nexus 에서 직접 확인하세요.", outcome, "CHECKSUM_CONFLICT");
        }
        if (!state.containsValue("MISSING")) return finishItem(item, done, "VERIFIED", message, outcome, null);
        imports.markRemoteStarted(batch.getId());
        try {
            boolean complete = uploads.publishChecksums(batch.getNexusBaseUrl(), batch.getRepositoryName(), item.getTargetPath(), hashes, beat);
            lease.check();
            if (complete) return finishItem(item, done, "VERIFIED", message, outcome, null);
        } catch (LeaseLost lost) { throw lost; }
        catch (Exception ignored) { /* fall through: uncertain sidecar state */ }
        return finishItem(item, "VERIFY_REQUIRED", "UNCONFIRMED", "본문 일치 · Maven checksum 등록 결과 미확정", outcome, "CHECKSUM_UNCONFIRMED");
    }

    /** Maven 은 NexusRefusalException, npm 은 NPM_PUBLISH_HTTP_401/403 로 오는 "분명한 거절"만 골라낸다(그 밖은 미확정). */
    static NexusRefusalException refusal(Throwable failure, String format) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof NexusRefusalException refused) return refused;
            if (cause instanceof java.io.IOException && cause.getMessage() != null
                    && cause.getMessage().matches("NPM_PUBLISH_HTTP_40[13]"))
                return NexusRefusalException.denied("파일 등록", format, "add·edit");
            if (cause.getCause() == cause) break;
        }
        return null;
    }

    private boolean finishItem(NexusDependencyImportItem item, String status, String checksum, String message, Outcome outcome, String stopCode) {
        String expected = item.getStatus();
        item.setStatus(status); item.setChecksumStatus(checksum); item.setMessage(message);
        save(item, expected);
        if (stopCode == null || "REAPPROVAL_REQUIRED".equals(status)) return true;
        outcome.stop(stopCode, message);
        return false;
    }

    private void save(NexusDependencyImportItem item, String expected) {
        if (imports.saveItemWhilePublishing(item, expected) != 1) throw new LeaseLost();
    }

    /** 이번 실행에서 게시하지 않은 QUEUED 를 되돌린다. 원격에 쓴 적 없는 첫 실행이면 재분석 가능한 RECEIVED 로. */
    private void revertQueued(NexusDependencyImportBatch batch, boolean strict, String message) {
        boolean written = imports.findBatch(batch.getId()).isRemoteStarted();
        imports.transitionItems(batch.getId(), "QUEUED", strict && !written ? "RECEIVED" : "FAILED", message);
    }

    private void settle(NexusDependencyImportBatch batch, Outcome outcome) {
        var counts = new HashMap<String, Long>();
        imports.itemCounts(batch.getId()).forEach(c -> counts.merge(c.getStatus(), c.getCnt(), Long::sum));
        long total = counts.values().stream().mapToLong(Long::longValue).sum();
        long done = counts.getOrDefault("COMPLETED", 0L) + counts.getOrDefault("SKIPPED", 0L);
        boolean written = imports.findBatch(batch.getId()).isRemoteStarted();
        String next, message = outcome.message;
        if (counts.getOrDefault("VERIFY_REQUIRED", 0L) + counts.getOrDefault("PUBLISHING", 0L) > 0) {
            next = "VERIFY_REQUIRED";
            message = (message == null ? "" : message + " ") + "결과 확인으로 원격 상태를 먼저 대조하세요.";
        } else if (done == total) { next = "COMPLETED"; message = "모든 파일 Nexus 등록 또는 동일 내용 확인 완료"; }
        else if ("CANCEL_REQUESTED".equals(outcome.code) && !written) next = "CANCELLED";
        else if (!written) next = "FAILED";
        else {
            next = done > 0 ? "PARTIAL" : "FAILED";
            if (counts.getOrDefault("REAPPROVAL_REQUIRED", 0L) > 0 && message == null)
                message = "재승인이 필요한 파일이 있습니다(승인 때 동일 내용이던 파일이 사라짐). 새 batch 로 반입하세요.";
        }
        String code = "COMPLETED".equals(next) ? null : outcome.code;
        if (imports.finish(batch.getId(), "PUBLISHING", next, code, message == null ? next : message) != 1) return;   // lease 상실
        if (Set.of("COMPLETED", "CANCELLED").contains(next)) closeSessions(batch.getId(), "COMPLETED".equals(next));
        try {
            audit.record("system", "의존성 반입 batch 게시 결과", "NexusDependencyImport", batch.getId(),
                next + " done=" + done + "/" + total + (code == null ? "" : " code=" + code),
                "COMPLETED".equals(next) ? AuditResult.SUCCESS : AuditResult.FAIL, null);
        } catch (RuntimeException e) { log.error("의존성 반입 결과 감사 기록 실패 batch={}: {}", batch.getId(), e.toString()); }
    }

    public void closeSessions(String batchId, boolean completed) {
        for (NexusDependencyImportItem item : imports.items(batchId)) {
            if (item.getUploadId() == null) continue;
            NexusDependencyUpload session = uploadRows.find(item.getUploadId());
            if (session != null) uploads.closeImportSession(session, completed);
        }
    }

    private static ResponseStatusException conflict(String message) { return new ResponseStatusException(HttpStatus.CONFLICT, message); }

    @PreDestroy public void stop() { worker.shutdownNow(); }
}
