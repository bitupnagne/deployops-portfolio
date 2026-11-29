package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.deployops.domain.UserRole;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 독립 review 반영(ToolchainProvisioningService): 설정값 해석, 상태별 마감, APPLYING 요청자 재확인, 관리자 취소,
 * 응답 유실 재조정의 paging 경로, attempt 별 tag·승인 commit trigger 변수.
 */
class ToolchainProvisioningDeadlineTest {
    ToolchainHarness h;
    ToolchainHarness.Materials m;

    @BeforeEach
    void setUp() throws Exception {
        h = new ToolchainHarness();
        m = h.gradleMaterials("1.8.0_402");
    }

    String attemptStatus(String id) {
        return h.jdbc.queryForObject("SELECT status FROM toolchain_build_attempt WHERE id=?", String.class, id);
    }

    @Test
    void minuteSettingsFallBackForBlankOrGarbageAndAreClamped() {
        String key = "toolchain.trigger.unknown-grace-minutes";
        for (var entry : java.util.Map.of("", 30L, "abc", 30L, "45m", 45L, "0", 1L, "99999999999", 30L, "100000", 1440L, " 15 ", 15L).entrySet()) {
            h.settings.put(key, entry.getKey());
            assertThat(h.provisioning.minutes(key, 30, 1, 1440)).as("'" + entry.getKey() + "'").isEqualTo(entry.getValue());
        }
        h.settings.remove(key);
        assertThat(h.provisioning.minutes(key, 30, 1, 1440)).isEqualTo(30);
    }

    @Test
    void blankGraceSettingNoLongerBreaksReconcileAndUsesPagedLookupFromTriggerTime() {
        h.settings.put("toolchain.trigger.unknown-grace-minutes", "");
        h.factory.triggerMode = "LOST_NOT_CREATED";
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-grace-0001", operator);
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("UNKNOWN");
        LocalDateTime triggered = h.catalogRepository.attempt(view.attemptId()).getTriggeredAt();
        assertThat(h.factory.lastSince).isEqualTo(triggered.atZone(ZoneOffset.UTC).toInstant());
        h.clock.advanceMinutes(29);
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("UNKNOWN");
        h.clock.advanceMinutes(2);
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("FAILED");
        assertThat(h.factory.triggers.get()).isEqualTo(1);
    }

    @Test
    void triggerCarriesApprovedCommitAndAnAttemptSpecificTag() {
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-tag-00001", h.operator(30));
        h.provisioning.advance(view.attemptId());
        var vars = h.factory.variables.values().iterator().next();
        assertThat(vars).containsEntry("TOOLCHAIN_FACTORY_COMMIT", ToolchainHarness.COMMIT);
        String tag = vars.get("TOOLCHAIN_IMAGE_TAG");
        assertThat(tag).isEqualTo("gradle-" + view.specHash() + "-" + view.attemptId().substring(0, 8));
        assertThat(h.catalogRepository.attempt(view.attemptId()).getImageTag()).isEqualTo(tag);
        assertThat(h.catalogRepository.imageBySpec(view.specHash()).getImageTag()).isEqualTo(tag);
    }

    @Test
    void factoryPolicyMustBeKnownAndAllowMaintainersOrOwnersBeforePipelineTrigger() {
        var operator = h.operator(30);
        var selection = h.selection("GRADLE", m);
        int attempts = 0;
        for (String role : java.util.Arrays.asList(null, "unexpected", "developer", "no_one_allowed")) {
            h.factory.minimumRole = role;
            var view = h.request(ToolchainHarness.PROJECT, selection, "req-policy-" + attempts++, operator);
            h.provisioning.advance(view.attemptId());
            var rejected = h.provisioning.get(view.requestId(), operator);
            assertThat(rejected.status()).as("factory policy %s", role).isEqualTo("FAILED");
            assertThat(rejected.errorCode()).isEqualTo("FACTORY_VARIABLES_UNPROTECTED");
            assertThat(rejected.pipelineId()).isNull();
            assertThat(h.factory.triggers.get()).isZero();
        }

        h.factory.minimumRole = "owner";
        var allowed = h.request(ToolchainHarness.PROJECT, selection, "req-policy-owner", operator);
        h.provisioning.advance(allowed.attemptId());
        assertThat(h.provisioning.get(allowed.requestId(), operator).status()).isEqualTo("READY");
        assertThat(h.factory.triggers.get()).isEqualTo(1);
    }

    @Test
    void buildingPastItsDeadlineFailsWithoutRetrigger() {
        h.factory.pipelineStatus = "running";
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-build-001", operator);
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("BUILDING");
        h.clock.advanceMinutes(119);
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("BUILDING");
        h.clock.advanceMinutes(2);
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("FAILED");
        assertThat(h.provisioning.get(view.requestId(), operator).errorCode()).isEqualTo("BUILD_TIMEOUT");
        assertThat(h.factory.triggers.get()).isEqualTo(1);
    }

    @Test
    void oneProjectsUnpreparedRunnerTimesOutAloneWhileTheOtherProjectIsApplied() {
        h.runners = new RunnerToolchainPreparation() {
            @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image) {
                return new Result(Status.PENDING, "unknown project");
            }
            @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image, Long projectId) {
                return projectId == ToolchainHarness.PROJECT ? new Result(Status.PREPARED, "ok") : new Result(Status.PENDING, "runner offline");
            }
        };
        var first = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-run-p1-01", h.operator(30));
        var other = h.operator(31, ToolchainHarness.OTHER_PROJECT);
        var second = h.request(ToolchainHarness.OTHER_PROJECT, h.selection("GRADLE", m), "req-run-p2-01", other);
        assertThat(second.attemptId()).isEqualTo(first.attemptId());
        h.provisioning.advance(first.attemptId());
        assertThat(h.provisioning.get(first.requestId(), h.operator(30)).status()).isEqualTo("READY");
        assertThat(h.provisioning.get(second.requestId(), other).status()).isEqualTo("WAITING");
        assertThat(attemptStatus(first.attemptId())).isEqualTo("PREPARING_RUNNERS");
        h.clock.advanceMinutes(61);
        h.provisioning.advance(first.attemptId());
        var timedOut = h.provisioning.get(second.requestId(), other);
        assertThat(timedOut.status()).isEqualTo("FAILED");
        assertThat(timedOut.errorCode()).isEqualTo("RUNNER_PREPARATION_TIMEOUT");
        assertThat(attemptStatus(first.attemptId())).as("기다리는 요청이 없으면 시도를 끝내 active 슬롯을 비운다").isEqualTo("READY");
        assertThat(h.catalogRepository.binding(ToolchainHarness.OTHER_PROJECT, "*", "BUILD")).isNull();
        assertThat(h.factory.triggers.get()).isEqualTo(1);
    }

    @Test
    void pendingRunnerCheckBacksOffInsteadOfQueueingAgentWorkEveryTick() {
        // r17 D5: 실패한 Runner 준비 확인이 약 18초마다 끝없이 Agent 작업을 쌓았다.
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        h.runners = new RunnerToolchainPreparation() {
            @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image) { return prepare(image, null); }
            @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image, Long projectId) {
                calls.incrementAndGet();
                return new Result(Status.PENDING, "Runner #7 준비 확인 실패(TOOLCHAIN_PROBE_FAILED)", true);
            }
        };
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-backoff-01", h.operator(30));
        h.provisioning.advance(view.attemptId());
        assertThat(calls.get()).isEqualTo(1);
        h.clock.advanceSeconds(18);
        h.provisioning.advance(view.attemptId());
        assertThat(calls.get()).as("최소 30초는 기다린다").isEqualTo(1);
        h.clock.advanceSeconds(20);
        h.provisioning.advance(view.attemptId());
        assertThat(calls.get()).isEqualTo(2);
        assertThat(ToolchainProvisioningService.runnerRetrySeconds(LocalDateTime.of(2026, 1, 1, 0, 0), LocalDateTime.of(2026, 1, 1, 0, 40)))
            .isEqualTo(300);
        assertThat(h.provisioning.get(view.requestId(), h.operator(30)).status()).isEqualTo("WAITING");
    }

    @Test
    void permanentRunnerRefusalFailsTheRequestBeforeTheDeadline() {
        h.runners = new RunnerToolchainPreparation() {
            @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image) { return prepare(image, null); }
            @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image, Long projectId) {
                return new Result(Status.FAILED, "Runner #7 준비 확인 실패(TOOLCHAIN_FAMILY_UNSUPPORTED): 호스트 도우미 갱신 필요");
            }
        };
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-refuse-01", operator);
        h.provisioning.advance(view.attemptId());
        var failed = h.provisioning.get(view.requestId(), operator);
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.errorCode()).isEqualTo("RUNNER_PREPARATION_FAILED");
        assertThat(attemptStatus(view.attemptId())).isEqualTo("READY");
    }

    @Test
    void requesterWhoLostRoleOrCiPermissionBeforeApplyingIsNotApplied() {
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-perm-0001", operator);
        ToolchainHarness.user(30, UserRole.DEVELOPER);   // 역할 강등
        h.provisioning.advance(view.attemptId());
        var done = h.provisioning.get(view.requestId(), h.operator(32));
        assertThat(done.status()).isEqualTo("STALE");
        assertThat(done.errorCode()).isEqualTo("REQUESTER_FORBIDDEN");
        assertThat(h.catalogRepository.binding(ToolchainHarness.PROJECT, "*", "BUILD")).isNull();

        var second = h.operator(33, 1L, ToolchainHarness.OTHER_PROJECT);
        var again = h.request(ToolchainHarness.OTHER_PROJECT, h.selection("GRADLE", m), "req-perm-0002", second);
        h.grants.remove("33:" + ToolchainHarness.OTHER_PROJECT + ":CI_VARIABLE_MANAGE");   // 권한 회수
        h.provisioning.advance(again.attemptId());
        assertThat(h.jdbc.queryForObject("SELECT error_code FROM toolchain_request WHERE id=?", String.class, again.requestId()))
            .isEqualTo("REQUESTER_FORBIDDEN");
    }

    @Test
    void superAdminCanCancelAnUnfinishedAttemptWithAuditedReason() {
        h.factory.pipelineStatus = "running";
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-cancel-01", operator);
        h.provisioning.advance(view.attemptId());
        var admin = ToolchainHarness.user(1, UserRole.SUPER_ADMIN);
        assertThatThrownBy(() -> h.provisioning.cancel(view.attemptId(), "중지", operator)).hasMessageContaining("최고 관리자");
        assertThatThrownBy(() -> h.provisioning.cancel(view.attemptId(), " ", admin)).hasMessageContaining("사유");
        h.jdbc.update("UPDATE toolchain_build_attempt SET lease_owner='other',lease_until=? WHERE id=?",
            LocalDateTime.now(h.clock).plusMinutes(1), view.attemptId());
        assertThatThrownBy(() -> h.provisioning.cancel(view.attemptId(), "중지", admin)).hasMessageContaining("처리 중");
        h.jdbc.update("UPDATE toolchain_build_attempt SET lease_owner=NULL,lease_until=NULL WHERE id=?", view.attemptId());
        var result = h.provisioning.cancel(view.attemptId(), "잘못된 재료로 시작", admin);
        assertThat(result).containsEntry("errorCode", "CANCELLED_BY_ADMIN");
        assertThat(attemptStatus(view.attemptId())).isEqualTo("FAILED");
        assertThat(h.provisioning.get(view.requestId(), operator).errorCode()).isEqualTo("CANCELLED_BY_ADMIN");
        org.mockito.Mockito.verify(h.audit).recordCurrentRequired(org.mockito.ArgumentMatchers.eq("빌드 환경 준비 취소"),
            org.mockito.ArgumentMatchers.eq("ToolchainBuildAttempt"), org.mockito.ArgumentMatchers.eq(view.attemptId()),
            org.mockito.ArgumentMatchers.contains("잘못된 재료로 시작"), org.mockito.ArgumentMatchers.any());
        assertThatThrownBy(() -> h.provisioning.cancel(view.attemptId(), "다시", admin)).hasMessageContaining("이미 끝난");
        // 늦게 끝난 pipeline 은 끝난 시도라 결과를 쓰지 않는다.
        long pipelineId = h.catalogRepository.attempt(view.attemptId()).getPipelineId();
        var p = h.factory.pipelines.get(pipelineId);
        h.factory.pipelines.put(pipelineId, new ToolchainFactoryGateway.Pipeline(p.id(), p.projectId(), "success", p.ref(), p.sha(), p.source(), p.createdAt()));
        h.provisioning.advance(view.attemptId());
        assertThat(h.catalogRepository.imageBySpec(view.specHash())).isNull();
    }
}
