package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.DependencyImportHarness.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.portfolio.deployops.domain.UserRole;
import com.portfolio.deployops.service.NexusDependencyCatalogService.CatalogQuery;
import com.portfolio.deployops.service.NexusDependencyDeleteService.DeleteTargetForm;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

/** Task 9: 실제 ID·fingerprint 고정, 다른 승인자, 승인 직전 재조회(STALE/BLOCKED), 원격 부재로만 완료, 응답 유실 재삭제 금지. */
class NexusDependencyDeleteServiceTest {
    static final String POM = "com/ext/lib/1.0/lib-1.0.pom", JAR = "com/ext/lib/1.0/lib-1.0.jar";
    @TempDir Path temp;
    DependencyImportHarness h;
    String componentId;

    @BeforeEach void setup() throws Exception {
        h = new DependencyImportHarness(temp);
        h.nexus.put(POM, "<project/>".getBytes());
        h.nexus.put(JAR, "PK-jar".getBytes());
        h.nexus.put("com/ext/other/1.0/other-1.0.pom", "<project/>".getBytes());
        componentId = h.catalog.list(PROJECT, new CatalogQuery(null, "com.ext:lib", null, 10), h.operator(10)).items().getFirst().componentId();
    }
    @AfterEach void close() { h.close(); }
    static int status(Throwable e) { return ((ResponseStatusException) e).getStatusCode().value(); }

    NexusDependencyDeleteService.DeleteRequestView request() throws Exception {
        return h.deletes.create(PROJECT, new DeleteTargetForm("dep-hosted", componentId, "COMPONENT", null, "보안 취약 버전 제거"), h.operator(10));
    }

    @Test void approvedDeleteCompletesOnlyAfterRemoteAbsenceIsConfirmed() throws Exception {
        var request = request();
        assertThat(request.status()).isEqualTo("PENDING_APPROVAL");
        assertThat((List<?>) request.inventory()).hasSize(2);
        assertThat(((Map<?, ?>) request.policy()).get("usageKnown")).isEqualTo(false);
        var done = h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20));
        assertThat(done.status()).isEqualTo("COMPLETED");
        assertThat(((Map<?, ?>) done.result()).get("remoteAbsent")).isEqualTo(true);
        assertThat(h.nexus.assets).doesNotContainKeys(POM, JAR).containsKey("com/ext/other/1.0/other-1.0.pom");
        assertThat(h.nexus.deletes.get()).isEqualTo(1);
    }

    @Test void selfApprovalMissingPermissionAndUnacknowledgedUsageAreRefused() throws Exception {
        var request = request();
        h.grants.add("10:1:DEPENDENCY_DELETE_APPROVE");
        assertThat(status(catchThrowable(() -> h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, user(10, UserRole.APPROVER))))).isEqualTo(409);
        assertThat(status(catchThrowable(() -> h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, user(21, UserRole.APPROVER))))).isEqualTo(403);
        // import-approve permission alone does not authorise deletes
        h.grants.add("22:1:DEPENDENCY_IMPORT_APPROVE");
        assertThat(status(catchThrowable(() -> h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, user(22, UserRole.APPROVER))))).isEqualTo(403);
        assertThat(status(catchThrowable(() -> h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), false, h.approver(20))))).isEqualTo(400);
        assertThat(status(catchThrowable(() -> h.deletes.approve(PROJECT, request.id(), "f".repeat(64), true, h.approver(20))))).isEqualTo(409);
        assertThat(status(catchThrowable(() -> h.deletes.create(PROJECT, new DeleteTargetForm("dep-hosted", componentId, "COMPONENT", null, "x"),
            user(30, UserRole.DEVELOPER))))).isEqualTo(403);
        assertThat(h.nexus.deletes.get()).isZero();
    }

    @Test void otherProjectAndArbitraryIdsCannotBeReached() throws Exception {
        var request = request();
        h.grants.add("20:2:DEPENDENCY_DELETE_APPROVE");
        assertThat(status(catchThrowable(() -> h.deletes.approve(OTHER_PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20))))).isEqualTo(404);
        assertThat(status(catchThrowable(() -> h.deletes.create(PROJECT, new DeleteTargetForm("dep-hosted", "bm90LWV4aXN0aW5n", "COMPONENT", null, "x"), h.operator(10))))).isEqualTo(404);
        assertThat(status(catchThrowable(() -> h.deletes.create(PROJECT, new DeleteTargetForm("maven-central", componentId, "COMPONENT", null, "x"), h.operator(10))))).isEqualTo(403);
        assertThat(status(catchThrowable(() -> h.deletes.create(PROJECT, new DeleteTargetForm("dep-hosted", "../../x", "COMPONENT", null, "x"), h.operator(10))))).isEqualTo(400);
        // an asset ID must belong to the named component
        String otherAsset = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("com/ext/other/1.0/other-1.0.pom".getBytes());
        assertThat(status(catchThrowable(() -> h.deletes.create(PROJECT, new DeleteTargetForm("dep-hosted", componentId, "ASSET", otherAsset, "x"), h.operator(10))))).isEqualTo(404);
    }

    @Test void contentChangedAfterRequestBecomesStaleWithoutDelete() throws Exception {
        var request = request();
        h.nexus.assets.put(JAR, "PK-replaced".getBytes());
        var view = h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20));
        assertThat(view.status()).isEqualTo("STALE");
        assertThat(h.nexus.deletes.get()).isZero();
        assertThat(h.nexus.assets).containsKey(JAR);
    }

    @Test void protectionPolicyBlocksAtRequestAndAgainAtApproval() throws Exception {
        h.settings.put("nexus.dependency.delete.grace-days", "1");
        h.nexus.lastModified.put(JAR, java.time.OffsetDateTime.now().toString());
        assertThat(catchThrowable(this::request)).hasMessageContaining("유예 기간");
        h.settings.put("nexus.dependency.delete.grace-days", "0");
        var request = request();
        // a pending import batch to the same hosted appears before approval
        var requester = h.operator(11);
        var batch = h.service.create(PROJECT, manifest("complete"), requester);
        h.receive(batch.batchId(), "complete", requester);
        h.service.finalizeReception(PROJECT, batch.batchId(), requester);
        h.service.requestApproval(PROJECT, batch.batchId(), batch.manifestHash(), "반입", requester);
        var view = h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20));
        assertThat(view.status()).isEqualTo("BLOCKED");
        assertThat(h.nexus.deletes.get()).isZero();
    }

    @Test void duplicateOpenRequestForTheSameComponentIsRefused() throws Exception {
        request();
        assertThat(catchThrowable(this::request)).hasMessageContaining("처리 중인 다른 삭제 요청");
    }

    @Test void lostDeleteResponseIsVerifyRequiredAndVerifyOnlyReads() throws Exception {
        var request = request();
        h.nexus.loseDeleteResponse = true;
        // the 502 reply after the server removed it: confirmed by absence, still exactly one DELETE
        var view = h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20));
        assertThat(view.status()).isEqualTo("COMPLETED");
        assertThat(h.nexus.deletes.get()).isEqualTo(1);
    }

    @Test void unconfirmedDeleteIsResolvedByVerifyWithoutAnotherDelete() throws Exception {
        var request = request();
        // Simulate a crash after DELETING became durable and the DELETE reached Nexus.
        h.db.jdbc.update("UPDATE nexus_dependency_delete_request SET status='DELETING',approver_id=20,"
            + "updated_at=TIMESTAMPADD(MINUTE,-11,CURRENT_TIMESTAMP(6)) WHERE id=?", request.id());
        h.nexus.assets.remove(POM); h.nexus.assets.remove(JAR);
        assertThat(status(catchThrowable(() -> h.deletes.verify(PROJECT, request.id(), user(40, UserRole.DEVELOPER))))).isEqualTo(403);
        var view = h.deletes.verify(PROJECT, request.id(), h.operator(10));
        assertThat(view.status()).isEqualTo("COMPLETED");
        assertThat(h.nexus.deletes.get()).isZero();
    }

    @Test void stillPresentAfterUnconfirmedDeleteFailsAndRequiresANewApproval() throws Exception {
        var request = request();
        h.db.jdbc.update("UPDATE nexus_dependency_delete_request SET status='VERIFY_REQUIRED',approver_id=20 WHERE id=?", request.id());
        var view = h.deletes.verify(PROJECT, request.id(), h.operator(10));
        assertThat(view.status()).isEqualTo("FAILED");
        assertThat(view.errorCode()).isEqualTo("NOT_DELETED");
        assertThat(h.nexus.deletes.get()).isZero();
        assertThat(status(catchThrowable(() -> h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20))))).isEqualTo(409);
    }

    @Test void singleAssetDeleteShowsRelationImpactAndRemovesOnlyThatAsset() throws Exception {
        String jarAsset = h.catalog.detail(PROJECT, "dep-hosted", componentId, h.operator(10)).component().assets().stream()
            .filter(a -> a.path().equals(JAR)).findFirst().orElseThrow().assetId();
        var request = h.deletes.create(PROJECT, new DeleteTargetForm("dep-hosted", componentId, "ASSET", jarAsset, "잘못 올린 JAR"), h.operator(10));
        assertThat(((Map<?, ?>) request.policy()).get("impact").toString()).contains("POM·.module·checksum");
        assertThat(h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20)).status()).isEqualTo("COMPLETED");
        assertThat(h.nexus.assets).doesNotContainKey(JAR).containsKey(POM);
    }

    @Test void auditFailureOnApprovalKeepsTheRequestPendingAndDeletesNothing() throws Exception {
        var request = request();
        doThrow(new IllegalStateException("FAKE_AUDIT_UNAVAILABLE")).when(h.audit)
            .recordCurrentRequired(eq("의존성 삭제 승인"), anyString(), anyString(), anyString(), any());
        assertThatThrownBy(() -> h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20)))
            .hasMessageContaining("FAKE_AUDIT");
        assertThat(h.db.jdbc.queryForObject("SELECT status FROM nexus_dependency_delete_request WHERE id=?", String.class, request.id()))
            .isEqualTo("PENDING_APPROVAL");
        assertThat(h.nexus.deletes.get()).isZero();
    }

    @Test void activeImportPublishingOrMaintenanceBlocksTheDelete() throws Exception {
        var request = request();
        h.db.jdbc.update("UPDATE deployment_execution_guard SET nexus_maintenance_request_id=5 WHERE id=1");
        assertThat(status(catchThrowable(() -> h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20))))).isEqualTo(409);
        h.db.jdbc.update("UPDATE deployment_execution_guard SET nexus_maintenance_request_id=NULL WHERE id=1");
        h.db.jdbc.update("INSERT INTO nexus_dependency_import_batch(id,project_id,created_by_id,status,manifest_hash,report_hash,collector_version,"
            + "client_status,server_status,repository_name,repository_format,nexus_base_url,binding_generation,file_count,total_bytes)"
            + " VALUES('b1',2,10,'PUBLISHING',?,?,'1','COMPLETE','COMPLETE','other-hosted','maven2','x',?,1,1)", "a".repeat(64), "a".repeat(64), "a".repeat(64));
        assertThat(status(catchThrowable(() -> h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20))))).isEqualTo(409);
        assertThat(h.db.jdbc.queryForObject("SELECT status FROM nexus_dependency_delete_request WHERE id=?", String.class, request.id()))
            .isEqualTo("PENDING_APPROVAL");
        assertThat(h.nexus.deletes.get()).isZero();
    }

    @Test void sharedCacheReferencesAreCheckedAgainUnderApprovalGuardAndFailuresBlockDeletion() throws Exception {
        var cache=mock(SharedDependencyCacheService.class);
        h.deletes.setSharedDependencyCache(cache);
        var request=request();
        doThrow(new ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,"공유 캐시를 먼저 무효화하세요."))
            .when(cache).assertDeletionAllowed(eq("dep-hosted"),anyList());
        assertThat(h.deletes.approve(PROJECT,request.id(),request.contentsFingerprint(),true,h.approver(20)).status()).isEqualTo("BLOCKED");
        assertThat(h.nexus.deletes).hasValue(0);
        reset(cache);
        doThrow(new IllegalStateException("storage unavailable")).when(cache).assertDeletionAllowed(anyString(),anyList());
        assertThat(catchThrowable(this::request)).hasMessageContaining("공유 캐시 참조를 확인하지 못해");
        assertThat(h.nexus.deletes).hasValue(0);
    }
}
