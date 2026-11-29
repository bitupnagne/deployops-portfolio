package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.deployops.domain.BuildToolType;
import com.portfolio.deployops.domain.PipelineType;
import com.portfolio.deployops.domain.Project;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

/**
 * 생성한 이미지 job 을 docker stub 과 함께 실제 셸로 실행한다.
 * 문자열 검사만으로는 {@code if ["..."} 처럼 공백 하나 빠진 조건이 조용히 else 로 빠지는 것을 못 잡는다.
 */
class GitlabCiImageJobExecutionTest {

    private static final String DIGEST = "registry.internal:5000/rt/tomcat@sha256:" + "d".repeat(64);
    private final GitlabCiTemplateService service = new GitlabCiTemplateService();
    @TempDir Path work;

    private Project.ProjectBuilder base() {
        return Project.builder().id(1L).name("app").gitlabProjectId(100L).pipelineType(PipelineType.DOCKER)
            .buildTool(BuildToolType.MAVEN).imageRepository("registry.internal:5000/qa/app");
    }

    private record Run(int exit, String output, String dockerCalls) { }

    private Run run(Project project, Map<String, String> env, String dockerBuildExit) throws Exception {
        return run(project, env, dockerBuildExit, null);
    }

    @SuppressWarnings("unchecked")
    private Run run(Project project, Map<String, String> env, String dockerBuildExit, String customStub) throws Exception {
        Map<String, Object> doc = new Yaml().load(service.generate(project));
        Map<String, Object> variables = (Map<String, Object>) doc.get("variables");
        List<String> script = (List<String>) ((Map<String, Object>) doc.get("build_and_push_image")).get("script");
        String stub = customStub != null ? customStub : """
            docker() {
              printf '%s\\n' "$*" >> docker-calls.log
              case "$1" in
                login) cat >/dev/null ;;
                build) for a in "$@"; do case "$a" in */Dockerfile.deploy-war) cp "$a" generated.Dockerfile ;; esac; done
                       return BUILD_EXIT ;;
                push) : ;;
                inspect) printf '%s\\n' 'registry.internal:5000/qa/app@sha256:EEE' ;;
              esac
            }
            """.replace("BUILD_EXIT", dockerBuildExit).replace("EEE", "e".repeat(64));
        Path file = work.resolve("image-job.sh");
        // GitLab Runner bash 와 같은 엄격 모드
        Files.writeString(file, "set -eo pipefail\n" + stub + String.join("\n", script) + "\n");
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        String bash = windows ? Path.of(System.getenv().getOrDefault("ProgramFiles", "C:/Program Files"), "Git", "bin", "bash.exe").toString() : "/bin/bash";
        Path out = work.resolve("out.log");
        ProcessBuilder builder = new ProcessBuilder(bash, "--noprofile", "--norc", file.toAbsolutePath().toString())
            .directory(work.toFile()).redirectErrorStream(true).redirectOutput(out.toFile());
        Map<String, String> all = new HashMap<>(Map.of("CI_COMMIT_REF_SLUG", "main", "CI_COMMIT_SHORT_SHA", "cccccccc",
            "CI_COMMIT_SHA", "c".repeat(40), "CI_PIPELINE_ID", "42", "NEXUS_REGISTRY_USER", "u", "NEXUS_REGISTRY_PASSWORD", "p"));
        all.put("IMAGE_REPOSITORY", String.valueOf(variables.get("IMAGE_REPOSITORY")));
        all.put("DOCKERFILE_PATH", String.valueOf(variables.get("DOCKERFILE_PATH")));
        all.put("DOCKER_CONTEXT_PATH", String.valueOf(variables.get("DOCKER_CONTEXT_PATH")));
        all.put("DEPLOY_IMAGE_TAG_PATTERN", "${branch}-${shortSha}");
        all.putAll(env);
        builder.environment().putAll(all);
        Process process = builder.start();
        assertThat(process.waitFor(Duration.ofSeconds(30).toMillis(), TimeUnit.MILLISECONDS)).isTrue();
        Path calls = work.resolve("docker-calls.log");
        return new Run(process.exitValue(), Files.readString(out), Files.exists(calls) ? Files.readString(calls) : "");
    }

    @Test
    void releaseDockerfileWithoutRuntimeDigestStopsBeforeBuild() throws Exception {
        Run run = run(base().dockerfilePath("Dockerfile.release").build(), Map.of(), "0");
        assertThat(run.exit()).isEqualTo(1);
        assertThat(run.output()).contains("RUNTIME_BASE_IMAGE에 준비된 내부 런타임 digest를 지정하세요")
            .doesNotContain("not found");
        assertThat(run.dockerCalls()).doesNotContain("build");
    }

    @Test
    void releaseDockerfileBuildsWithVerifiedSingleJarHash() throws Exception {
        Files.createDirectories(work.resolve("target"));
        Files.writeString(work.resolve("target/app.jar"), "jar");
        Run run = run(base().dockerfilePath("Dockerfile.release").build(), Map.of("RUNTIME_BASE_IMAGE", DIGEST), "0");
        assertThat(run.exit()).as(run.output()).isZero();
        assertThat(run.dockerCalls()).contains("build --network=none --pull=false --build-arg RUNTIME_BASE_IMAGE=" + DIGEST,
            "--build-arg JAR_SHA256=" + DependencyCacheKeyService.sha256("jar".getBytes()), "-f Dockerfile.release");
    }

    @Test
    void ordinaryDockerfileBuildsWithoutReleaseChecks() throws Exception {
        Run run = run(base().build(), Map.of(), "0");
        assertThat(run.exit()).as(run.output()).isZero();
        assertThat(run.dockerCalls()).contains("build --network=none --pull=false -f Dockerfile").doesNotContain("JAR_SHA256");
    }

    @Test
    void pinnedRuntimeBaseMissingFromDaemonIsPulledByDigestBeforeLayerCheck() throws Exception {
        // r17 D7: BuildKit 은 FROM 이미지를 daemon 이미지 목록에 남기지 않아 layer 검사가 "확인할 수 없습니다"로 실패했다.
        Files.createDirectories(work.resolve("target"));
        Files.writeString(work.resolve("target/app.jar"), "jar");
        String layers = "[\\\"sha256:" + "1".repeat(64) + "\\\"]";
        String stub = """
            docker() {
              printf '%s\\n' "$*" >> docker-calls.log
              case "$1 $2" in
                "image inspect")
                  for a in "$@"; do last="$a"; done
                  case "$last" in
                    *rt/tomcat@sha256:*) [ -f pulled ] || return 1; printf '%s\\n' 'LAYERS' ;;
                    *) printf '%s\\n' 'LAYERS' ;;
                  esac ;;
                "pull -q") : > pulled ;;
                "login "*) cat >/dev/null ;;
                *) case "$1" in inspect) printf '%s\\n' 'registry.internal:5000/qa/app@sha256:EEE' ;; esac ;;
              esac
            }
            """.replace("LAYERS", layers.replace("\\\"", "\"")).replace("EEE", "e".repeat(64));
        Run run = run(base().dockerfilePath("Dockerfile.release").build(),
            Map.of("RUNTIME_BASE_IMAGE", DIGEST, "DEPLOYOPS_PINNED_BUILD", "1", BuildEnvironmentPinService.key("RUNTIME_IMAGE", "build_app"), DIGEST,
            "CI_PROJECT_DIR", work.toAbsolutePath().toString().replace('\\', '/')), "0", stub);
        assertThat(run.exit()).as(run.output()).isZero();
        assertThat(run.dockerCalls()).contains("pull -q " + DIGEST).doesNotContain("실행 이미지 layer 를 확인할 수 없습니다");
        assertThat(run.dockerCalls().indexOf("pull -q " + DIGEST)).isLessThan(run.dockerCalls().indexOf("push"));
    }

    @Test
    void pinnedRuntimeBaseThatCannotBePulledFailsWithAClearMessage() throws Exception {
        Files.createDirectories(work.resolve("target"));
        Files.writeString(work.resolve("target/app.jar"), "jar");
        String stub = """
            docker() {
              printf '%s\\n' "$*" >> docker-calls.log
              case "$1 $2" in
                "image inspect") return 1 ;;
                "pull -q") return 1 ;;
                "login "*) cat >/dev/null ;;
              esac
            }
            """;
        Run run = run(base().dockerfilePath("Dockerfile.release").build(),
            Map.of("RUNTIME_BASE_IMAGE", DIGEST, "DEPLOYOPS_PINNED_BUILD", "1", BuildEnvironmentPinService.key("RUNTIME_IMAGE", "build_app"), DIGEST,
            "CI_PROJECT_DIR", work.toAbsolutePath().toString().replace('\\', '/')), "0", stub);
        assertThat(run.exit()).isEqualTo(1);
        assertThat(run.output()).contains("승인된 실행 이미지를 내부 registry 에서 받지 못했습니다");
        assertThat(run.dockerCalls()).doesNotContain("push");
    }

    private Project war() {
        return base().buildTool(BuildToolType.GRADLE).buildCommand("gradle war").artifactPath("build/libs/*.war")
            .warRuntimeProfile("{\"contextPath\":\"/\",\"writableDirectories\":[\"/data/app/logs\"]}").build();
    }

    @Test
    void warProfileBuildsGeneratedDockerfileFromPinnedRuntime() throws Exception {
        Files.createDirectories(work.resolve("build/libs"));
        Files.writeString(work.resolve("build/libs/app.war"), "war");
        Run run = run(war(), Map.of("RUNTIME_BASE_IMAGE", DIGEST), "0");
        assertThat(run.exit()).as(run.output()).isZero();
        assertThat(run.dockerCalls()).contains("--build-arg RUNTIME_BASE_IMAGE=" + DIGEST,
            "--build-arg WAR_SHA256=" + DependencyCacheKeyService.sha256("war".getBytes()), "push registry.internal:5000/qa/app:main-cccccccc");
        assertThat(Files.readString(work.resolve("generated.Dockerfile")))
            .contains("FROM ${RUNTIME_BASE_IMAGE}", "COPY --chown=0:0 app.war /usr/local/tomcat/webapps/ROOT.war");
    }

    @Test
    void warProfileRequiresExplicitArtifactPathInsteadOfGuessingGradleDefault() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.generate(base().warRuntimeProfile("{}").build()))
            .hasMessageContaining("산출물 경로(.war)를 직접 입력");
        assertThat(service.generate(base().artifactPath("target/*.war").warRuntimeProfile("{}").build()))
            .contains("set -- target/*.war");
    }

    @Test
    void warProfileStopsWhenWarMissingOrBuildFails() throws Exception {
        Run missing = run(war(), Map.of("RUNTIME_BASE_IMAGE", DIGEST), "0");
        assertThat(missing.exit()).isEqualTo(1);
        assertThat(missing.output()).contains("WAR 산출물은 정확히 하나여야 합니다");

        Files.createDirectories(work.resolve("build/libs"));
        Files.writeString(work.resolve("build/libs/app.war"), "war");
        Files.deleteIfExists(work.resolve("docker-calls.log"));
        Run failed = run(war(), Map.of("RUNTIME_BASE_IMAGE", DIGEST), "23");
        assertThat(failed.exit()).isEqualTo(1);
        assertThat(failed.output()).contains("WAR 앱 이미지 생성에 실패했습니다");
        assertThat(failed.dockerCalls()).contains("build").doesNotContain("push");

        Run noDigest = run(war(), Map.of("RUNTIME_BASE_IMAGE", "tomcat:9"), "0");
        assertThat(noDigest.exit()).isEqualTo(1);
        assertThat(noDigest.output()).contains("Tomcat runtime 이미지(@sha256)");
    }
}
