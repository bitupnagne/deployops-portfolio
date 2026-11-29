package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * factory 결과 위조·불일치 판정(spec 7.2). artifact 자기 신고만으로 READY 가 되지 않고 GitLab API·registry 를 다시 대조한다.
 * 위조는 FAILED(이미지 미등록), 일시 장애는 상태 유지 후 재확인.
 */
class ToolchainVerificationServiceTest {
    ToolchainHarness h;
    ToolchainHarness.Materials m;
    static final java.util.concurrent.atomic.AtomicInteger KEYS = new java.util.concurrent.atomic.AtomicInteger(1000);

    @BeforeEach
    void setUp() throws Exception {
        h = new ToolchainHarness();
        m = h.gradleMaterials("1.8.0_402");
    }

    /** pipeline 을 running 으로 만든 뒤 위조하고 success 로 바꿔 검증 단계를 돌린다. 결과: attempt 상태·오류 코드. */
    String[] run(Consumer<Long> forge) {
        h.factory.pipelineStatus = "running";
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-verify-" + KEYS.incrementAndGet(), h.operator(30));
        h.provisioning.advance(view.attemptId());
        long pipelineId = h.jdbc.queryForObject("SELECT pipeline_id FROM toolchain_build_attempt WHERE id=?", Long.class, view.attemptId());
        var p = h.factory.pipelines.get(pipelineId);
        h.factory.pipelines.put(pipelineId, new ToolchainFactoryGateway.Pipeline(p.id(), p.projectId(), "success", p.ref(), p.sha(), p.source(), p.createdAt()));
        long jobId = h.factory.jobs.get(pipelineId).get(0).id();
        h.factory.jobs.put(pipelineId, List.of(new ToolchainFactoryGateway.Job(jobId, "toolchain-build", "success", ToolchainHarness.COMMIT, false)));
        forge.accept(pipelineId);
        h.provisioning.advance(view.attemptId());
        return new String[]{
            h.jdbc.queryForObject("SELECT status FROM toolchain_build_attempt WHERE id=?", String.class, view.attemptId()),
            h.jdbc.queryForObject("SELECT COALESCE(error_code,'') FROM toolchain_build_attempt WHERE id=?", String.class, view.attemptId())};
    }

    void forgeAttestation(long pipelineId, Consumer<Map<String, Object>> change) {
        long jobId = h.factory.jobs.get(pipelineId).get(0).id();
        var json = new tools.jackson.databind.ObjectMapper();
        @SuppressWarnings("unchecked")
        Map<String, Object> attestation = json.readValue(h.factory.artifacts.get(jobId), Map.class);
        change.accept(attestation);
        h.factory.artifacts.put(jobId, json.writeValueAsString(attestation));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> image(Map<String, Object> attestation) { return (Map<String, Object>) attestation.get("image"); }

    int images() { return h.jdbc.queryForObject("SELECT COUNT(*) FROM toolchain_image", Integer.class); }

    @Test
    void honestFactoryResultIsVerified() {
        assertThat(run(id -> {})).containsExactly("READY", "");
        assertThat(images()).isEqualTo(1);
        String versions = h.jdbc.queryForObject("SELECT attested_versions FROM toolchain_image", String.class);
        assertThat(versions).contains("openjdk version \\\"1.8.0_402\\\"").contains("Gradle 8.5");
    }

    @Test
    void forgedPipelineProjectRefCommitOrJobIsRejected() {
        assertThat(run(id -> { var p = h.factory.pipelines.get(id);
            h.factory.pipelines.put(id, new ToolchainFactoryGateway.Pipeline(p.id(), 999, "success", p.ref(), p.sha(), p.source(), p.createdAt())); }))
            .containsExactly("FAILED", "PROJECT_MISMATCH");
        assertThat(run(id -> { var p = h.factory.pipelines.get(id);
            h.factory.pipelines.put(id, new ToolchainFactoryGateway.Pipeline(p.id(), p.projectId(), "success", "feature", p.sha(), p.source(), p.createdAt())); }))
            .containsExactly("FAILED", "REF_MISMATCH");
        assertThat(run(id -> { var p = h.factory.pipelines.get(id);
            h.factory.pipelines.put(id, new ToolchainFactoryGateway.Pipeline(p.id(), p.projectId(), "success", p.ref(), "9".repeat(40), p.source(), p.createdAt())); }))
            .containsExactly("FAILED", "COMMIT_MISMATCH");
        assertThat(run(id -> { long job = h.factory.jobs.get(id).get(0).id();
            h.factory.jobs.put(id, List.of(new ToolchainFactoryGateway.Job(job, "other-job", "success", ToolchainHarness.COMMIT, false))); }))
            .containsExactly("FAILED", "JOB_MISMATCH");
        assertThat(images()).isZero();
    }

    @Test
    void forgedAttestationFieldsAreRejected() {
        assertThat(run(id -> forgeAttestation(id, a -> a.put("specHash", "0".repeat(64))))).containsExactly("FAILED", "SPEC_MISMATCH");
        assertThat(run(id -> forgeAttestation(id, a -> a.put("recipeHash", "0".repeat(64))))).containsExactly("FAILED", "RECIPE_MISMATCH");
        assertThat(run(id -> forgeAttestation(id, a -> a.put("materialHash", "0".repeat(64))))).containsExactly("FAILED", "MATERIAL_MISMATCH");
        assertThat(run(id -> forgeAttestation(id, a -> a.put("commitSha", "9".repeat(40))))).containsExactly("FAILED", "COMMIT_MISMATCH");
        assertThat(run(id -> forgeAttestation(id, a -> a.put("attemptId", "00000000-0000-0000-0000-000000000000"))))
            .containsExactly("FAILED", "ATTEMPT_MISMATCH");
        assertThat(run(id -> forgeAttestation(id, a -> a.put("tools", Map.of("encoding", "base64",
            "java", ToolchainHarness.b64("openjdk version \"1.8.0_412\""), "tool", ToolchainHarness.b64("Gradle 8.5"))))))
            .containsExactly("FAILED", "VERSION_MISMATCH");
        // 부분 문자열 일치는 받지 않는다(정확한 줄·토큰 비교)
        assertThat(run(id -> forgeAttestation(id, a -> a.put("tools", Map.of("encoding", "base64",
            "java", ToolchainHarness.b64("x openjdk version \"1.8.0_402\""), "tool", ToolchainHarness.b64("Gradle 8.5"))))))
            .containsExactly("FAILED", "VERSION_MISMATCH");
        assertThat(run(id -> forgeAttestation(id, a -> a.put("tools", Map.of("encoding", "base64",
            "java", ToolchainHarness.b64("openjdk version \"1.8.0_402\""), "tool", ToolchainHarness.b64("Welcome to Gradle 8.5!\nGradle 8.50"))))))
            .containsExactly("FAILED", "VERSION_MISMATCH");
        // 이미지가 만든 원문을 그대로 싣거나 encoding 을 빼면 형식 위반
        assertThat(run(id -> forgeAttestation(id, a -> a.put("tools", Map.of("encoding", "base64",
            "java", "openjdk version \"1.8.0_402\"\",\"x\":\"", "tool", ToolchainHarness.b64("Gradle 8.5"))))))
            .containsExactly("FAILED", "ATTESTATION_SCHEMA");
        assertThat(run(id -> forgeAttestation(id, a -> a.put("tools", Map.of(
            "java", ToolchainHarness.b64("openjdk version \"1.8.0_402\""), "tool", ToolchainHarness.b64("Gradle 8.5"))))))
            .containsExactly("FAILED", "ATTESTATION_SCHEMA");
        assertThat(run(id -> forgeAttestation(id, a -> image(a).put("repository", ToolchainHarness.REGISTRY + "/other/repo"))))
            .containsExactly("FAILED", "IMAGE_MISMATCH");
        assertThat(run(id -> h.factory.artifacts.remove(h.factory.jobs.get(id).get(0).id()))).containsExactly("FAILED", "ATTESTATION_MISSING");
        assertThat(images()).isZero();
    }

    @Test
    void registryIsTheAuthorityForDigestConfigPlatformAndLabel() {
        // 같은 immutable tag 가 다른 내용을 가리키면 충돌
        assertThat(run(id -> h.remote.tags.replaceAll((k, v) -> "sha256:" + "1".repeat(64)))).containsExactly("FAILED", "TAG_CONFLICT");
        h.remote.tags.clear(); h.remote.manifests.entrySet().removeIf(e -> e.getKey().contains("deploy-toolchains"));
        assertThat(run(id -> h.remote.manifests.replaceAll((k, v) -> k.contains("deploy-toolchains")
            ? new ToolchainRemoteStore.ManifestInfo(v.manifestDigest(), v.mediaType(), v.configDigest(), "linux", "arm64", v.labels()) : v)))
            .containsExactly("FAILED", "PLATFORM_MISMATCH");
        h.remote.tags.clear(); h.remote.manifests.entrySet().removeIf(e -> e.getKey().contains("deploy-toolchains"));
        assertThat(run(id -> h.remote.manifests.replaceAll((k, v) -> k.contains("deploy-toolchains")
            ? new ToolchainRemoteStore.ManifestInfo(v.manifestDigest(), v.mediaType(), "sha256:" + "2".repeat(64), v.os(), v.arch(), v.labels()) : v)))
            .containsExactly("FAILED", "CONFIG_MISMATCH");
        h.remote.tags.clear(); h.remote.manifests.entrySet().removeIf(e -> e.getKey().contains("deploy-toolchains"));
        assertThat(run(id -> h.remote.manifests.replaceAll((k, v) -> k.contains("deploy-toolchains")
            ? new ToolchainRemoteStore.ManifestInfo(v.manifestDigest(), v.mediaType(), v.configDigest(), v.os(), v.arch(), Map.of()) : v)))
            .containsExactly("FAILED", "SPEC_MISMATCH");
        h.remote.tags.clear(); h.remote.manifests.entrySet().removeIf(e -> e.getKey().contains("deploy-toolchains"));
        assertThat(run(id -> h.remote.tags.clear())).containsExactly("FAILED", "IMAGE_MISSING");
        assertThat(images()).isZero();
    }

    @Test
    void pipelineSourceFactoryConfAndVariableProtectionAreChecked() {
        assertThat(run(id -> { var p = h.factory.pipelines.get(id);
            h.factory.pipelines.put(id, new ToolchainFactoryGateway.Pipeline(p.id(), p.projectId(), "success", p.ref(), p.sha(), "web", p.createdAt())); }))
            .containsExactly("FAILED", "SOURCE_MISMATCH");
        assertThat(run(id -> h.factory.minimumRole = "developer")).containsExactly("FAILED", "FACTORY_VARIABLES_UNPROTECTED");
        h.factory.minimumRole = "maintainer";
        h.factory.files.put(ToolchainFactoryTemplateService.FACTORY_CONF, ToolchainHarness.factoryConf(ToolchainHarness.REGISTRY + "/other/repo"));
        assertThat(run(id -> {})).containsExactly("FAILED", "FACTORY_CONFIG_MISMATCH");
        h.factory.files.put(ToolchainFactoryTemplateService.FACTORY_CONF, "TOOLCHAIN_EVIL=1\n");
        assertThat(run(id -> {})).containsExactly("FAILED", "FACTORY_CONFIG_INVALID");
        h.factory.files.put(ToolchainFactoryTemplateService.FACTORY_CONF, ToolchainHarness.factoryConf(ToolchainHarness.IMAGE_REPOSITORY));
        assertThat(run(id -> {})).containsExactly("READY", "");
        assertThat(images()).isEqualTo(1);
    }

    @Test
    void sameSpecRebuildAfterAFailedAttemptUsesANewTagInsteadOfConflicting() {
        // 첫 시도는 push 까지 했지만 검증 실패 — registry 에 그 시도의 tag 가 남는다.
        assertThat(run(id -> forgeAttestation(id, a -> a.put("materialHash", "0".repeat(64))))).containsExactly("FAILED", "MATERIAL_MISMATCH");
        // stub 의 빌드는 재현되지 않는다(digest 가 tag 마다 다름). 같은 spec 의 다음 시도가 attempt 별 tag 를 쓰므로
        // ALLOW_ONCE registry 의 앞 tag 와 충돌하지 않고 READY 가 된다.
        assertThat(run(id -> {})).containsExactly("READY", "");
        assertThat(h.remote.tags).hasSize(2);
        assertThat(h.remote.tags.keySet()).allMatch(tag -> tag.matches(".*:gradle-[0-9a-f]{64}-[0-9a-f]{8}"));
        assertThat(new java.util.HashSet<>(h.remote.tags.values())).hasSize(2);
    }

    @Test
    void transientRegistryOutageKeepsVerifyingAndRecovers() {
        h.factory.pipelineStatus = "running";
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-outage-01", operator);
        h.provisioning.advance(view.attemptId());
        long pipelineId = h.jdbc.queryForObject("SELECT pipeline_id FROM toolchain_build_attempt WHERE id=?", Long.class, view.attemptId());
        var p = h.factory.pipelines.get(pipelineId);
        h.factory.pipelines.put(pipelineId, new ToolchainFactoryGateway.Pipeline(p.id(), p.projectId(), "success", p.ref(), p.sha(), p.source(), p.createdAt()));
        long jobId = h.factory.jobs.get(pipelineId).get(0).id();
        h.factory.jobs.put(pipelineId, List.of(new ToolchainFactoryGateway.Job(jobId, "toolchain-build", "success", ToolchainHarness.COMMIT, false)));
        h.remote.registryDown = true;
        h.provisioning.advance(view.attemptId());
        assertThat(h.provisioning.get(view.requestId(), operator).attemptStatus()).isEqualTo("VERIFYING");
        h.remote.registryDown = false;
        h.provisioning.advance(view.attemptId());
        assertThat(h.provisioning.get(view.requestId(), operator).status()).isEqualTo("READY");
        assertThat(h.factory.triggers.get()).isEqualTo(1);
    }
}
