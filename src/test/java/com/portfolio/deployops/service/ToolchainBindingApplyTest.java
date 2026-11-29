package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/**
 * Task 6: Runner 준비 결과와 프로젝트 binding 적용(generation CAS) 사이의 규칙.
 * 실제 V60 + MyBatis + 트랜잭션(ToolchainHarness) 위에서 Runner 확인 결과만 바꿔 가며 확인한다.
 */
class ToolchainBindingApplyTest {

    /** 프로젝트별로 Runner 준비 여부를 바꾸는 Runner 연결점. prepare·verifyReady 를 따로 지정할 수 있다. */
    static final class PerProjectRunners implements RunnerToolchainPreparation {
        final Set<Long> prepared = ConcurrentHashMap.newKeySet();
        final Set<Long> usable = ConcurrentHashMap.newKeySet();
        @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image) {
            return new Result(Status.PENDING, "프로젝트 범위 필요");
        }
        @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image, Long projectId) {
            return prepared.contains(projectId) ? new Result(Status.PREPARED, "prepared")
                : new Result(Status.PENDING, "Runner #8 digest 미준비");
        }
        @Override public Result verifyReady(ToolchainVerificationService.VerifiedToolchain image, Long projectId) {
            return usable.contains(projectId) ? new Result(Status.PREPARED, "usable")
                : new Result(Status.PENDING, "cache 없음");
        }
        void ready(long projectId) { prepared.add(projectId); usable.add(projectId); }
    }

    private static long bindingCount(ToolchainHarness h, long project) {
        return h.jdbc.queryForObject("SELECT COUNT(*) FROM project_toolchain_binding WHERE project_id=?", Long.class, project);
    }

    @Test
    void projectWhoseRunnersAreProvenIsAppliedWhileAnotherProjectSharingTheAttemptKeepsWaiting() throws Exception {
        var h = new ToolchainHarness();
        var runners = new PerProjectRunners();
        h.runners = runners;
        var actor = h.operator(10, ToolchainHarness.PROJECT, ToolchainHarness.OTHER_PROJECT);
        var selection = h.selection("GRADLE", h.gradleMaterials("1.8.0_472"));
        var first = h.request(ToolchainHarness.PROJECT, selection, "shared-proj-1", actor);
        var second = h.request(ToolchainHarness.OTHER_PROJECT, selection, "shared-proj-2", actor);
        assertThat(second.attemptId()).isEqualTo(first.attemptId());

        runners.ready(ToolchainHarness.PROJECT);
        h.provisioning.advance(first.attemptId());

        assertThat(h.provisioning.get(first.requestId(), actor).status()).isEqualTo("READY");
        assertThat(h.provisioning.get(second.requestId(), actor).status()).isEqualTo("WAITING");
        assertThat(bindingCount(h, ToolchainHarness.PROJECT)).isEqualTo(1);
        assertThat(bindingCount(h, ToolchainHarness.OTHER_PROJECT)).isZero();
        assertThat(h.catalogRepository.attempt(first.attemptId()).getStatus())
            .as("다른 프로젝트 Runner 가 미준비면 시도는 끝나지 않는다").isEqualTo("PREPARING_RUNNERS");

        runners.ready(ToolchainHarness.OTHER_PROJECT);
        h.provisioning.advance(first.attemptId());
        assertThat(h.provisioning.get(second.requestId(), actor).status()).isEqualTo("READY");
        assertThat(h.catalogRepository.attempt(first.attemptId()).getStatus()).isEqualTo("READY");
        assertThat(h.factory.triggers).hasValue(1);
    }

    @Test
    void cacheRemovedBetweenPreparationAndApplyNeverBinds() throws Exception {
        var h = new ToolchainHarness();
        var runners = new PerProjectRunners();
        h.runners = runners;
        runners.prepared.add(ToolchainHarness.PROJECT);   // pull 단계는 통과, 적용 직전 재확인(verifyReady)은 실패
        var actor = h.operator(10);
        var request = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", h.gradleMaterials("1.8.0_472")), "cache-gone-1", actor);
        h.provisioning.advance(request.attemptId());

        assertThat(h.provisioning.get(request.requestId(), actor).status()).isEqualTo("WAITING");
        assertThat(bindingCount(h, ToolchainHarness.PROJECT)).isZero();
        assertThat(h.catalogRepository.attempt(request.attemptId()).getStatus()).isEqualTo("PREPARING_RUNNERS");
    }

    @Test
    void olderSelectionFinishingLateIsIgnoredAndStaleGenerationIsRejected() throws Exception {
        var h = new ToolchainHarness();
        var runners = new PerProjectRunners();
        h.runners = runners;
        var actor = h.operator(10);
        var m = h.gradleMaterials("1.8.0_472");
        long newerJdk = h.approvedRaw("JDK", "temurin", "1.8.0_482", "jdk/jdk-1.8.0_482.tar.gz", "jdk 1.8.0_482".getBytes());
        var older = h.selection("GRADLE", m);
        var newer = h.selection("GRADLE", new ToolchainHarness.Materials(newerJdk, m.tool(), m.base()));
        var stalePlan = h.catalog.preview(ToolchainHarness.PROJECT, older, actor);

        var oldRequest = h.request(ToolchainHarness.PROJECT, older, "older-select", actor);
        h.provisioning.advance(oldRequest.attemptId());           // Runner 미준비 → 대기
        var newRequest = h.request(ToolchainHarness.PROJECT, newer, "newer-select", actor);
        runners.ready(ToolchainHarness.PROJECT);
        h.provisioning.advance(newRequest.attemptId());
        assertThat(h.provisioning.get(newRequest.requestId(), actor).status()).isEqualTo("READY");
        var applied = h.catalogRepository.binding(ToolchainHarness.PROJECT, "*", "BUILD");
        assertThat(applied.getGeneration()).isEqualTo(1);

        // 예전 선택의 준비가 늦게 끝나도 새 선택을 덮지 않는다.
        h.provisioning.advance(oldRequest.attemptId());
        var late = h.provisioning.get(oldRequest.requestId(), actor);
        assertThat(late.status()).isEqualTo("STALE");
        assertThat(late.errorCode()).isEqualTo("SELECTION_CHANGED");
        var after = h.catalogRepository.binding(ToolchainHarness.PROJECT, "*", "BUILD");
        assertThat(after.getGeneration()).isEqualTo(1);
        assertThat(after.getSpecHash()).isEqualTo(applied.getSpecHash());

        // 이전 generation 으로 만든 미리보기로는 새 요청을 만들 수 없다.
        assertThatThrownBy(() -> h.provisioning.request(ToolchainHarness.PROJECT, new ToolchainProvisioningService.RequestForm(
            older, stalePlan.planHash(), stalePlan.generation(), "stale-gen-01", "사유"), actor))
            .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void attemptDoesNotProgressWhileNexusMaintenanceHoldsTheGuard() throws Exception {
        var h = new ToolchainHarness();
        var guard = org.mockito.Mockito.mock(com.portfolio.deployops.repository.ExecutionGuardRepository.class);
        // Mockito 는 Long 반환에 0L 을 주므로 소유자 없음(null)을 명시한다.
        org.mockito.Mockito.when(guard.nexusMaintenanceOwner()).thenReturn(null);
        org.mockito.Mockito.when(guard.nexusPromotionOwner()).thenReturn(null);
        org.mockito.Mockito.when(guard.nexusRestoreOwner()).thenReturn(5L);
        h.provisioning.setExecutionGuard(guard);
        var actor = h.operator(10);
        var request = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", h.gradleMaterials("1.8.0_472")), "maint-hold-1", actor);
        h.provisioning.advance(request.attemptId());
        var attempt = h.catalogRepository.attempt(request.attemptId());
        assertThat(attempt.getStatus()).isEqualTo("QUEUED");
        assertThat(attempt.getLeaseOwner()).as("다음 주기에 다시 시도할 수 있게 lease 를 놓는다").isNull();
        assertThat(h.factory.triggers).hasValue(0);

        org.mockito.Mockito.when(guard.nexusRestoreOwner()).thenReturn(null);
        h.provisioning.advance(request.attemptId());
        assertThat(h.provisioning.get(request.requestId(), actor).status())
            .as(() -> String.valueOf(h.provisioning.get(request.requestId(), actor))).isEqualTo("READY");
    }

    @Test
    void readOnlyViewerCannotRequestAndBindingViewExposesOnlyDigestDetails() throws Exception {
        var h = new ToolchainHarness();
        var runners = new PerProjectRunners();
        runners.ready(ToolchainHarness.PROJECT);
        h.runners = runners;
        var actor = h.operator(10);
        var selection = h.selection("GRADLE", h.gradleMaterials("1.8.0_472"));
        var request = h.request(ToolchainHarness.PROJECT, selection, "viewer-check", actor);
        h.provisioning.advance(request.attemptId());

        var viewer = ToolchainHarness.user(60, com.portfolio.deployops.domain.UserRole.DEVELOPER);
        h.grants.add("60:" + ToolchainHarness.PROJECT + ":PROJECT_VIEW");
        assertThatThrownBy(() -> h.request(ToolchainHarness.PROJECT, selection, "viewer-req-1", viewer))
            .isInstanceOf(ResponseStatusException.class);
        var rows = h.provisioning.bindings(ToolchainHarness.PROJECT, viewer);
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(String.valueOf(row.get("reference"))).matches(".+@sha256:[0-9a-f]{64}");
            assertThat(row.get("runnerReadiness")).isEqualTo("REQUIRES_RECHECK");
            assertThat(row.toString()).doesNotContainIgnoringCase("password").doesNotContainIgnoringCase("token");
        });
    }
}
