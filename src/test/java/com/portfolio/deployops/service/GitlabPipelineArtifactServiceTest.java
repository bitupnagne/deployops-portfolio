package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.dto.GitlabBuildArtifactMetadata;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GitlabPipelineArtifactServiceTest {

    private static final String REPOSITORY = "203.0.113.136:5000/workhub/app";
    private static final String COMMIT_SHA = "0123456789abcdef0123456789abcdef01234567";
    private static final String DIGEST = "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    private final GitlabService gitlabService = mock(GitlabService.class);
    private final GitlabPipelineArtifactService service = new GitlabPipelineArtifactService(gitlabService);
    private final Project project = Project.builder()
        .id(1L)
        .gitlabProjectId(101L)
        .imageRepository(REPOSITORY)
        .build();

    @Test
    void resolvesSuccessfulImageJobArtifactAsSourceOfTruth() throws Exception {
        when(gitlabService.getPipelineJobs("token", null, 101L, 77L)).thenReturn(List.of(
            Map.of("id", 700L, "name", "build_app", "status", "success"),
            Map.of("id", 701L, "name", GitlabCiContract.IMAGE_JOB_NAME, "status", "success")
        ));
        when(gitlabService.downloadJobArtifactFile(
            "token", null, 101L, 701L, GitlabCiContract.ARTIFACT_FILE))
            .thenReturn(validDotenv());

        GitlabBuildArtifactMetadata result = service.resolveAndVerify(
            "token", null, project, Map.of("id", 77L, "sha", COMMIT_SHA));

        assertThat(result.jobId()).isEqualTo(701L);
        assertThat(result.pipelineId()).isEqualTo(77L);
        assertThat(result.repository()).isEqualTo(REPOSITORY);
        assertThat(result.tag()).isEqualTo("main-01234567-77");
        assertThat(result.digest()).isEqualTo(DIGEST);
        assertThat(result.commitSha()).isEqualTo(COMMIT_SHA);
    }

    @Test
    void rejectsArtifactWithoutDigest() throws Exception {
        stubImageJob();
        when(gitlabService.downloadJobArtifactFile(
            "token", null, 101L, 701L, GitlabCiContract.ARTIFACT_FILE))
            .thenReturn(validDotenv().replace("IMAGE_DIGEST=" + DIGEST, "IMAGE_DIGEST="));

        assertThatThrownBy(() -> service.resolveAndVerify(
            "token", null, project, Map.of("id", 77L, "sha", COMMIT_SHA)))
            .isInstanceOf(RemoteExecutionException.class)
            .hasMessageContaining("IMAGE_DIGEST");
    }

    @Test
    void rejectsArtifactFromDifferentPipeline() throws Exception {
        stubImageJob();
        when(gitlabService.downloadJobArtifactFile(
            "token", null, 101L, 701L, GitlabCiContract.ARTIFACT_FILE))
            .thenReturn(validDotenv().replace("CI_PIPELINE_ID=77", "CI_PIPELINE_ID=78"));

        assertThatThrownBy(() -> service.resolveAndVerify(
            "token", null, project, Map.of("id", 77L, "sha", COMMIT_SHA)))
            .isInstanceOf(RemoteExecutionException.class)
            .hasMessageContaining("pipeline id")
            .hasMessageContaining("expected=77")
            .hasMessageContaining("actual=78");
    }

    @Test
    void rejectsArtifactFromDifferentCommit() throws Exception {
        stubImageJob();
        when(gitlabService.downloadJobArtifactFile(
            "token", null, 101L, 701L, GitlabCiContract.ARTIFACT_FILE))
            .thenReturn(validDotenv().replace(COMMIT_SHA,
                "ffffffffffffffffffffffffffffffffffffffff"));

        assertThatThrownBy(() -> service.resolveAndVerify(
            "token", null, project, Map.of("id", 77L, "sha", COMMIT_SHA)))
            .isInstanceOf(RemoteExecutionException.class)
            .hasMessageContaining("commit SHA")
            .hasMessageContaining("expected=")
            .hasMessageContaining("actual=");
    }

    @Test
    void rejectsArtifactForDifferentRepository() throws Exception {
        stubImageJob();
        when(gitlabService.downloadJobArtifactFile(
            "token", null, 101L, 701L, GitlabCiContract.ARTIFACT_FILE))
            .thenReturn(validDotenv().replace(REPOSITORY, REPOSITORY + "-other"));

        assertThatThrownBy(() -> service.resolveAndVerify(
            "token", null, project, Map.of("id", 77L, "sha", COMMIT_SHA)))
            .isInstanceOf(RemoteExecutionException.class)
            .hasMessageContaining("이미지 저장소")
            .hasMessageContaining("expected=");
    }

    @Test
    void rejectsMalformedOrDuplicateDotenvKeys() {
        assertThatThrownBy(() -> service.parseDotenv("IMAGE_TAG=a\nIMAGE_TAG=b\n"))
            .isInstanceOf(RemoteExecutionException.class)
            .hasMessageContaining("중복된 키");
    }

    @Test
    void rejectsMutableLatestTag() throws Exception {
        stubImageJob();
        when(gitlabService.downloadJobArtifactFile(
            "token", null, 101L, 701L, GitlabCiContract.ARTIFACT_FILE))
            .thenReturn(validDotenv().replace("IMAGE_TAG=main-01234567-77", "IMAGE_TAG=latest"));

        assertThatThrownBy(() -> service.resolveAndVerify(
            "token", null, project, Map.of("id", 77L, "sha", COMMIT_SHA)))
            .isInstanceOf(RemoteExecutionException.class)
            .hasMessageContaining("latest");
    }

    @Test
    void rejectsUnsafeOrUnresolvedImageTag() throws Exception {
        stubImageJob();
        when(gitlabService.downloadJobArtifactFile(
            "token", null, 101L, 701L, GitlabCiContract.ARTIFACT_FILE))
            .thenReturn(validDotenv().replace(
                "IMAGE_TAG=main-01234567-77", "IMAGE_TAG=release-${unknown}"));

        assertThatThrownBy(() -> service.resolveAndVerify(
            "token", null, project, Map.of("id", 77L, "sha", COMMIT_SHA)))
            .isInstanceOf(RemoteExecutionException.class)
            .hasMessageContaining("Docker tag 규칙")
            .hasMessageContaining("미치환 토큰");
    }

    @Test
    void rejectsImageTagLongerThanDockerLimit() throws Exception {
        stubImageJob();
        when(gitlabService.downloadJobArtifactFile(
            "token", null, 101L, 701L, GitlabCiContract.ARTIFACT_FILE))
            .thenReturn(validDotenv().replace(
                "IMAGE_TAG=main-01234567-77", "IMAGE_TAG=" + "a".repeat(129)));

        assertThatThrownBy(() -> service.resolveAndVerify(
            "token", null, project, Map.of("id", 77L, "sha", COMMIT_SHA)))
            .isInstanceOf(RemoteExecutionException.class)
            .hasMessageContaining("Docker tag 규칙");
    }

    private static final String BUILDER = "nexus.internal:5000/builders@sha256:" + "b".repeat(64);
    private static final String RUNTIME = "nexus.internal:5000/runtimes@sha256:" + "c".repeat(64);
    private static final String CONFIG_HASH = "d".repeat(64);

    private Project pinnedProject() {
        var job = new com.portfolio.deployops.domain.BuildEnvironmentPin.Job("build_app", 2L, "a".repeat(64), BUILDER,
            3L, RUNTIME, null, null, null, null, null, 1L, "e".repeat(64), 1L,
            BuildConfigurationRevisionService.GRADLE_INIT_SCRIPT, "f".repeat(64), CONFIG_HASH);
        var pinned = Project.builder().id(1L).gitlabProjectId(101L).imageRepository(REPOSITORY).build();
        pinned.setApprovedBuildEnvironment(new com.portfolio.deployops.domain.BuildEnvironmentPin(List.of(job), null, "1".repeat(64)));
        return pinned;
    }

    private String buildEvidence(String jobId, String image, String request) {
        return "JOB_NAME=build_app\nCI_JOB_ID=" + jobId + "\nCI_PIPELINE_ID=77\nCI_COMMIT_SHA=" + COMMIT_SHA
            + "\nDEPLOY_REQUEST_ID=" + request + "\nBUILD_IMAGE=" + image + "\nREPOSITORY_SHA256=" + CONFIG_HASH + "\n";
    }

    private String runtimeEvidence(String runtime) {
        return "CI_JOB_ID=701\nCI_PIPELINE_ID=77\nCI_COMMIT_SHA=" + COMMIT_SHA + "\nDEPLOY_REQUEST_ID=REQ-7\n"
            + BuildEnvironmentPinService.key("RUNTIME_IMAGE", "build_app") + "=" + runtime + "\n";
    }

    private void stubEnvironment(String build, String runtime) throws Exception {
        when(gitlabService.getPipelineJobs("token", null, 101L, 77L)).thenReturn(List.of(
            Map.of("id", 690L, "name", "build_app", "status", "failed"),
            Map.of("id", 700L, "name", "build_app", "status", "success"),
            Map.of("id", 701L, "name", GitlabCiContract.IMAGE_JOB_NAME, "status", "success")));
        when(gitlabService.downloadJobArtifactFile("token", null, 101L, 700L, GitlabCiContract.BUILD_ENVIRONMENT_FILE)).thenReturn(build);
        when(gitlabService.downloadJobArtifactFile("token", null, 101L, 701L, GitlabCiContract.RUNTIME_ENVIRONMENT_FILE)).thenReturn(runtime);
    }

    @Test
    void pinnedBuildEvidenceBindsActualImagesCommitRequestAndPipeline() throws Exception {
        stubEnvironment(buildEvidence("700", BUILDER, "REQ-7"), runtimeEvidence(RUNTIME));

        var summary = service.verifyBuildEnvironment("token", null, pinnedProject(), Map.of("id", 77L, "sha", COMMIT_SHA), 701L, "REQ-7");

        assertThat(summary).anySatisfy(line -> assertThat(line).contains("build_app job #700", BUILDER))
            .anySatisfy(line -> assertThat(line).contains(RUNTIME));
    }

    @Test
    void evidenceFromAnotherImageJobRequestOrConfigurationIsRejected() throws Exception {
        var pipeline = Map.<String, Object>of("id", 77L, "sha", COMMIT_SHA);
        stubEnvironment(buildEvidence("700", "nexus.internal:5000/builders@sha256:" + "9".repeat(64), "REQ-7"), runtimeEvidence(RUNTIME));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinnedProject(), pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("BUILD_IMAGE");

        stubEnvironment(buildEvidence("700", BUILDER, "REQ-8"), runtimeEvidence(RUNTIME));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinnedProject(), pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("DEPLOY_REQUEST_ID");

        stubEnvironment(buildEvidence("690", BUILDER, "REQ-7"), runtimeEvidence(RUNTIME));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinnedProject(), pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("CI_JOB_ID");

        stubEnvironment(buildEvidence("700", BUILDER, "REQ-7"), runtimeEvidence("-"));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinnedProject(), pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("RUNTIME_IMAGE");

        stubEnvironment(buildEvidence("700", BUILDER, "REQ-7").replace(CONFIG_HASH, "0".repeat(64)), runtimeEvidence(RUNTIME));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinnedProject(), pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("REPOSITORY_SHA256");

        stubEnvironment(buildEvidence("700", BUILDER, "REQ-7"), null);
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinnedProject(), pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining(GitlabCiContract.RUNTIME_ENVIRONMENT_FILE);

        stubEnvironment(buildEvidence("700", BUILDER, "REQ-7").replace(COMMIT_SHA, "f".repeat(40)), runtimeEvidence(RUNTIME));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinnedProject(), pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("commit");
    }

    /** review 1: builder 없이 실행 이미지만 고정한 NONE job 은 CI 변수 이미지로 실행되어도 증적 검증을 통과한다. */
    @Test
    void runtimeOnlyPinWithoutBuilderAcceptsTheJobsOwnImage() throws Exception {
        var job = new com.portfolio.deployops.domain.BuildEnvironmentPin.Job("build_app", 0L, null, null,
            3L, RUNTIME, null, null, null, null, null, null, "e".repeat(64), 1L, null, null, null);
        var pinned = Project.builder().id(1L).gitlabProjectId(101L).imageRepository(REPOSITORY).build();
        pinned.setApprovedBuildEnvironment(new com.portfolio.deployops.domain.BuildEnvironmentPin(List.of(job), null, "1".repeat(64)));
        stubEnvironment(buildEvidence("700", "registry.internal:5000/tools/make:1.0", "REQ-7").replace(CONFIG_HASH, "-"),
            runtimeEvidence(RUNTIME));

        var summary = service.verifyBuildEnvironment("token", null, pinned, Map.of("id", 77L, "sha", COMMIT_SHA), 701L, "REQ-7");

        assertThat(summary).anySatisfy(line -> assertThat(line).contains("build_app job #700", "빌드 이미지 -"))
            .anySatisfy(line -> assertThat(line).contains(RUNTIME));
    }

    /** review 5: registry 표기 차이만 있는 같은 digest 는 통과, 다른 digest 는 거부. */
    @Test
    void builderComparisonToleratesRegistryNotationOnly() throws Exception {
        var pipeline = Map.<String, Object>of("id", 77L, "sha", COMMIT_SHA);
        stubEnvironment(buildEvidence("700", "HTTPS://Nexus.Internal:5000/builders@sha256:" + "b".repeat(64), "REQ-7"), runtimeEvidence(RUNTIME));
        assertThat(service.verifyBuildEnvironment("token", null, pinnedProject(), pipeline, 701L, "REQ-7")).isNotEmpty();
        stubEnvironment(buildEvidence("700", "nexus.internal:5000/builders:latest", "REQ-7"), runtimeEvidence(RUNTIME));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinnedProject(), pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("BUILD_IMAGE");
    }

    /** Task 10: Node 고정 빌드는 lock normalization 증적(원본 lock hash = pipeline commit 의 lock)을 남겨야 한다. */
    @Test
    void nodeBuildEvidenceBindsTheOriginalLockOfThePipelineCommitAndTheNormalizationRevision() throws Exception {
        var job = new com.portfolio.deployops.domain.BuildEnvironmentPin.Job("build_app", 2L, "a".repeat(64), BUILDER,
            3L, RUNTIME, null, "yarn", "web/yarn.lock", null, null, 1L, "e".repeat(64), 1L,
            BuildConfigurationRevisionService.NPM_REGISTRY, "f".repeat(64), CONFIG_HASH);
        var pinned = Project.builder().id(1L).gitlabProjectId(101L).imageRepository(REPOSITORY).build();
        pinned.setApprovedBuildEnvironment(new com.portfolio.deployops.domain.BuildEnvironmentPin(List.of(job), null, "1".repeat(64)));
        String lock = "# yarn lockfile v1\n\npkg@^1:\n  version \"1.0.0\"\n";
        String original = com.portfolio.deployops.domain.ToolchainSpec.sha256(lock);
        when(gitlabService.readRepositoryFileBounded("token", null, 101L, "web/yarn.lock", COMMIT_SHA, 1_048_576)).thenReturn(lock);
        var pipeline = Map.<String, Object>of("id", 77L, "sha", COMMIT_SHA);
        String evidence = buildEvidence("700", BUILDER, "REQ-7") + "NODE_LOCK_NORMALIZATION=node-lock-map-v1\nNODE_LOCK_ORIGINAL_SHA256=" + original
            + "\nNODE_LOCK_PREPARED_SHA256=" + "7".repeat(64) + "\nNODE_LOCK_MAPPING_SHA256=" + "8".repeat(64) + "\nNODE_LOCK_MAPPED=12\n";

        stubEnvironment(evidence, runtimeEvidence(RUNTIME));
        assertThat(service.verifyBuildEnvironment("token", null, pinned, pipeline, 701L, "REQ-7"))
            .anySatisfy(line -> assertThat(line).contains("web/yarn.lock", original.substring(0, 12), "node-lock-map-v1", "12건"));

        stubEnvironment(buildEvidence("700", BUILDER, "REQ-7"), runtimeEvidence(RUNTIME));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinned, pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("NODE_LOCK_NORMALIZATION");
        stubEnvironment(evidence.replace(original, "0".repeat(64)), runtimeEvidence(RUNTIME));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinned, pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("NODE_LOCK_ORIGINAL_SHA256");
        stubEnvironment(evidence.replace("node-lock-map-v1", "node-lock-map-v0"), runtimeEvidence(RUNTIME));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinned, pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("NODE_LOCK_NORMALIZATION");
        stubEnvironment(evidence.replace("NODE_LOCK_MAPPED=12", "NODE_LOCK_MAPPED=0"), runtimeEvidence(RUNTIME));
        assertThatThrownBy(() -> service.verifyBuildEnvironment("token", null, pinned, pipeline, 701L, "REQ-7"))
            .isInstanceOf(RemoteExecutionException.class).hasMessageContaining("lock 준비 증적");
    }

    @Test
    void legacyProjectsWithoutAPinDoNotNeedEnvironmentEvidence() throws Exception {
        assertThat(service.verifyBuildEnvironment("token", null, project, Map.of("id", 77L, "sha", COMMIT_SHA), 701L, "REQ-7")).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(gitlabService);
    }

    private void stubImageJob() throws Exception {
        when(gitlabService.getPipelineJobs("token", null, 101L, 77L)).thenReturn(List.of(
            Map.of("id", 701L, "name", GitlabCiContract.IMAGE_JOB_NAME, "status", "success")
        ));
    }

    private String validDotenv() {
        return "IMAGE_REPOSITORY=" + REPOSITORY + "\n"
            + "IMAGE_TAG=main-01234567-77\n"
            + "IMAGE_DIGEST=" + DIGEST + "\n"
            + "CI_COMMIT_SHA=" + COMMIT_SHA + "\n"
            + "CI_PIPELINE_ID=77\n";
    }
}
