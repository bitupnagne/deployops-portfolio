package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.deployops.domain.UserRole;
import java.time.LocalDateTime;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/**
 * 준비 요청·factory 상태기계(spec 7.2). 실제 V60 + MyBatis + 트랜잭션, factory/registry 는 stub.
 * trigger 횟수(재사용 0, 새 조합 1, 응답 유실 뒤에도 1)와 binding generation CAS 를 고정한다.
 */
class ToolchainProvisioningServiceTest {
    ToolchainHarness h;
    ToolchainHarness.Materials m;

    @BeforeEach
    void setUp() throws Exception {
        h = new ToolchainHarness();
        m = h.gradleMaterials("1.8.0_402");
    }

    String attemptStatus(String attemptId) {
        return h.jdbc.queryForObject("SELECT status FROM toolchain_build_attempt WHERE id=?", String.class, attemptId);
    }

    int count(String sql, Object... args) { return h.jdbc.queryForObject(sql, Integer.class, args); }

    @Test
    void newCombinationTriggersFactoryOnceVerifiesAndAppliesBinding() {
        var operator = h.operator(30);
        var plan = h.catalog.preview(ToolchainHarness.PROJECT, h.selection("GRADLE", m), operator);
        assertThat(plan.reuse()).isEqualTo("BUILD");
        assertThat(plan.materialIssues()).isEmpty();
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-new-0001", operator);
        assertThat(view.status()).isEqualTo("WAITING");
        assertThat(attemptStatus(view.attemptId())).isEqualTo("QUEUED");      // durable attempt 먼저, trigger 는 아직 없음
        assertThat(h.factory.triggers.get()).isZero();

        h.provisioning.advance(view.attemptId());

        assertThat(h.factory.triggers.get()).isEqualTo(1);
        var done = h.provisioning.get(view.requestId(), operator);
        assertThat(done.status()).isEqualTo("READY");
        assertThat(done.attemptStatus()).isEqualTo("READY");
        assertThat(done.verifiedImage()).startsWith(ToolchainHarness.IMAGE_REPOSITORY + "@sha256:");
        assertThat(count("SELECT COUNT(*) FROM toolchain_image WHERE spec_hash=?", plan.specHash())).isEqualTo(1);
        assertThat(count("SELECT generation FROM project_toolchain_binding WHERE project_id=? AND scope_key='*' AND kind='BUILD'",
            ToolchainHarness.PROJECT)).isEqualTo(1);
        // trigger 변수에는 비밀값이 없고 재료 ID·hash·상대위치·버전·specHash 만 있다.
        Map<String, String> vars = h.factory.variables.values().iterator().next();
        assertThat(vars).containsEntry("TOOLCHAIN_SPEC_HASH", plan.specHash()).containsEntry("TOOLCHAIN_ATTEMPT_ID", view.attemptId());
        assertThat(String.join(" ", vars.keySet()) + String.join(" ", vars.values()).toLowerCase())
            .doesNotContain("password", "token", "secret", "user");
    }

    @Test
    void sameSpecOnAnotherProjectReusesWithZeroTriggers() {
        var first = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-first-001", h.operator(30));
        h.provisioning.advance(first.attemptId());
        assertThat(h.factory.triggers.get()).isEqualTo(1);

        var other = h.operator(31, ToolchainHarness.OTHER_PROJECT);
        var plan = h.catalog.preview(ToolchainHarness.OTHER_PROJECT, h.selection("GRADLE", m), other);
        assertThat(plan.reuse()).isEqualTo("REUSE");
        var reuse = h.request(ToolchainHarness.OTHER_PROJECT, h.selection("GRADLE", m), "req-reuse-001", other);
        if (reuse.attemptId() != null) h.provisioning.advance(reuse.attemptId());
        var done = h.provisioning.get(reuse.requestId(), other);
        assertThat(done.status()).isEqualTo("READY");
        assertThat(done.verifiedImage()).isEqualTo(h.provisioning.get(first.requestId(), h.operator(30)).verifiedImage());
        assertThat(h.factory.triggers.get()).as("재사용은 factory 생성 0회").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM toolchain_image")).isEqualTo(1);
    }

    @Test
    void manyProjectsRequestingTheSameSpecShareOneAttemptAndOneTrigger() {
        String attempt = null;
        for (long project = 1; project <= 5; project++) {
            var operator = h.operator(40 + project, project);
            var view = h.request(project, h.selection("GRADLE", m), "req-many-" + project + "00", operator);
            if (attempt == null) attempt = view.attemptId();
            assertThat(view.attemptId()).isEqualTo(attempt);
        }
        h.provisioning.advance(attempt);
        h.provisioning.advance(attempt);
        assertThat(h.factory.triggers.get()).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM toolchain_build_attempt")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM toolchain_request WHERE status='READY'")).isEqualTo(5);
    }

    @Test
    void missingOrUnapprovedMaterialsBlockWithoutTrigger() throws Exception {
        var operator = h.operator(30);
        var blocked = h.catalog.preview(ToolchainHarness.PROJECT,
            new ToolchainCatalogService.Selection("GRADLE", null, m.jdk(), null, m.base()), operator);
        assertThat(blocked.reuse()).isEqualTo("BLOCKED");
        assertThat(blocked.materialIssues()).anyMatch(issue -> issue.contains("도구 배포본"));
        h.remote.raw.put("toolchain-raw/jdk/pending.tar.gz", "pending".getBytes());
        var pending = h.materials.register(new ToolchainMaterialService.MaterialForm("JDK", "temurin", "1.8.0_412", "linux", "amd64",
            "toolchain-raw", "jdk/pending.tar.gz", null, ToolchainHarness.sha256("pending".getBytes()), "등록만"), h.operator(10));
        var unapproved = h.catalog.preview(ToolchainHarness.PROJECT,
            new ToolchainCatalogService.Selection("GRADLE", null, pending.id(), m.tool(), m.base()), operator);
        assertThat(unapproved.reuse()).isEqualTo("BLOCKED");
        assertThat(unapproved.materialIssues()).anyMatch(issue -> issue.contains("승인되지 않았습니다"));
        assertThatThrownBy(() -> h.provisioning.request(ToolchainHarness.PROJECT, new ToolchainProvisioningService.RequestForm(
            unapproved.family() == null ? null : new ToolchainCatalogService.Selection("GRADLE", null, pending.id(), m.tool(), m.base()),
            "x".repeat(64), 0L, "req-blocked-01", "사유"), operator))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("준비할 수 없습니다");
        assertThat(h.factory.triggers.get()).isZero();
        assertThat(count("SELECT COUNT(*) FROM toolchain_build_attempt")).isZero();
    }

    @Test
    void lateCompletionDoesNotOverwriteANewerSelection() {
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-late-0001", operator);
        // 그 사이 다른 경로로 선택이 바뀌었다(generation 0 → 1).
        h.jdbc.update("INSERT INTO project_toolchain_binding (project_id,scope_key,kind,image_id,spec_hash,generation,request_id,"
            + "updated_by_id,updated_at) VALUES (?, '*', 'BUILD', 999, ?, 1, 'other', 1, ?)", ToolchainHarness.PROJECT, "e".repeat(64),
            LocalDateTime.now());
        h.provisioning.advance(view.attemptId());
        var done = h.provisioning.get(view.requestId(), operator);
        assertThat(done.status()).isEqualTo("STALE");
        assertThat(done.errorCode()).isEqualTo("SELECTION_CHANGED");
        assertThat(h.jdbc.queryForObject("SELECT spec_hash FROM project_toolchain_binding WHERE project_id=?", String.class,
            ToolchainHarness.PROJECT)).isEqualTo("e".repeat(64));
        assertThat(count("SELECT COUNT(*) FROM toolchain_image")).as("이미지는 카탈로그에 남아 다음 선택에서 재사용").isEqualTo(1);
    }

    @Test
    void lostTriggerResponseBecomesUnknownAndIsReconciledWithoutRetrigger() {
        h.factory.triggerMode = "LOST_CREATED";
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-lost-0001", operator);
        h.provisioning.advance(view.attemptId());
        assertThat(h.factory.triggers.get()).isEqualTo(1);
        // 같은 advance 안에서 GitLab pipeline 변수(TOOLCHAIN_ATTEMPT_ID)로 찾아 이어서 끝낸다.
        assertThat(h.provisioning.get(view.requestId(), operator).status()).isEqualTo("READY");
        h.provisioning.advance(view.attemptId());
        assertThat(h.factory.triggers.get()).as("응답 유실 뒤 재발행 0회").isEqualTo(1);
    }

    @Test
    void lostTriggerThatNeverCreatedAPipelineFailsAfterGraceWithoutRetrigger() {
        h.factory.triggerMode = "LOST_NOT_CREATED";
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-gone-0001", operator);
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("UNKNOWN");
        h.clock.advanceMinutes(5);
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("UNKNOWN");
        h.clock.advanceMinutes(40);
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("FAILED");
        assertThat(h.provisioning.get(view.requestId(), operator).errorCode()).isEqualTo("TRIGGER_NOT_FOUND");
        assertThat(h.factory.triggers.get()).isEqualTo(1);
        // 끝난 시도는 active 슬롯을 비워 사람이 새로 요청할 수 있다.
        assertThat(count("SELECT COUNT(*) FROM toolchain_build_attempt WHERE active_spec_hash IS NOT NULL")).isZero();
    }

    @Test
    void restartAfterDurableSendingIsTreatedAsUnknownNeverResent() {
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-crash-001", operator);
        // trigger 직전 durable 기록까지 하고 프로세스가 죽은 상태를 만든다.
        h.jdbc.update("UPDATE toolchain_build_attempt SET status='BUILDING',trigger_state='SENDING',factory_project_id=?,"
            + "factory_ref='main',factory_commit=?,recipe_hash=?,image_repository=?,image_tag='t',triggered_at=? WHERE id=?",
            ToolchainHarness.FACTORY_PROJECT, ToolchainHarness.COMMIT, "f".repeat(64), ToolchainHarness.IMAGE_REPOSITORY,
            LocalDateTime.now(h.clock), view.attemptId());
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("UNKNOWN");
        assertThat(h.factory.triggers.get()).isZero();
    }

    @Test
    void leaseHeldByAnotherWorkerPreventsProgressUntilExpiry() {
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-lease-001", h.operator(30));
        h.jdbc.update("UPDATE toolchain_build_attempt SET lease_owner='other-node',lease_until=? WHERE id=?",
            LocalDateTime.now(h.clock).plusMinutes(2), view.attemptId());
        assertThat(h.provisioning.advance(view.attemptId())).isFalse();
        assertThat(h.factory.triggers.get()).isZero();
        h.clock.advanceMinutes(3);
        assertThat(h.provisioning.advance(view.attemptId())).isTrue();
        assertThat(h.factory.triggers.get()).isEqualTo(1);
    }

    @Test
    void rejectedTriggerAndFailedPipelineFailTheWaitingRequests() {
        h.factory.triggerMode = "REJECT";
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-reject-01", operator);
        h.provisioning.advance(view.attemptId());
        assertThat(h.provisioning.get(view.requestId(), operator).status()).isEqualTo("FAILED");
        assertThat(h.provisioning.get(view.requestId(), operator).errorCode()).isEqualTo("TRIGGER_REJECTED");

        h.factory.triggerMode = "OK";
        h.factory.pipelineStatus = "failed";
        var retry = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-reject-02", operator);
        h.provisioning.advance(retry.attemptId());
        assertThat(h.provisioning.get(retry.requestId(), operator).errorCode()).isEqualTo("PIPELINE_FAILED");
        assertThat(count("SELECT COUNT(*) FROM toolchain_image")).isZero();
    }

    @Test
    void runnerPreparationNotConfirmedKeepsTheAttemptOutOfReady() {
        h.runners = new PassThroughRunnerToolchainPreparation();
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-runner-01", operator);
        h.provisioning.advance(view.attemptId());
        assertThat(attemptStatus(view.attemptId())).isEqualTo("PREPARING_RUNNERS");
        assertThat(h.provisioning.get(view.requestId(), operator).status()).isEqualTo("WAITING");
        assertThat(count("SELECT COUNT(*) FROM project_toolchain_binding")).isZero();
    }

    @Test
    void idempotencyPlanBindingAndPermissionsAreEnforced() {
        var operator = h.operator(30);
        var first = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-idem-0001", operator);
        var again = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-idem-0001", operator);
        assertThat(again.requestId()).isEqualTo(first.requestId());
        assertThatThrownBy(() -> h.provisioning.request(ToolchainHarness.PROJECT, new ToolchainProvisioningService.RequestForm(
            h.selection("GRADLE", m), "0".repeat(64), 0L, "req-idem-0001", "사유"), operator)).hasMessageContaining("다른 계획");
        assertThatThrownBy(() -> h.provisioning.request(ToolchainHarness.PROJECT, new ToolchainProvisioningService.RequestForm(
            h.selection("GRADLE", m), "0".repeat(64), 0L, "req-idem-0002", "사유"), operator)).hasMessageContaining("다시 미리보기");
        // 역할·프로젝트 권한
        var developer = ToolchainHarness.user(50, UserRole.DEVELOPER);
        h.grants.add("50:1:CI_VARIABLE_MANAGE"); h.grants.add("50:1:PROJECT_VIEW");
        assertThatThrownBy(() -> h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-dev-00001", developer))
            .hasMessageContaining("운영자 역할");
        var outsider = h.operator(51, ToolchainHarness.OTHER_PROJECT);
        assertThatThrownBy(() -> h.provisioning.get(first.requestId(), outsider)).hasMessageContaining("찾을 수 없습니다");
        assertThatThrownBy(() -> h.catalog.preview(ToolchainHarness.PROJECT, h.selection("GRADLE", m), outsider))
            .hasMessageContaining("조회 권한");
    }

    @Test
    void recipeChangeAfterPlanIsRejected() {
        var operator = h.operator(30);
        var plan = h.catalog.preview(ToolchainHarness.PROJECT, h.selection("GRADLE", m), operator);
        // 최고 관리자가 승인 commit 을 바꾸면 recipe revision 이 달라질 수 있다.
        h.settings.put("toolchain.factory.commit", "1".repeat(40));
        h.factory.files.replaceAll((path, text) -> text);
        assertThatThrownBy(() -> h.provisioning.request(ToolchainHarness.PROJECT, new ToolchainProvisioningService.RequestForm(
            h.selection("GRADLE", m), plan.planHash(), plan.generation(), "req-recipe-01", "사유"), operator))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(h.factory.triggers.get()).isZero();
    }
}
