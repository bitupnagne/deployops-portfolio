package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.BuildToolType;
import com.portfolio.deployops.domain.BuildEnvironmentPin;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.ProjectToolchainBinding;
import com.portfolio.deployops.domain.SharedDependencyCacheDescriptor;
import com.portfolio.deployops.domain.ToolchainImage;
import com.portfolio.deployops.repository.BuildConfigurationRevisionRepository;
import com.portfolio.deployops.repository.ToolchainCatalogRepository;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;

class BuildEnvironmentPinServiceTest {
    private final ToolchainCatalogRepository catalog = mock(ToolchainCatalogRepository.class);
    private final NexusDependencyUploadService uploads = mock(NexusDependencyUploadService.class);
    private final SystemSettingService settings = mock(SystemSettingService.class);
    private final NexusMetadataService nexus = mock(NexusMetadataService.class);
    private final BuildEnvironmentPinService service = new BuildEnvironmentPinService(catalog, uploads, settings, nexus);
    private BuildConfigurationRevisionRepository revisionRows;

    @org.junit.jupiter.api.BeforeEach
    void realRevisionStore() throws Exception {
        revisionRows = BuildConfigurationRevisionServiceTest.repository("pin");
        service.configureRevisions(new BuildConfigurationRevisionService(revisionRows));
    }

    private ProjectToolchainBinding binding(String scope, String kind, long imageId, String specHash, long generation) {
        var binding = new ProjectToolchainBinding();
        binding.setScopeKey(scope); binding.setKind(kind); binding.setImageId(imageId); binding.setSpecHash(specHash);
        binding.setGeneration(generation);
        return binding;
    }

    private ToolchainImage image(long id, String kind, String family, String spec, String repository, char digest) {
        var image = new ToolchainImage();
        image.setId(id); image.setKind(kind); image.setFamily(family); image.setSpecHash(spec);
        image.setImageRepository(repository); image.setManifestDigest("sha256:" + String.valueOf(digest).repeat(64));
        when(catalog.image(id)).thenReturn(image);
        return image;
    }

    private void mavenRepository(String common) {
        when(settings.get("nexus.dependency.1.maven-common", "")).thenReturn(common);
        when(uploads.binding(1L)).thenReturn(new NexusDependencyUploadService.Binding("project", "maven2", ""));
        when(nexus.runnerMavenBaseUrl()).thenReturn("https://nexus.internal");
    }

    @Test void snapshotRecordsResolvedToolchainRuntimeConfigurationAndProfileReferencesWithoutContent() {
        String profile = "{\"contextPath\":\"/app\",\"httpPort\":8080}";
        var project = Project.builder().id(1L).buildTool(BuildToolType.GRADLE).warRuntimeProfile(profile).build();
        image(2L, "BUILD", "GRADLE", "a".repeat(64), "nexus.internal:5000/builders", 'b');
        image(3L, "RUNTIME", "TOMCAT_RUNTIME", "c".repeat(64), "nexus.internal:5000/runtimes", 'd');
        when(catalog.bindings(1L)).thenReturn(List.of(binding("*", "BUILD", 2L, "a".repeat(64), 4),
            binding("*", "RUNTIME", 3L, "c".repeat(64), 7)));
        mavenRepository("shared");

        var pin = service.resolveForSnapshot(project, List.of());
        var job = pin.jobs().getFirst();

        assertThat(job.imageId()).isEqualTo(2L);
        assertThat(job.specHash()).isEqualTo("a".repeat(64));
        assertThat(job.builderImage()).isEqualTo("nexus.internal:5000/builders@sha256:" + "b".repeat(64));
        assertThat(job.runtimeImage()).isEqualTo("nexus.internal:5000/runtimes@sha256:" + "d".repeat(64));
        assertThat(job.runtimeSpecHash()).isEqualTo("c".repeat(64));
        assertThat(job.buildBindingGeneration()).isEqualTo(4L);
        assertThat(job.runtimeBindingGeneration()).isEqualTo(7L);
        assertThat(job.repositoryConfigKind()).isEqualTo(BuildConfigurationRevisionService.GRADLE_INIT_SCRIPT);
        assertThat(job.repositoryConfig()).as("원문은 snapshot 에 넣지 않고 revision 으로 참조한다").isNull();
        assertThat(job.repositoryConfigRevisionId()).matches("[0-9a-f]{64}");
        assertThat(revisionRows.find(job.repositoryConfigRevisionId()).content())
            .contains("https://nexus.internal/repository/deploy-p1-");
        assertThat(job.repositoryConfigHash()).isEqualTo(com.portfolio.deployops.domain.ToolchainSpec.sha256(
            revisionRows.find(job.repositoryConfigRevisionId()).content()));
        assertThat(pin.warRuntimeProfile()).isEqualTo(profile);
        assertThat(pin.warRuntimeProfileHash()).isEqualTo(com.portfolio.deployops.domain.ToolchainSpec.sha256(profile));
        assertThat(revisionRows.find(pin.warRuntimeProfileRevisionId()).content()).isEqualTo(profile);
        assertThat(service.variables(pin))
            .containsEntry(BuildEnvironmentPinService.key("REPOSITORY_SHA256", "build_app"), job.repositoryConfigHash())
            .containsEntry(BuildEnvironmentPinService.key("RUNTIME_IMAGE", "build_app"), job.runtimeImage());
    }

    @Test void approvedSnapshotKeepsDigestsAndPastSettingsAfterDefaultsCiVariablesAndCatalogChange() {
        var project = Project.builder().id(1L).buildTool(BuildToolType.MAVEN).build();
        var image = image(2L, "BUILD", "MAVEN", "a".repeat(64), "nexus.internal:5000/builders", 'b');
        image(5L, "BUILD", "MAVEN", "e".repeat(64), "nexus.internal:5000/builders", 'f');
        when(catalog.bindings(1L)).thenReturn(List.of(binding("*", "BUILD", 2L, "a".repeat(64), 1)));
        mavenRepository("shared");
        var pin = service.capture(project, List.of());
        var approved = service.variables(pin);
        String approvedSettings = new String(java.util.Base64.getDecoder().decode(
            approved.get(BuildEnvironmentPinService.key("REPOSITORY_CONFIG", "build_app"))), java.nio.charset.StandardCharsets.UTF_8);

        // 승인 후: 프로젝트 기본 선택 변경, 공용 저장소(=생성될 MAVEN_SETTINGS_FILE 내용) 변경, 카탈로그 행 변경
        when(catalog.bindings(1L)).thenReturn(List.of(binding("*", "BUILD", 5L, "e".repeat(64), 2)));
        mavenRepository("other-shared");
        image.setImageRepository("nexus.internal:5000/renamed");

        assertThat(service.variables(pin)).isEqualTo(approved)
            .containsEntry("DEPLOYOPS_BUILD_IMAGE_BUILD_APP", "nexus.internal:5000/builders@sha256:" + "b".repeat(64));
        assertThat(approvedSettings).contains("<mirrorOf>*</mirrorOf>").doesNotContain("other-shared");
        var fresh = service.capture(project, List.of());
        assertThat(fresh.jobs().getFirst().repositoryConfigRevisionId()).isNotEqualTo(pin.jobs().getFirst().repositoryConfigRevisionId());
        assertThat(fresh.jobs().getFirst().builderImage()).endsWith("f".repeat(64));
        // 카탈로그 참조가 바뀌었으므로 실행 전 확인은 새 값으로 대신하지 않고 차단한다.
        assertThatThrownBy(() -> service.verifyReady(1L, pin)).hasMessageContaining("카탈로그");
    }

    @Test void missingPastRevisionBlocksInsteadOfUsingCurrentSettings() {
        var project = Project.builder().id(1L).buildTool(BuildToolType.GRADLE).build();
        image(2L, "BUILD", "GRADLE", "a".repeat(64), "nexus.internal:5000/builders", 'b');
        when(catalog.bindings(1L)).thenReturn(List.of(binding("*", "BUILD", 2L, "a".repeat(64), 1)));
        mavenRepository("shared");
        var pin = service.capture(project, List.of());
        // 다른 DB(=revision 유실)로 바꾼 뒤 실행 변수를 만들면 명확히 막혀야 한다.
        try {
            service.configureRevisions(new BuildConfigurationRevisionService(BuildConfigurationRevisionServiceTest.repository("empty")));
        } catch (Exception e) { throw new IllegalStateException(e); }

        assertThatThrownBy(() -> service.variables(pin))
            .hasMessageContaining("찾을 수 없습니다").hasMessageContaining("현재 설정으로 대신 실행하지 않습니다");
    }

    @Test void preparingANewSelectionRefusesTheSnapshotInsteadOfSilentlyUsingTheOldOne() {
        image(2L, "BUILD", "MAVEN", "a".repeat(64), "nexus.internal:5000/builders", 'b');
        when(catalog.bindings(1L)).thenReturn(List.of(binding("*", "BUILD", 2L, "a".repeat(64), 1)));
        var waiting = new com.portfolio.deployops.domain.ToolchainRequest();
        waiting.setStatus("WAITING");
        when(catalog.projectRequests(1L)).thenReturn(List.of(waiting));

        assertThatThrownBy(() -> service.resolveForSnapshot(Project.builder().id(1L).buildTool(BuildToolType.MAVEN).build(), List.of()))
            .hasMessageContaining("준비 중");
    }

    @Test void componentsWithDifferentJdksGetTheirOwnPinnedBuilderVariables() {
        var project = Project.builder().id(1L).buildTool(BuildToolType.MAVEN).build();
        image(2L, "BUILD", "MAVEN", "a".repeat(64), "nexus.internal:5000/maven-jdk8", 'b');
        image(3L, "BUILD", "MAVEN", "c".repeat(64), "nexus.internal:5000/maven-jdk17", 'd');
        when(catalog.bindings(1L)).thenReturn(List.of(binding("*", "BUILD", 2L, "a".repeat(64), 1),
            binding("component:9", "BUILD", 3L, "c".repeat(64), 3)));
        mavenRepository("shared");
        var legacy = com.portfolio.deployops.domain.DeployComponent.builder().id(8L).code("legacy")
            .artifactType(com.portfolio.deployops.domain.ArtifactType.CONTAINER).buildTool(BuildToolType.MAVEN).build();
        var modern = com.portfolio.deployops.domain.DeployComponent.builder().id(9L).code("modern")
            .artifactType(com.portfolio.deployops.domain.ArtifactType.CONTAINER).buildTool(BuildToolType.MAVEN).build();

        var pin = service.capture(project, List.of(modern, legacy));
        var variables = service.variables(pin);

        assertThat(pin.jobs()).extracting(BuildEnvironmentPin.Job::name).containsExactly("build_app_legacy", "build_app_modern");
        assertThat(pin.jobs()).extracting(BuildEnvironmentPin.Job::componentId).containsExactly(8L, 9L);
        assertThat(variables.get(BuildEnvironmentPinService.key("BUILD_IMAGE", "build_app_legacy"))).endsWith("b".repeat(64));
        assertThat(variables.get(BuildEnvironmentPinService.key("BUILD_IMAGE", "build_app_modern"))).endsWith("d".repeat(64));
        assertThat(pin.jobs()).extracting(BuildEnvironmentPin.Job::buildBindingGeneration).containsExactly(1L, 3L);
    }

    @Test void pinsCreatedBeforeRevisionsKeepUsingTheirSignedInlineContent() {
        var legacy = new BuildEnvironmentPin(List.of(new BuildEnvironmentPin.Job("build_app", 2L, "a".repeat(64),
            "nexus.internal:5000/b@sha256:" + "b".repeat(64), 0, null, "<settings/>", null, null)), null);
        assertThat(service.variables(legacy))
            .containsEntry(BuildEnvironmentPinService.key("REPOSITORY_SHA256", "build_app"),
                com.portfolio.deployops.domain.ToolchainSpec.sha256("<settings/>"));
        assertThat(BuildEnvironmentPinService.pipelineVariables(legacy)).isEqualTo(service.variables(legacy));
    }

    @Test void frozenPipelineInputsKeepTheSelectedDigestAndNexusGroupAfterChanges() {
        var project = Project.builder().id(1L).buildTool(BuildToolType.GRADLE).build();
        var binding = new ProjectToolchainBinding();
        binding.setScopeKey("*"); binding.setKind("BUILD"); binding.setImageId(2L); binding.setSpecHash("a".repeat(64));
        var image = new ToolchainImage();
        image.setId(2L); image.setKind("BUILD"); image.setFamily("GRADLE"); image.setSpecHash(binding.getSpecHash());
        image.setImageRepository("nexus.internal:5000/gradle"); image.setManifestDigest("sha256:" + "b".repeat(64));
        when(catalog.bindings(1L)).thenReturn(List.of(binding));
        when(catalog.image(2L)).thenReturn(image);
        when(settings.get("nexus.dependency.1.maven-common", "")).thenReturn("shared");
        when(uploads.binding(1L)).thenReturn(new NexusDependencyUploadService.Binding("project", "maven2", ""));
        when(nexus.runnerMavenBaseUrl()).thenReturn("https://nexus.internal");

        var pin = service.capture(project, List.of());
        var frozen = service.variables(pin);
        when(settings.get("nexus.dependency.1.maven-common", "")).thenReturn("other");
        image.setManifestDigest("sha256:" + "c".repeat(64));

        assertThat(service.variables(pin)).isEqualTo(frozen)
            .containsEntry("DEPLOYOPS_BUILD_IMAGE_BUILD_APP", "nexus.internal:5000/gradle@sha256:" + "b".repeat(64));
        assertThat(service.repositoryConfig(pin.jobs().getFirst())).contains("https://nexus.internal/repository/deploy-p1-");
        assertThat(service.capture(project, List.of())).isNotEqualTo(pin);
    }

    @Test void legacyProjectsKeepTheirExistingCiConfiguration() {
        when(catalog.bindings(1L)).thenReturn(List.of());
        assertThat(service.capture(Project.builder().id(1L).build(), List.of())).isNull();
    }

    @Test void aBindingWithoutAnImmutableImageIsRejected() {
        var binding = new ProjectToolchainBinding();
        binding.setScopeKey("*"); binding.setKind("BUILD"); binding.setImageId(2L);
        when(catalog.bindings(1L)).thenReturn(List.of(binding));
        assertThatThrownBy(() -> service.capture(Project.builder().id(1L).buildTool(BuildToolType.GRADLE).build(), List.of()))
            .hasMessageContaining("빌드 환경");
    }

    @Test void executionRequiresCurrentRunnerEvidenceForTheApprovedJdkDigest() {
        var image = new ToolchainImage();
        image.setId(2L); image.setKind("BUILD"); image.setFamily("JDK"); image.setSpecHash("a".repeat(64));
        image.setImageRepository("nexus.internal:5000/jdk"); image.setManifestDigest("sha256:" + "b".repeat(64));
        var pin = new BuildEnvironmentPin(List.of(new BuildEnvironmentPin.Job("build_app", image.getId(),
            image.getSpecHash(), image.reference(), 0, null, null, null, null)), null);
        when(catalog.image(2L)).thenReturn(image);
        var runners = mock(RunnerToolchainPreparation.class);
        service.configureRunnerVerification(runners);
        when(runners.verifyReady(any(), eq(1L))).thenReturn(
            new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.UNVERIFIED, "missing"),
            new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PREPARED, "ready"));

        assertThatThrownBy(() -> service.verifyReady(1L, pin)).hasMessageContaining("Runner");
        service.verifyReady(1L, pin);
    }

    private BuildEnvironmentPin jdkPin() {
        var image = new ToolchainImage();
        image.setId(2L); image.setKind("BUILD"); image.setFamily("JDK"); image.setSpecHash("a".repeat(64));
        image.setImageRepository("nexus.internal:5000/jdk"); image.setManifestDigest("sha256:" + "b".repeat(64));
        when(catalog.image(2L)).thenReturn(image);
        return new BuildEnvironmentPin(List.of(new BuildEnvironmentPin.Job("build_app", image.getId(),
            image.getSpecHash(), image.reference(), 0, null, null, null, null)), null);
    }

    private static RunnerToolchainPreparation.Result notLocal() {
        return new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PENDING,
            "Runner #7 준비 확인 실패(TOOLCHAIN_IMAGE_NOT_LOCAL): Runner 호스트 Docker 에 승인 이미지(digest)가 없습니다.", true,
            RunnerToolchainPreparation.IMAGE_NOT_LOCAL);
    }

    @Test void aMissingRunnerImageIsPulledAgainOnceBeforeTheRequestFails() {
        // r18 R6: 승인 이미지가 Runner 호스트에서 지워졌을 때 기존 준비 경로(digest pull)를 한 번 시도한다.
        var pin = jdkPin();
        var runners = mock(RunnerToolchainPreparation.class);
        service.configureRunnerVerification(runners);
        when(runners.verifyReady(any(), eq(1L))).thenReturn(notLocal());
        when(runners.prepare(any(), eq(1L))).thenReturn(
            new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PREPARED, "ready"));

        service.verifyReady(1L, pin);

        verify(runners, org.mockito.Mockito.times(1)).verifyReady(any(), eq(1L));
        verify(runners, org.mockito.Mockito.times(1)).prepare(any(), eq(1L));
    }

    @Test void theFailureReasonCarriesTheRunnerCodeAndActionWhenTheSecondPullAlsoFails() {
        var pin = jdkPin();
        var runners = mock(RunnerToolchainPreparation.class);
        service.configureRunnerVerification(runners);
        when(runners.verifyReady(any(), eq(1L))).thenReturn(notLocal());
        when(runners.prepare(any(), eq(1L))).thenReturn(new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PENDING,
            "Runner #7 준비 확인 실패(TOOLCHAIN_IMAGE_PULL_FAILED): Runner 호스트가 내부 registry 에서 승인 이미지(digest)를 받지 못했습니다.", true,
            "TOOLCHAIN_IMAGE_PULL_FAILED"));

        assertThatThrownBy(() -> service.verifyReady(1L, pin))
            .hasMessageContaining("승인된 이미지가 프로젝트 Runner에 준비되어 있는지 확인하지 못했습니다.")
            .hasMessageContaining("Runner #7 준비 확인 실패(TOOLCHAIN_IMAGE_PULL_FAILED): ")
            .hasMessageContaining("registry");
        verify(runners, org.mockito.Mockito.times(1)).prepare(any(), eq(1L));   // 한 번만 다시 시도한다
    }

    @Test void otherRunnerRefusalsAreReportedWithTheirCodeWithoutAPull() {
        var pin = jdkPin();
        var runners = mock(RunnerToolchainPreparation.class);
        service.configureRunnerVerification(runners);
        when(runners.verifyReady(any(), eq(1L))).thenReturn(new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PENDING,
            "Runner #7 준비 확인 실패(TOOLCHAIN_PROBE_FAILED): 승인 이미지를 Runner 호스트에서 실행 확인하지 못했습니다.", true, "TOOLCHAIN_PROBE_FAILED"));

        assertThatThrownBy(() -> service.verifyReady(1L, pin))
            .hasMessageContaining("Runner #7 준비 확인 실패(TOOLCHAIN_PROBE_FAILED): ");
        verify(runners, never()).prepare(any(), any());
        assertThat(BuildEnvironmentPinService.runnerNotReady(null)).isEqualTo(BuildEnvironmentPinService.RUNNER_NOT_READY);
        assertThat(BuildEnvironmentPinService.runnerNotReady(notLocal()))
            .isEqualTo(BuildEnvironmentPinService.RUNNER_NOT_READY + " " + notLocal().note());
    }

    @Test void approvedCacheKeyIsRequiredBeforeRequestAndOnlyAReadyDigestIsPassedToGitlab() {
        String key = "a".repeat(64), content = "b".repeat(64), digest = "sha256:" + "c".repeat(64);
        String builder = "nexus.internal:5000/builders@" + digest, platform = "linux/amd64";
        var pin = new BuildEnvironmentPin(List.of(new BuildEnvironmentPin.Job("build_app", 2, key, builder,
            0, null, null, null, null, new BuildEnvironmentPin.SharedCache(7L, key, platform))), null);
        var cache = mock(SharedDependencyCacheService.class);
        service.configureSharedCaches(cache);
        var oldBinding = mock(SharedDependencyCacheService.CachePlan.class);
        when(oldBinding.cacheKey()).thenReturn("d".repeat(64));
        when(cache.plan(1L, 7L, builder, platform)).thenReturn(oldBinding);
        var variables = new LinkedHashMap<String, String>();
        var logs = new ArrayList<String>();

        service.appendSharedCacheVariables(1L, pin, variables, logs::add);
        assertThat(variables).isEmpty();
        verify(cache, never()).request(any());

        var current = mock(SharedDependencyCacheService.CachePlan.class);
        when(current.cacheKey()).thenReturn(key);
        when(current.state()).thenReturn("QUEUED");
        when(cache.plan(1L, 7L, builder, platform)).thenReturn(current);
        when(cache.request(current)).thenReturn(current);
        service.appendSharedCacheVariables(1L, pin, variables, logs::add);
        assertThat(variables).isEmpty();
        assertThat(logs).anySatisfy(line -> assertThat(line).contains("QUEUED", "Nexus"));

        var descriptor = mock(SharedDependencyCacheDescriptor.class);
        when(descriptor.reference()).thenReturn("nexus.internal:5000/cache/pack@" + digest);
        when(descriptor.platform()).thenReturn(platform);
        when(current.descriptor()).thenReturn(descriptor);
        service.appendSharedCacheVariables(1L, pin, variables, logs::add);
        assertThat(variables).containsEntry("DEPLOYOPS_OCI_CACHE_IMAGE_BUILD_APP", descriptor.reference())
            .containsEntry("DEPLOYOPS_OCI_CACHE_PLATFORM_BUILD_APP", platform);
        assertThat(variables.get("DEPLOYOPS_OCI_CACHE_NONCE")).matches("[0-9a-f]{32}");
    }
}
