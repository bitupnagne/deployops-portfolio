package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.DependencyImportHarness.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.portfolio.deployops.domain.UserRole;
import com.portfolio.deployops.service.FakeNexus.PutFault;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

/** 독립 review(2026-11-21) 확정·가능 결함의 회귀 시험(Task 2/3). */
class NexusDependencyImportReviewRegressionTest {
    static final String LIB_A_JAR = "com/acme/lib-a/1.0.0/lib-a-1.0.0.jar";
    static final String SOURCES = "com/acme/lib-a/1.0.0/lib-a-1.0.0-sources.jar";
    static final String UTIL_POM = "org/example/util/2.1/util-2.1.pom";
    @TempDir Path temp;
    DependencyImportHarness h;

    @BeforeEach void setup() throws Exception { h = new DependencyImportHarness(temp); }
    @AfterEach void close() { h.close(); }
    static int status(Throwable e) { return ((ResponseStatusException) e).getStatusCode().value(); }
    byte[] bytes(String path) throws Exception { return Files.readAllBytes(PACKAGES.resolve("complete/repository").resolve(path)); }
    void expire(String batchId) {
        h.db.jdbc.update("UPDATE nexus_dependency_import_batch SET status='VERIFY_REQUIRED',error_code='EXECUTOR_LEASE_EXPIRED' WHERE id=?", batchId);
        h.db.jdbc.update("UPDATE nexus_dependency_import_item SET status='VERIFY_REQUIRED' WHERE batch_id=? AND status='PUBLISHING'", batchId);
    }

    // #1 resume of an already fully received file is idempotent on the server
    @Test void resendingAFullyReceivedFileIsAcceptedAsAComparisonNotRejected() throws Exception {
        var requester = h.operator(10);
        var view = h.service.create(PROJECT, manifest("complete"), requester);
        var item = h.db.imports.items(view.batchId()).getFirst();
        var session = h.service.itemUpload(PROJECT, view.batchId(), item.getId(), requester);
        byte[] data = Files.readAllBytes(PACKAGES.resolve("complete/repository").resolve(item.getTargetPath()));
        h.uploads.chunk(session.getId(), PROJECT, 10L, 0, data.length, new ByteArrayInputStream(data));
        assertThat(h.service.itemUpload(PROJECT, view.batchId(), item.getId(), requester).getStatus()).isEqualTo("READY");
        assertThat(h.uploads.chunk(session.getId(), PROJECT, 10L, 0, data.length, new ByteArrayInputStream(data)).getStatus()).isEqualTo("READY");
        byte[] other = data.clone(); other[0] ^= 1;
        assertThatThrownBy(() -> h.uploads.chunk(session.getId(), PROJECT, 10L, 0, other.length, new ByteArrayInputStream(other)))
            .hasMessageContaining("내용이 다릅니다");
    }

    // #2 deterministic checksum mismatch is CONFLICT, not a forever VERIFY_REQUIRED
    @Test void existingMismatchedSidecarIsAChecksumConflictNotAnUncertainResult() throws Exception {
        var first = h.approved("complete", h.operator(10), h.approver(20));
        h.executor.executeApproved(first.batchId());
        h.nexus.assets.put(LIB_A_JAR + ".sha1", "0".repeat(40).getBytes());
        var second = h.approved("complete", h.operator(10), h.approver(20));
        h.executor.executeApproved(second.batchId());
        assertThat(h.db.itemStatus(second.batchId(), LIB_A_JAR)).isEqualTo("CONFLICT");
        assertThat(h.db.jdbc.queryForObject("SELECT message FROM nexus_dependency_import_item WHERE batch_id=? AND target_path=?",
            String.class, second.batchId(), LIB_A_JAR)).contains("CHECKSUM_CONFLICT");
        assertThat(h.db.batchStatus(second.batchId())).isIn("PARTIAL", "FAILED").isNotEqualTo("VERIFY_REQUIRED");
        // the same classification in reconcile
        h.db.jdbc.update("UPDATE nexus_dependency_import_batch SET status='VERIFY_REQUIRED' WHERE id=?", second.batchId());
        h.db.jdbc.update("UPDATE nexus_dependency_import_item SET status='VERIFY_REQUIRED' WHERE batch_id=? AND target_path=?", second.batchId(), LIB_A_JAR);
        h.reconciler.reconcile(second.batchId());
        assertThat(h.db.itemStatus(second.batchId(), LIB_A_JAR)).isEqualTo("CONFLICT");
        assertThat(h.db.batchStatus(second.batchId())).isNotEqualTo("VERIFY_REQUIRED");
    }

    // #2 permanent 403 stays unresolved; audited SUPER_ADMIN exit unblocks maintenance and deletes payload files
    @Test void permanentlyUnreadableResultCanOnlyBeClosedBySuperAdminWithReason() throws Exception {
        h.nexus.putFault = path -> path.equals(LIB_A_JAR) ? PutFault.LOSE_RESPONSE_AFTER_STORE : PutFault.NONE;
        var view = h.approved("complete", h.operator(10), h.approver(20));
        h.executor.executeApproved(view.batchId());
        h.nexus.getFault = path -> path.startsWith(LIB_A_JAR) ? 403 : null;
        h.reconciler.reconcile(view.batchId());
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("VERIFY_REQUIRED");
        h.db.transaction.executeWithoutResult(tx -> assertThat(h.db.guard.reserveNexusMaintenance(7L)).isZero());
        assertThat(status(catchThrowable(() -> h.service.closeUnresolved(PROJECT, view.batchId(), "관리자 확인", h.operator(10))))).isEqualTo(403);
        assertThat(status(catchThrowable(() -> h.service.closeUnresolved(PROJECT, view.batchId(), " ", user(1, UserRole.SUPER_ADMIN))))).isEqualTo(400);
        Path payload = h.uploads.payload(h.db.uploads.find(h.db.imports.items(view.batchId()).getLast().getUploadId()));
        assertThat(payload).exists();
        var closed = h.service.closeUnresolved(PROJECT, view.batchId(), "Nexus 콘솔에서 직접 확인", user(1, UserRole.SUPER_ADMIN));
        assertThat(closed.status()).isEqualTo("CLOSED_UNRESOLVED");
        assertThat(h.db.itemStatus(view.batchId(), LIB_A_JAR)).isEqualTo("UNRESOLVED");
        assertThat(payload).doesNotExist();
        verify(h.audit).recordCurrentRequired(eq("의존성 반입 미해결 종료"), anyString(), eq(view.batchId()), contains("reason=Nexus 콘솔에서 직접 확인"), any());
        h.db.transaction.executeWithoutResult(tx -> { assertThat(h.db.guard.reserveNexusMaintenance(7L)).isEqualTo(1); tx.setRollbackOnly(); });
        assertThat(h.nexus.assets).containsKey(LIB_A_JAR);   // remote files are never deleted by closing
    }

    // #3 lease lost during a PUT: no further PUTs, no overwrite of the expired state
    @Test void lostLeaseStopsTheExecutorAndNeverOverwritesTheExpiredState() throws Exception {
        var view = h.approved("complete", h.operator(10), h.approver(20));
        h.nexus.putFault = path -> { if (path.equals(LIB_A_JAR)) expire(view.batchId()); return PutFault.NONE; };
        h.executor.executeApproved(view.batchId());
        assertThat(h.nexus.bodyPuts()).isEqualTo(2);   // sources.jar, then the jar during which the lease expired
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("VERIFY_REQUIRED");
        assertThat(h.db.itemStatus(view.batchId(), LIB_A_JAR)).isEqualTo("VERIFY_REQUIRED");
        assertThat(h.db.jdbc.queryForObject("SELECT COUNT(*) FROM nexus_dependency_import_item WHERE batch_id=? AND status='QUEUED'",
            Long.class, view.batchId())).isEqualTo(6);
        // other writers stay blocked while the result is unconfirmed
        assertThat(h.db.guard.dependencyWritesInProgress()).isPositive();
    }

    // #3 lease lost in the pre-write SAME_CONTENT phase: the CAS write fails and nothing is written
    @Test void lostLeaseDuringPreWriteCheckWritesNothing() throws Exception {
        h.approved("complete", h.operator(10), h.approver(20));
        h.executor.executeApproved(h.db.imports.recentBatches(PROJECT).getFirst().getId());
        int puts = h.nexus.totalPuts();
        var second = h.approved("complete", h.operator(10), h.approver(20));
        h.nexus.onGet = path -> { if (path.equals(UTIL_POM)) expire(second.batchId()); };
        h.executor.executeApproved(second.batchId());
        assertThat(h.nexus.totalPuts()).isEqualTo(puts);
        assertThat(h.db.batchStatus(second.batchId())).isEqualTo("VERIFY_REQUIRED");
    }

    // #4 a transient error before any write keeps the batch re-analysable and re-approvable
    @Test void transientPreWriteFailureLeavesEveryFileReanalysable() throws Exception {
        var requester = h.operator(10);
        var view = h.approved("complete", requester, h.approver(20));
        h.nexus.getFault = path -> path.equals(SOURCES) ? 500 : null;
        assertThatThrownBy(() -> h.executor.executeApproved(view.batchId())).isNotNull();
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("FAILED");
        assertThat(h.db.findBatchRemoteStarted(view.batchId())).isFalse();
        assertThat(h.db.jdbc.queryForObject("SELECT COUNT(*) FROM nexus_dependency_import_item WHERE batch_id=? AND status='RECEIVED'",
            Long.class, view.batchId())).isEqualTo(8);
        h.nexus.getFault = path -> null;
        var report = h.service.finalizeReception(PROJECT, view.batchId(), requester);
        assertThat(report.batch().status()).isEqualTo("READY_FOR_APPROVAL");
        assertThat(report.batch().counts().get("NEW")).isEqualTo(8);
        h.service.requestApproval(PROJECT, view.batchId(), view.manifestHash(), "재승인", requester);
        h.approveWithoutRunning(view.batchId(), h.approver(20));
        h.executor.executeApproved(view.batchId());
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("COMPLETED");
    }

    // markRemoteStarted only right before an actual write
    @Test void failedPrePutReadDoesNotMarkTheBatchAsRemotelyWritten() throws Exception {
        var view = h.approved("complete", h.operator(10), h.approver(20));
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        h.nexus.getFault = path -> path.equals(SOURCES) && reads.incrementAndGet() == 2 ? 500 : null;   // phase 1 ok, pre-PUT read fails
        h.executor.executeApproved(view.batchId());
        assertThat(h.nexus.totalPuts()).isZero();
        assertThat(h.db.findBatchRemoteStarted(view.batchId())).isFalse();
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("FAILED");
    }

    // retry never PUTs a file the approver saw as SAME_CONTENT
    @Test void retryDoesNotWriteAFileApprovedAsSameContentThatLaterDisappeared() throws Exception {
        h.nexus.put(UTIL_POM, bytes(UTIL_POM));
        h.nexus.putFault = path -> path.equals(SOURCES) ? PutFault.FAIL_WITHOUT_STORE : PutFault.NONE;
        var view = h.approved("complete", h.operator(10), h.approver(20));
        h.executor.executeApproved(view.batchId());
        h.nexus.putFault = path -> PutFault.NONE;
        h.reconciler.reconcile(view.batchId());
        h.nexus.assets.remove(UTIL_POM);
        var failed = h.db.imports.items(view.batchId()).stream().filter(i -> "FAILED".equals(i.getStatus())).map(i -> i.getId()).toList();
        h.service.retrySelected(PROJECT, view.batchId(), failed, h.operator(10));
        h.awaitBatch(view.batchId());
        assertThat(h.nexus.puts(UTIL_POM)).isZero();
        assertThat(h.db.itemStatus(view.batchId(), UTIL_POM)).isEqualTo("REAPPROVAL_REQUIRED");
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("PARTIAL");
    }

    // reconcile: 404 is trusted as absence only when the repository is readable
    @Test void absenceIsNotTrustedWhenTheRepositoryCannotBeListed() throws Exception {
        h.nexus.putFault = path -> path.equals(SOURCES) ? PutFault.FAIL_WITHOUT_STORE : PutFault.NONE;
        var view = h.approved("complete", h.operator(10), h.approver(20));
        h.executor.executeApproved(view.batchId());
        h.nexus.listForbidden = true;
        h.reconciler.reconcile(view.batchId());
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("VERIFY_REQUIRED");
        assertThat(h.db.itemStatus(view.batchId(), SOURCES)).isEqualTo("VERIFY_REQUIRED");
        h.nexus.listForbidden = false;
        h.reconciler.reconcile(view.batchId());
        assertThat(h.db.itemStatus(view.batchId(), SOURCES)).isEqualTo("FAILED");
    }

    // reconcile writes and audit are one transaction
    @Test void reconcileAuditFailureLeavesItemsAndBatchUnchanged() throws Exception {
        h.nexus.putFault = path -> path.equals(SOURCES) ? PutFault.FAIL_WITHOUT_STORE : PutFault.NONE;
        var view = h.approved("complete", h.operator(10), h.approver(20));
        h.executor.executeApproved(view.batchId());
        doThrow(new IllegalStateException("FAKE_AUDIT_UNAVAILABLE")).when(h.audit)
            .recordCurrentRequired(eq("의존성 반입 결과 확인"), anyString(), anyString(), anyString(), any());
        assertThatThrownBy(() -> h.reconciler.reconcile(view.batchId())).hasMessageContaining("FAKE_AUDIT");
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("VERIFY_REQUIRED");
        assertThat(h.db.itemStatus(view.batchId(), SOURCES)).isEqualTo("VERIFY_REQUIRED");
    }

    // #6 SUPER_ADMIN role alone does not approve
    @Test void superAdminNeedsAnExplicitImportApprovalGrant() throws Exception {
        var requester = h.operator(10);
        var view = h.service.create(PROJECT, manifest("complete"), requester);
        h.receive(view.batchId(), "complete", requester);
        var report = h.service.finalizeReception(PROJECT, view.batchId(), requester);
        h.service.requestApproval(PROJECT, view.batchId(), view.manifestHash(), "반입", requester);
        var admin = user(1, UserRole.SUPER_ADMIN);
        assertThat(h.service.canApprove(admin, PROJECT)).isFalse();
        assertThat(status(catchThrowable(() -> h.service.approve(PROJECT, view.batchId(), report.batch().preflightHash(), admin)))).isEqualTo(403);
        h.grants.add("1:1:DEPENDENCY_IMPORT_APPROVE");
        assertThat(h.service.canApprove(admin, PROJECT)).isTrue();
    }

    // #8 oversized coordinates are a clean 400, not a database error
    @Test void overlongCoordinatesAreRejectedBeforeInsert() throws Exception {
        String artifact = "a".repeat(256);
        String manifest = manifest("complete").replace("\"lib-a\"", "\"" + artifact + "\"");
        assertThat(new NexusDependencyManifestService.Limits(1, 1, 1)).isNotNull();
        var parsed = catchThrowableOfType(NexusDependencyManifestService.ManifestException.class,
            () -> h.manifests.parse(manifest.replace("lib-a/1.0.0/lib-a-1.0.0", artifact + "/1.0.0/" + artifact + "-1.0.0"),
                NexusDependencyManifestService.Limits.defaults()));
        assertThat(parsed.code()).isEqualTo("COORDINATE_TOO_LONG");
        assertThat(List.of(parsed.code())).doesNotContain("VERIFY_SCHEMA");
    }
}
