package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.BuildToolType;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.ServerType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

class GitlabCiMultiComponentTemplateTest {
    private final GitlabCiTemplateService service = new GitlabCiTemplateService();
    @TempDir Path temporary;

    private Project project() {
        return Project.builder().id(90L).gitlabProjectId(22L).imageRepository("registry.internal:5000/qa/api")
            .buildTool(BuildToolType.MAVEN).components(List.of(
                component("api", ServerType.WAS, ArtifactType.CONTAINER, BuildToolType.MAVEN, "api/target/*.jar"),
                component("web", ServerType.WEB, ArtifactType.STATIC_BUNDLE, BuildToolType.NPM, "web/dist/")
            )).build();
    }

    private DeployComponent component(String code, ServerType role, ArtifactType type, BuildToolType tool, String artifact) {
        return DeployComponent.builder().id(code.equals("api") ? 1L : 2L).code(code).role(role).artifactType(type)
            .imageRepository("registry.internal:5000/qa/" + code).buildTool(tool)
            .buildCommand(code.equals("api") ? "mvn -B -f api/pom.xml --settings \"$MAVEN_SETTINGS_FILE\" verify" : "cd web && npm ci && npm run build")
            .artifactPath(artifact).dockerfilePath(code + "/Dockerfile").dockerContextPath(code).build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> yaml(Project project) { return new Yaml().load(service.generate(project)); }
    @SuppressWarnings("unchecked")
    private Map<String, Object> job(Map<String, Object> yaml, String name) { return (Map<String, Object>) yaml.get(name); }

    @Test
    @SuppressWarnings("unchecked")
    void independentBuildsPublishOneCompleteManifestAndCompatiblePrimaryArtifact() {
        Map<String, Object> yaml = yaml(project());
        Map<String, Object> api = job(yaml, "build_app_api"), web = job(yaml, "build_app_web");
        var apiImage = BuildEnvironmentPinService.key("BUILD_IMAGE", "build_app_api");
        var webImage = BuildEnvironmentPinService.key("BUILD_IMAGE", "build_app_web");
        assertThat(api.get("image")).isEqualTo("$" + apiImage);
        assertThat(web.get("image")).isEqualTo("$" + webImage);
        assertThat((Map<String, Object>) api.get("variables")).containsEntry(apiImage, "$MAVEN_BUILD_IMAGE");
        assertThat((Map<String, Object>) web.get("variables")).containsEntry(webImage, "$CI_BUILD_IMAGE");
        assertThat((List<String>) api.get("script")).first().isEqualTo("mvn -B -f api/pom.xml --settings \"$MAVEN_SETTINGS_FILE\" verify");
        assertThat((List<String>) web.get("script")).first().isEqualTo("cd web && npm ci && npm run build");
        assertThat((List<String>) api.get("script")).hasSize(1);
        assertThat((List<String>) api.get("after_script")).last().asString().contains(GitlabCiContract.BUILD_ENVIRONMENT_FILE, "CI_JOB_STATUS");
        assertThat((List<String>) web.get("after_script")).last().asString().contains(GitlabCiContract.BUILD_ENVIRONMENT_FILE);
        assertThat((List<String>) ((Map<String, Object>) api.get("artifacts")).get("paths"))
            .containsExactly("api/target/*.jar", GitlabCiContract.BUILD_ENVIRONMENT_FILE);
        assertThat((List<String>) ((Map<String, Object>) web.get("artifacts")).get("paths"))
            .containsExactly("web/dist", GitlabCiContract.BUILD_ENVIRONMENT_FILE);
        Map<String, Object> image = job(yaml, GitlabCiContract.IMAGE_JOB_NAME);
        assertThat((List<String>) image.get("needs")).containsExactly("build_app_api", "build_app_web");
        Map<String, Object> artifacts = (Map<String, Object>) image.get("artifacts");
        assertThat(artifacts.get("when")).isEqualTo("on_success");
        assertThat((List<String>) artifacts.get("paths")).containsExactly("deploy-image.env", "deploy-release.json",
            GitlabCiContract.RUNTIME_ENVIRONMENT_FILE);
        assertThat((List<String>) image.get("script")).allMatch(String.class::isInstance);
        assertThat(service.generate(project())).doesNotContain("DEPLOY_SCOPE", "when: always\n    paths");
    }

    @Test
    void ignoresProxyReloadPlusInactiveComponentsWithoutChangingSingleImageContract() {
        Project project = project();
        project.getComponents().get(1).setArtifactType(ArtifactType.PROXY_RELOAD);
        String single = service.generate(project);
        assertThat(single).contains("build_app:", "deploy-image.env").doesNotContain("deploy-release.json", "build_app_web:");
        project.getComponents().get(1).setArtifactType(ArtifactType.STATIC_BUNDLE);
        project.getComponents().get(1).setActive(false);
        assertThat(service.generate(project)).isEqualTo(single);
    }

    @Test
    void rejectsSingleCustomRepositoryBeforeGeneratingAnIncompatibleCiContract() {
        Project project = project();
        project.setComponents(List.of(project.getComponents().get(1)));
        assertThatThrownBy(() -> service.generate(project))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("프로젝트 대표 이미지 저장소");
        project.getComponents().get(0).setImageRepository(null);
        assertThat(service.generate(project)).contains("build_app:", "deploy-image.env")
            .doesNotContain("deploy-release.json");
        project.getComponents().get(0).setImageRepository("  " + project.getImageRepository() + "  ");
        assertThat(service.generate(project)).contains("build_app:", "deploy-image.env")
            .doesNotContain("deploy-release.json");
    }

    @Test
    void rejectsDuplicateRepositoriesAndMissingUniquePrimary() {
        Project project = project();
        project.getComponents().get(1).setImageRepository(project.getImageRepository());
        assertThatThrownBy(() -> service.generate(project)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("서로 다른");
        Project missing = project(); missing.setImageRepository("registry.internal:5000/qa/other");
        assertThatThrownBy(() -> service.generate(missing)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("대표 이미지");
    }

    @Test
    void rejectsEscapingPathsControlCharactersAndOverlappingArtifacts() {
        for (String path : List.of("../Dockerfile", "/Dockerfile", "C:/Dockerfile", "a/../Dockerfile", "Dockerfile\njob:")) {
            Project project = project(); project.getComponents().get(1).setDockerfilePath(path);
            assertThatThrownBy(() -> service.generate(project)).isInstanceOf(IllegalArgumentException.class);
        }
        Project duplicate = project(); duplicate.getComponents().get(1).setArtifactPath("./api//target/app.jar");
        assertThatThrownBy(() -> service.generate(duplicate)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("겹칩니다");
        Project control = project(); control.getComponents().get(1).setBuildCommand("npm build\nexfiltrate");
        assertThatThrownBy(() -> service.generate(control)).isInstanceOf(IllegalArgumentException.class);
        Project variable = project(); variable.getComponents().get(1).setArtifactPath("$OUTSIDE/secret");
        assertThatThrownBy(() -> service.generate(variable)).isInstanceOf(IllegalArgumentException.class);
        Project nullCode = project(); nullCode.getComponents().get(1).setCode(null);
        assertThatThrownBy(() -> service.generate(nullCode)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void dataPathsAreShellQuotedAndBuildCommandIsPreservedAsIntentionalCommand() {
        Project project = project();
        project.getComponents().get(1).setDockerfilePath("web/$HOME's Dockerfile");
        project.getComponents().get(1).setDockerContextPath("web/$(touch injected)");
        Map<String, Object> yaml = yaml(project);
        assertThat(job(yaml, GitlabCiContract.IMAGE_JOB_NAME).get("script").toString())
            .contains("'web/$HOME'\"'\"'s Dockerfile'", "'web/$(touch injected)'");
    }

    @Test
    void emittedImageScriptActuallyWritesBothDigestsAndPrimaryFromSameJob() throws Exception {
        runImageScript(false);
        var manifest = new ObjectMapper().readTree(temporary.resolve("deploy-release.json").toFile());
        assertThat(manifest.path("schemaVersion").asInt()).isEqualTo(1);
        assertThat(manifest.path("pipelineId").asLong()).isEqualTo(42L);
        assertThat(manifest.path("commitSha").asText()).isEqualTo("c".repeat(40));
        assertThat(manifest.path("components")).hasSize(2);
        assertThat(manifest.path("components").get(0).path("code").asText()).isEqualTo("api");
        assertThat(manifest.path("components").get(0).path("digest").asText()).isEqualTo("sha256:" + "a".repeat(64));
        assertThat(manifest.path("components").get(1).path("code").asText()).isEqualTo("web");
        assertThat(manifest.path("components").get(1).path("digest").asText()).isEqualTo("sha256:" + "b".repeat(64));
        assertThat(Files.readString(temporary.resolve("deploy-image.env")))
            .contains("IMAGE_REPOSITORY=registry.internal:5000/qa/api", "IMAGE_DIGEST=sha256:" + "a".repeat(64), "CI_PIPELINE_ID=42");
        String calls = Files.readString(temporary.resolve("docker-calls.log"));
        assertThat(calls).contains("build --network=none --pull=false --build-arg RUNTIME_BASE_IMAGE=internal/runtime@sha256:",
            "-f api/Dockerfile", "-f web/Dockerfile", "push registry.internal:5000/qa/web:");
        assertThat(calls).doesNotContain("fixture-password");
    }

    @Test
    void secondPublishFailureStopsJobAndNeverCompletesReleaseManifest() throws Exception {
        runImageScript(true);
        String partial = Files.readString(temporary.resolve("deploy-release.json"));
        assertThat(partial).doesNotContain("\"code\":\"web\"").doesNotEndWith("]}\n");
    }

    @Test
    @SuppressWarnings("unchecked")
    void eachBuildJobUsesItsOwnDependencyCacheSlot() {
        Map<String, Object> yaml = yaml(project());
        Map<String, Object> apiCache = (Map<String, Object>) job(yaml, "build_app_api").get("cache");
        assertThat(apiCache.get("key")).isEqualTo("deploy-deps-maven-build_app_api-v1-g$DEPENDENCY_CACHE_GENERATION");
        Map<String, Object> webCache = (Map<String, Object>) job(yaml, "build_app_web").get("cache");
        assertThat(webCache).containsEntry("key", "$" + BuildEnvironmentPinService.key("NODE_CACHE", "build_app_web"));
        assertThat(webCache.get("paths")).isEqualTo(List.of(".npm/", ".yarn-download-cache/"));
    }

    @SuppressWarnings("unchecked")
    private void runImageScript(boolean failWeb) throws Exception {
        runImageScript(failWeb, Map.of());
    }

    @SuppressWarnings("unchecked")
    private void runImageScript(boolean failWeb, Map<String, String> extra) throws Exception {
        Map<String, Object> yaml = yaml(project());
        List<String> scripts = (List<String>) job(yaml, GitlabCiContract.IMAGE_JOB_NAME).get("script");
        String stub = """
            set -eu
            docker() {
              printf '%s\\n' "$*" >> docker-calls.log
              case "$1" in
                login) cat >/dev/null ;;
                image)
                  case "$*" in
                    *runtime@*) printf '%s\\n' '["sha256:r1","sha256:r2"]' ;;
                    */api:*) if [ "${FOREIGN_BASE:-false}" = true ]; then printf '%s\\n' '["sha256:x1","sha256:a1"]'; else printf '%s\\n' '["sha256:r1","sha256:r2","sha256:a1"]'; fi ;;
                    *) return 20 ;;
                  esac ;;
                build) : ;;
                push) if [ "${FAIL_WEB:-false}" = true ] && [ "$2" != "${2%/web:*}" ]; then return 17; fi ;;
                inspect)
                  case "$*" in
                    */api:*) printf '%s\\n' 'registry.internal:5000/qa/api@sha256:API_DIGEST' ;;
                    */web:*) printf '%s\\n' 'registry.internal:5000/qa/web@sha256:WEB_DIGEST' ;;
                    *) return 19 ;;
                  esac ;;
                *) return 18 ;;
              esac
            }
            """.replace("API_DIGEST", "a".repeat(64)).replace("WEB_DIGEST", "b".repeat(64));
        Path script = temporary.resolve("image-job.sh");
        Files.writeString(script, stub + String.join("\n", scripts) + "\n");
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        String bash = windows ? Path.of(System.getenv().getOrDefault("ProgramFiles", "C:/Program Files"), "Git", "bin", "bash.exe").toString() : "/bin/bash";
        ProcessBuilder builder = new ProcessBuilder(bash, "--noprofile", "--norc", script.toAbsolutePath().toString())
            .directory(temporary.toFile()).redirectErrorStream(true).redirectOutput(temporary.resolve("script-output.log").toFile());
        builder.environment().putAll(Map.of("DEPLOY_IMAGE_TAG_PATTERN", "${branch}-${shortSha}-${pipelineId}",
            "CI_COMMIT_REF_SLUG", "main", "CI_COMMIT_SHORT_SHA", "cccccccc", "CI_COMMIT_SHA", "c".repeat(40),
            "CI_PIPELINE_ID", "42", "NEXUS_REGISTRY_USER", "fixture", "NEXUS_REGISTRY_PASSWORD", "fixture-password",
            "FAIL_WEB", String.valueOf(failWeb), "RUNTIME_BASE_IMAGE", "internal/runtime@sha256:" + "d".repeat(64)));
        builder.environment().put("CI_PROJECT_DIR", temporary.toAbsolutePath().toString().replace('\\', '/'));
        builder.environment().putAll(extra);
        Process process = builder.start();
        assertThat(process.waitFor(Duration.ofSeconds(15).toMillis(), TimeUnit.MILLISECONDS)).isTrue();
        if (extra.containsKey("EXPECT_EXIT")) assertThat(process.exitValue()).isEqualTo(Integer.parseInt(extra.get("EXPECT_EXIT")));
        else assertThat(process.exitValue()).isEqualTo(failWeb ? 17 : 0);
    }

    /** review 3: 저장소 Dockerfile 이 고정 실행 이미지를 무시(다른 FROM)하면 layer 대조에서 push 전에 멈춘다. */
    @Test
    void appImageNotBuiltOnThePinnedRuntimeStopsBeforePush() throws Exception {
        String runtime = "internal/runtime@sha256:" + "3".repeat(64);
        runImageScript(false, Map.of("DEPLOYOPS_PINNED_BUILD", "1", "CI_JOB_ID", "503", "DEPLOY_REQUEST_ID", "REQ-42",
            BuildEnvironmentPinService.key("RUNTIME_IMAGE", "build_app_api"), runtime, "FOREIGN_BASE", "true", "EXPECT_EXIT", "1"));
        String calls = Files.readString(temporary.resolve("docker-calls.log"));
        assertThat(calls).contains("image inspect").doesNotContain("push registry.internal:5000/qa/api:");
        assertThat(Files.readString(temporary.resolve("script-output.log"))).contains("승인된 실행 이미지 위에");
        assertThat(Files.readString(temporary.resolve(GitlabCiContract.RUNTIME_ENVIRONMENT_FILE)))
            .doesNotContain(BuildEnvironmentPinService.key("RUNTIME_IMAGE", "build_app_api"));
    }

    /** review 5: CI_JOB_IMAGE 표기 차이(docker.io/library 축약·대소문자)는 허용, digest 차이·미전개 변수는 거부. */
    @Test
    @SuppressWarnings("unchecked")
    void pinnedImageCheckToleratesRegistryNotationButNotOtherDigestsOrUnexpandedValues() throws Exception {
        String check = ((List<String>) job(yaml(project()), "build_app_api").get("before_script")).getFirst();
        String key = BuildEnvironmentPinService.key("BUILD_IMAGE", "build_app_api");
        String pinned = "docker.io/library/maven@sha256:" + "1".repeat(64);
        Map<String, Integer> cases = new java.util.LinkedHashMap<>();
        cases.put(pinned, 0);
        cases.put("maven@sha256:" + "1".repeat(64), 0);
        cases.put("Docker.IO/library/Maven@sha256:" + "1".repeat(64), 0);
        cases.put("maven@sha256:" + "2".repeat(64), 1);
        cases.put("other/maven@sha256:" + "1".repeat(64), 1);
        cases.put("$" + key, 1);
        for (var entry : cases.entrySet()) {
            Path dir = Files.createDirectories(temporary.resolve("check" + Math.abs(entry.getKey().hashCode())));
            Path script = dir.resolve("check.sh");
            Files.writeString(script, "set -eu\n" + check + "\n");
            ProcessBuilder builder = new ProcessBuilder(bash(), "--noprofile", "--norc", script.toAbsolutePath().toString())
                .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(dir.resolve("out.log").toFile());
            builder.environment().putAll(Map.of("DEPLOYOPS_PINNED_BUILD", "1", key, pinned, "CI_JOB_IMAGE", entry.getKey(),
                "CI_PROJECT_DIR", dir.toAbsolutePath().toString().replace('\\', '/')));
            Process process = builder.start();
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(entry.getKey() + " " + Files.readString(dir.resolve("out.log"))).isEqualTo(entry.getValue());
        }
    }

    private static String bash() {
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        return windows ? Path.of(System.getenv().getOrDefault("ProgramFiles", "C:/Program Files"), "Git", "bin", "bash.exe").toString() : "/bin/bash";
    }

    /**
     * Task 7: 생성된 빌드 job·이미지 job 의 증적 줄을 실제 bash 로 실행하고, 그 파일을 배포시스템 검증기에 그대로 넣어
     * 두 배포 단위가 각자 다른 고정 빌드 이미지(다른 JDK/도구)·실행 이미지를 썼다는 결속이 통과하는지 확인한다.
     */
    @Test
    @SuppressWarnings("unchecked")
    void pinnedJobsEmitEnvironmentEvidenceThatTheArtifactVerifierAccepts() throws Exception {
        String commit = "c".repeat(40), apiBuilder = "nexus.internal:5000/maven-jdk8@sha256:" + "1".repeat(64);
        String webBuilder = "nexus.internal:5000/node22@sha256:" + "2".repeat(64), runtime = "internal/runtime@sha256:" + "3".repeat(64);
        Map<String, Object> yaml = yaml(project());
        Map<String, String> builders = Map.of("build_app_api", apiBuilder, "build_app_web", webBuilder);
        for (String name : List.of("build_app_api", "build_app_web")) {
            List<String> scripts = (List<String>) job(yaml, name).get("after_script");
            Path dir = Files.createDirectories(temporary.resolve(name));
            Path script = dir.resolve("evidence.sh");
            Files.writeString(script, "set -eu\n" + scripts.getLast() + "\n");
            ProcessBuilder builder = new ProcessBuilder(bash(), "--noprofile", "--norc", script.toAbsolutePath().toString())
                .directory(dir.toFile()).redirectErrorStream(true).redirectOutput(dir.resolve("out.log").toFile());
            builder.environment().putAll(Map.of("DEPLOYOPS_PINNED_BUILD", "1", "CI_JOB_NAME", name,
                "CI_JOB_ID", name.endsWith("api") ? "501" : "502", "CI_PIPELINE_ID", "42", "CI_COMMIT_SHA", commit,
                "DEPLOY_REQUEST_ID", "REQ-42", "CI_JOB_IMAGE", builders.get(name), "CI_JOB_STATUS", "success",
                "CI_PROJECT_DIR", dir.toAbsolutePath().toString().replace('\\', '/')));
            if (name.endsWith("api")) builder.environment().put(BuildEnvironmentPinService.key("REPOSITORY_SHA256", name), "4".repeat(64));
            Process process = builder.start();
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(dir.resolve("out.log"))).isZero();
        }
        runImageScript(false, Map.of("DEPLOYOPS_PINNED_BUILD", "1", "CI_JOB_ID", "503", "DEPLOY_REQUEST_ID", "REQ-42",
            BuildEnvironmentPinService.key("RUNTIME_IMAGE", "build_app_api"), runtime));

        var gitlab = org.mockito.Mockito.mock(GitlabService.class);
        org.mockito.Mockito.when(gitlab.getPipelineJobs("token", null, 22L, 42L)).thenReturn(List.of(
            Map.of("id", 501L, "name", "build_app_api", "status", "success"),
            Map.of("id", 502L, "name", "build_app_web", "status", "success"),
            Map.of("id", 503L, "name", GitlabCiContract.IMAGE_JOB_NAME, "status", "success")));
        for (var entry : Map.of(501L, "build_app_api", 502L, "build_app_web").entrySet())
            org.mockito.Mockito.when(gitlab.downloadJobArtifactFile("token", null, 22L, entry.getKey(), GitlabCiContract.BUILD_ENVIRONMENT_FILE))
                .thenReturn(Files.readString(temporary.resolve(entry.getValue()).resolve(GitlabCiContract.BUILD_ENVIRONMENT_FILE)));
        org.mockito.Mockito.when(gitlab.downloadJobArtifactFile("token", null, 22L, 503L, GitlabCiContract.RUNTIME_ENVIRONMENT_FILE))
            .thenReturn(Files.readString(temporary.resolve(GitlabCiContract.RUNTIME_ENVIRONMENT_FILE)));
        var pinned = project();
        pinned.setApprovedBuildEnvironment(new com.portfolio.deployops.domain.BuildEnvironmentPin(List.of(
            new com.portfolio.deployops.domain.BuildEnvironmentPin.Job("build_app_api", 7L, "a".repeat(64), apiBuilder, 9L, runtime,
                null, null, null, null, 1L, 1L, "b".repeat(64), 1L, BuildConfigurationRevisionService.MAVEN_SETTINGS,
                "5".repeat(64), "4".repeat(64)),
            new com.portfolio.deployops.domain.BuildEnvironmentPin.Job("build_app_web", 8L, "c".repeat(64), webBuilder, 0, null,
                null, null, null, null, 2L, 1L, null, null, null, null, null)), null, "6".repeat(64)));

        var summary = new GitlabPipelineArtifactService(gitlab).verifyBuildEnvironment("token", null, pinned,
            Map.of("id", 42L, "sha", commit), 503L, "REQ-42");
        assertThat(summary).anySatisfy(line -> assertThat(line).contains("build_app_api job #501", apiBuilder))
            .anySatisfy(line -> assertThat(line).contains("build_app_web job #502", webBuilder))
            .anySatisfy(line -> assertThat(line).contains(runtime));
        assertThatThrownBy(() -> new GitlabPipelineArtifactService(gitlab).verifyBuildEnvironment("token", null, pinned,
            Map.of("id", 42L, "sha", commit), 503L, "REQ-43")).hasMessageContaining("DEPLOY_REQUEST_ID");
    }
}
