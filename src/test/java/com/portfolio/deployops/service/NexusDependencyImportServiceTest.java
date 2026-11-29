package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.DependencyImportHarness.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.portfolio.deployops.domain.UserRole;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

/** Task 2: 수신·분석·승인 batch, 역할 분리, CAS, 감사 실패 롤백, 유지보수 guard. */
class NexusDependencyImportServiceTest {
    @TempDir Path temp;
    DependencyImportHarness h;

    @BeforeEach void setup() throws Exception { h = new DependencyImportHarness(temp); }
    @AfterEach void close() { h.close(); }

    static int status(Throwable error) { return ((ResponseStatusException) error).getStatusCode().value(); }

    @Test void requesterCannotApproveAndDistinctApproverPublishesTheApprovedBatch() throws Exception {
        var requester = h.operator(10);
        var view = h.service.create(PROJECT, manifest("complete"), requester);
        h.receive(view.batchId(), "complete", requester);
        var report = h.service.finalizeReception(PROJECT, view.batchId(), requester);
        assertThat(report.batch().status()).isEqualTo("READY_FOR_APPROVAL");
        assertThat(report.batch().counts().get("NEW")).isEqualTo(8);
        h.service.requestApproval(PROJECT, view.batchId(), view.manifestHash(), "외부 라이브러리 반입", requester);
        // The requester holding approve permission and a SUPER_ADMIN acting as the requester are both refused.
        h.grants.add("10:1:DEPENDENCY_IMPORT_APPROVE");
        var selfAsApprover = user(10, UserRole.APPROVER);
        assertThat(status(catchThrowable(() -> h.service.approve(PROJECT, view.batchId(), report.batch().preflightHash(), selfAsApprover))))
            .isEqualTo(409);
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("PENDING_APPROVAL");
        var approver = h.approver(20);
        h.approveWithoutRunning(view.batchId(), approver);
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("APPROVED");
        h.executor.executeApproved(view.batchId());
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("COMPLETED");
        assertThat(h.nexus.bodyPuts()).isEqualTo(8);
        verify(h.audit).recordCurrentRequired(eq("의존성 반입 승인"), anyString(), eq(view.batchId()), anyString(), any());
    }

    @Test void rolesAndProjectScopeAreEnforced() throws Exception {
        var requester = h.operator(10);
        var view = h.service.create(PROJECT, manifest("complete"), requester);
        // operator without CI management, developer, approver without explicit permission
        assertThat(status(catchThrowable(() -> h.service.create(PROJECT, manifest("complete"), user(11, UserRole.OPERATOR))))).isEqualTo(403);
        h.grants.add("12:1:CI_VARIABLE_MANAGE");
        assertThat(status(catchThrowable(() -> h.service.create(PROJECT, manifest("complete"), user(12, UserRole.DEVELOPER))))).isEqualTo(403);
        assertThat(status(catchThrowable(() -> h.service.approve(PROJECT, view.batchId(), "a".repeat(64), user(21, UserRole.APPROVER))))).isEqualTo(403);
        // another project's path cannot reach the batch (IDOR) even for a SUPER_ADMIN
        assertThat(status(catchThrowable(() -> h.service.get(OTHER_PROJECT, view.batchId(), user(1, UserRole.SUPER_ADMIN))))).isEqualTo(404);
        var items = h.db.imports.items(view.batchId());
        h.grants.add("10:2:CI_VARIABLE_MANAGE");
        assertThat(status(catchThrowable(() -> h.service.itemUpload(OTHER_PROJECT, view.batchId(), items.getFirst().getId(), requester)))).isEqualTo(404);
        // only the creator streams bytes into the batch
        var otherOperator = h.operator(13);
        assertThat(status(catchThrowable(() -> h.service.itemUpload(PROJECT, view.batchId(), items.getFirst().getId(), otherOperator)))).isEqualTo(403);
    }

    @Test void sameManifestResumesTheOpenBatchInsteadOfCreatingAnother() throws Exception {
        var requester = h.operator(10);
        var first = h.service.create(PROJECT, manifest("complete"), requester);
        var again = h.service.create(PROJECT, manifest("complete"), requester);
        assertThat(again.batchId()).isEqualTo(first.batchId());
        var item = h.db.imports.items(first.batchId()).getFirst();
        var session = h.service.itemUpload(PROJECT, first.batchId(), item.getId(), requester);
        assertThat(h.service.itemUpload(PROJECT, first.batchId(), item.getId(), requester).getId()).isEqualTo(session.getId());
    }

    @Test void unreceivedFilesAndChangedBytesNeverReachApproval() throws Exception {
        var requester = h.operator(10);
        var view = h.service.create(PROJECT, manifest("complete"), requester);
        assertThat(status(catchThrowable(() -> h.service.finalizeReception(PROJECT, view.batchId(), requester)))).isEqualTo(409);
        h.receive(view.batchId(), "complete", requester);
        // bytes on the server differ from the manifest (same size, different content)
        var item = h.db.imports.items(view.batchId()).getFirst();
        Path part = h.uploads.payload(h.db.uploads.find(item.getUploadId()));
        byte[] bytes = Files.readAllBytes(part); bytes[bytes.length - 1] ^= 1; Files.write(part, bytes);
        var report = h.service.finalizeReception(PROJECT, view.batchId(), requester);
        assertThat(report.batch().status()).isEqualTo("RECEIVING");
        assertThat(report.batch().errorCode()).isEqualTo("HASH_MISMATCH");
        assertThat(h.db.itemStatus(view.batchId(), item.getTargetPath())).isEqualTo("PENDING");
        assertThat(h.nexus.totalPuts()).isZero();
    }

    @Test void incompletePackageIsBlockedAndCannotRequestApproval() throws Exception {
        var requester = h.operator(10);
        var view = h.service.create(PROJECT, manifest("incomplete"), requester);
        assertThat(view.serverStatus()).isEqualTo("INCOMPLETE");
        h.receive(view.batchId(), "incomplete", requester);
        var report = h.service.finalizeReception(PROJECT, view.batchId(), requester);
        assertThat(report.batch().status()).isEqualTo("BLOCKED");
        assertThat(report.batch().errorCode()).isEqualTo("MISSING_METADATA");
        assertThat(report.analysis().get("missingMetadataTotal")).isEqualTo(1);
        assertThat(status(catchThrowable(() -> h.service.requestApproval(PROJECT, view.batchId(), view.manifestHash(), "x", requester)))).isEqualTo(409);
    }

    @Test void approvalIsBoundToManifestPreflightAndBindingGeneration() throws Exception {
        var requester = h.operator(10);
        var approver = h.approver(20);
        var view = h.service.create(PROJECT, manifest("complete"), requester);
        h.receive(view.batchId(), "complete", requester);
        var report = h.service.finalizeReception(PROJECT, view.batchId(), requester);
        assertThat(status(catchThrowable(() -> h.service.requestApproval(PROJECT, view.batchId(), "b".repeat(64), "x", requester)))).isEqualTo(409);
        h.service.requestApproval(PROJECT, view.batchId(), view.manifestHash(), "반입", requester);
        assertThat(status(catchThrowable(() -> h.service.approve(PROJECT, view.batchId(), "c".repeat(64), approver)))).isEqualTo(409);
        // Destination binding changes after the request: the approval is refused.
        h.settings.put("nexus.dependency.1.namespace", "com");
        assertThat(status(catchThrowable(() -> h.service.approve(PROJECT, view.batchId(), report.batch().preflightHash(), approver)))).isEqualTo(409);
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("PENDING_APPROVAL");
        h.settings.put("nexus.dependency.1.namespace", "");
        // A remote change after analysis makes re-analysis produce a different preflight hash.
        h.nexus.put("org/example/util/2.1/util-2.1.pom", Files.readAllBytes(PACKAGES.resolve("complete/repository/org/example/util/2.1/util-2.1.pom")));
        var reanalysed = h.service.finalizeReception(PROJECT, view.batchId(), requester);
        assertThat(reanalysed.batch().preflightHash()).isNotEqualTo(report.batch().preflightHash());
        assertThat(reanalysed.batch().counts().get("SAME_CONTENT")).isEqualTo(1);
        assertThat(status(catchThrowable(() -> h.service.approve(PROJECT, view.batchId(), reanalysed.batch().preflightHash(), approver)))).isEqualTo(409);
    }

    @Test void auditFailureRollsBackTheApprovalCasInTheSameTransaction() throws Exception {
        var requester = h.operator(10);
        var view = h.service.create(PROJECT, manifest("complete"), requester);
        h.receive(view.batchId(), "complete", requester);
        var report = h.service.finalizeReception(PROJECT, view.batchId(), requester);
        h.service.requestApproval(PROJECT, view.batchId(), view.manifestHash(), "반입", requester);
        doThrow(new IllegalStateException("FAKE_AUDIT_UNAVAILABLE")).when(h.audit)
            .recordCurrentRequired(eq("의존성 반입 승인"), anyString(), anyString(), anyString(), any());
        assertThatThrownBy(() -> h.service.approve(PROJECT, view.batchId(), report.batch().preflightHash(), h.approver(20)))
            .hasMessageContaining("FAKE_AUDIT_UNAVAILABLE");
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("PENDING_APPROVAL");
        assertThat(h.db.jdbc.queryForObject("SELECT COUNT(*) FROM nexus_dependency_import_item WHERE status='QUEUED'", Long.class)).isZero();
        assertThat(h.nexus.totalPuts()).isZero();
        // audit failure on create leaves no batch
        doThrow(new IllegalStateException("FAKE_AUDIT_UNAVAILABLE")).when(h.audit)
            .recordCurrentRequired(eq("의존성 패키지 반입 batch 생성"), anyString(), anyString(), anyString(), any());
        assertThatThrownBy(() -> h.service.create(PROJECT, manifest("conflict"), requester)).hasMessageContaining("FAKE_AUDIT");
        assertThat(h.db.jdbc.queryForObject("SELECT COUNT(*) FROM nexus_dependency_import_batch", Long.class)).isEqualTo(1);
    }

    @Test void serverLimitsAndNamespaceAreEnforcedBeforeAnyBatchExists() throws Exception {
        var requester = h.operator(10);
        h.settings.put("nexus.dependency.import.max-files", "7");
        assertThat(catchThrowable(() -> h.service.create(PROJECT, manifest("complete"), requester))).hasMessageContaining("LIMIT_FILES");
        h.settings.put("nexus.dependency.import.max-files", "8");
        h.settings.put("nexus.dependency.1.namespace", "com/acme");
        assertThat(catchThrowable(() -> h.service.create(PROJECT, manifest("complete"), requester))).hasMessageContaining("NAMESPACE_MISMATCH");
        h.settings.put("nexus.dependency.1.format", "raw");
        assertThat(status(catchThrowable(() -> h.service.create(PROJECT, manifest("complete"), requester)))).isEqualTo(409);
        assertThat(h.db.jdbc.queryForObject("SELECT COUNT(*) FROM nexus_dependency_import_batch", Long.class)).isZero();
    }

    @Test void unfinishedBatchesBlockNexusMaintenanceReservations() throws Exception {
        var view = h.approved("complete", h.operator(10), h.approver(20));
        assertThat(view.status()).isEqualTo("APPROVED");
        h.db.transaction.executeWithoutResult(tx -> {
            h.db.guard.lockSingleton();
            assertThat(h.db.guard.reserveNexusMaintenance(7L)).isZero();
            assertThat(h.db.guard.reserveNexusRestore(8L)).isZero();
            assertThat(h.db.guard.reserveNexusPromotion(9L)).isZero();
        });
        h.db.jdbc.update("UPDATE nexus_dependency_import_batch SET status='VERIFY_REQUIRED'");
        h.db.transaction.executeWithoutResult(tx -> assertThat(h.db.guard.reserveNexusMaintenance(7L)).isZero());
        h.db.jdbc.update("UPDATE nexus_dependency_import_batch SET status='PARTIAL'");
        h.db.jdbc.update("UPDATE nexus_dependency_import_item SET status='VERIFY_REQUIRED' WHERE target_path LIKE '%.pom'");
        h.db.transaction.executeWithoutResult(tx -> assertThat(h.db.guard.reserveNexusMaintenance(7L)).isZero());
        h.db.jdbc.update("UPDATE nexus_dependency_import_item SET status='FAILED'");
        h.db.transaction.executeWithoutResult(tx -> {
            assertThat(h.db.guard.reserveNexusMaintenance(7L)).isEqualTo(1);
            tx.setRollbackOnly();
        });
    }

    @Test void maintenanceInProgressBlocksApproval() throws Exception {
        var requester = h.operator(10);
        var view = h.service.create(PROJECT, manifest("complete"), requester);
        h.receive(view.batchId(), "complete", requester);
        var report = h.service.finalizeReception(PROJECT, view.batchId(), requester);
        h.service.requestApproval(PROJECT, view.batchId(), view.manifestHash(), "반입", requester);
        h.db.jdbc.update("UPDATE deployment_execution_guard SET nexus_maintenance_request_id=5 WHERE id=1");
        assertThat(status(catchThrowable(() -> h.service.approve(PROJECT, view.batchId(), report.batch().preflightHash(), h.approver(20))))).isEqualTo(409);
        assertThat(h.db.batchStatus(view.batchId())).isEqualTo("PENDING_APPROVAL");
    }
}
