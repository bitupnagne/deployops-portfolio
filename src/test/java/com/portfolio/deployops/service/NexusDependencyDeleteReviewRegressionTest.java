package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.DependencyImportHarness.*;
import static org.assertj.core.api.Assertions.*;

import com.portfolio.deployops.domain.UserRole;
import com.portfolio.deployops.service.NexusDependencyCatalogService.CatalogQuery;
import com.portfolio.deployops.service.NexusDependencyDeleteService.DeleteTargetForm;
import java.nio.file.Path;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

/** 독립 review(2026-11-21) 회귀 시험(Task 9): 승인 시점 범위·Nexus 주소·namespace, 명시 권한, 404 부재 신뢰 조건. */
class NexusDependencyDeleteReviewRegressionTest {
    static final String POM = "com/ext/lib/1.0/lib-1.0.pom";
    @TempDir Path temp;
    DependencyImportHarness h;
    String componentId;

    @BeforeEach void setup() throws Exception {
        h = new DependencyImportHarness(temp);
        h.nexus.put(POM, "<project/>".getBytes());
        h.nexus.put("org/other/x/1.0/x-1.0.pom", "<project/>".getBytes());
        componentId = h.catalog.list(PROJECT, new CatalogQuery(null, "com.ext:lib", null, 10), h.operator(10)).items().getFirst().componentId();
    }
    @AfterEach void close() { h.close(); }
    static int status(Throwable e) { return ((ResponseStatusException) e).getStatusCode().value(); }

    NexusDependencyDeleteService.DeleteRequestView request() throws Exception {
        return h.deletes.create(PROJECT, new DeleteTargetForm("dep-hosted", componentId, "COMPONENT", null, "제거"), h.operator(10));
    }

    @Test void projectBindingChangedAfterRequestMakesApprovalStaleWithoutDelete() throws Exception {
        var request = request();
        h.settings.put("nexus.dependency.1.repository", "other-hosted");
        var view = h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20));
        assertThat(view.status()).isEqualTo("STALE");
        assertThat(view.errorCode()).isEqualTo("SCOPE_CHANGED");
        assertThat(h.nexus.deletes.get()).isZero();
    }

    @Test void nexusBaseUrlChangedAfterRequestMakesApprovalStale() throws Exception {
        var request = request();
        h.db.jdbc.update("UPDATE nexus_dependency_delete_request SET nexus_base_url='http://old-nexus:8081' WHERE id=?", request.id());
        var view = h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20));
        assertThat(view.status()).isEqualTo("STALE");
        assertThat(h.nexus.deletes.get()).isZero();
    }

    @Test void sharedHostedIsLimitedToTheProjectNamespaceForBrowsingAndDelete() throws Exception {
        h.settings.put("nexus.dependency.1.namespace", "com/ext");
        var viewer = h.operator(10);
        assertThat(h.catalog.list(PROJECT, new CatalogQuery(null, null, null, 100), viewer).items())
            .extracting(NexusDependencyCatalogService.ComponentView::groupId).containsOnly("com.ext");
        String outside = h.catalog.current("dep-hosted", FakeNexus.id("dep-hosted:org/other/x/1.0")).componentId();
        assertThat(status(catchThrowable(() -> h.catalog.detail(PROJECT, "dep-hosted", outside, viewer)))).isEqualTo(404);
        assertThat(status(catchThrowable(() -> h.deletes.create(PROJECT, new DeleteTargetForm("dep-hosted", outside, "COMPONENT", null, "x"), viewer)))).isEqualTo(404);
        // namespace narrowed after the request: approval no longer in scope
        h.settings.put("nexus.dependency.1.namespace", "");
        var request = request();
        h.settings.put("nexus.dependency.1.namespace", "org/other");
        assertThat(h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20)).status()).isEqualTo("STALE");
        assertThat(h.nexus.deletes.get()).isZero();
    }

    @Test void superAdminRoleAloneCannotApproveADelete() throws Exception {
        var request = request();
        var admin = user(1, UserRole.SUPER_ADMIN);
        assertThat(status(catchThrowable(() -> h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, admin)))).isEqualTo(403);
        h.grants.add("1:1:DEPENDENCY_DELETE_APPROVE");
        assertThat(h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, admin).status()).isEqualTo("COMPLETED");
    }

    @Test void notFoundIsTrustedAsAbsenceOnlyWhenTheRepositoryIsReadable() throws Exception {
        var request = request();
        h.nexus.loseDeleteResponse = true;
        h.nexus.listForbidden = true;   // after DELETE the reader cannot list the repository: a 404 proves nothing
        h.nexus.putFault = p -> FakeNexus.PutFault.NONE;
        var view = h.deletes.approve(PROJECT, request.id(), request.contentsFingerprint(), true, h.approver(20));
        assertThat(view.status()).isEqualTo("VERIFY_REQUIRED");
        assertThat(view.errorCode()).isEqualTo("REPOSITORY_UNREADABLE");
        h.nexus.listForbidden = false;
        assertThat(h.deletes.verify(PROJECT, request.id(), h.operator(10)).status()).isEqualTo("COMPLETED");
        assertThat(h.nexus.deletes.get()).isEqualTo(1);
    }
}
