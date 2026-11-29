package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.deployops.domain.BuildToolType;
import com.portfolio.deployops.domain.PipelineType;
import com.portfolio.deployops.domain.Project;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

/**
 * r17 D10: GitLab Runner 는 before_script+script 를 한 셸에서, after_script 를 <b>다른 셸</b>에서 실행한다.
 * 승인 Node 빌드의 lock 준비 증적이 after_script 의 증적 파일까지 살아 남는지 두 개의 bash 프로세스로 확인한다.
 * 같은 실행으로 빌드 셸에 umask 077 이 남지 않는지도 본다(r17 D11: 정적 파일 0600 → 비root nginx 403).
 */
class GitlabCiNodeBuildJobExecutionTest {

    private static final String IMAGE = "registry.internal:5000/builders/node@sha256:" + "a".repeat(64);
    private static final String REGISTRY = "http://nexus.internal:8081/repository/npm-group/";
    private final GitlabCiTemplateService service = new GitlabCiTemplateService();
    @TempDir Path work;

    private Project project() {
        return Project.builder().id(1L).name("web-front").gitlabProjectId(100L).pipelineType(PipelineType.DOCKER)
            .buildTool(BuildToolType.NPM).buildFilePath("package.json").artifactPath("build_dev")
            .imageRepository("registry.internal:5000/qa/web-front").build();
    }

    private record Run(int exit, String output) { }

    private Run bash(String name, String body, Map<String, String> env) throws Exception {
        Path file = work.resolve(name + ".sh");
        Files.writeString(file, "set -eo pipefail\n" + body + "\n");
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        String bash = windows ? Path.of(System.getenv().getOrDefault("ProgramFiles", "C:/Program Files"), "Git", "bin", "bash.exe").toString() : "/bin/bash";
        Path out = work.resolve(name + ".log");
        ProcessBuilder builder = new ProcessBuilder(bash, "--noprofile", "--norc", file.toAbsolutePath().toString())
            .directory(work.toFile()).redirectErrorStream(true).redirectOutput(out.toFile());
        builder.environment().putAll(env);
        Process process = builder.start();
        assertThat(process.waitFor(Duration.ofSeconds(30).toMillis(), TimeUnit.MILLISECONDS)).isTrue();
        return new Run(process.exitValue(), Files.readString(out));
    }

    @Test
    @SuppressWarnings("unchecked")
    void pinnedNodeLockEvidenceSurvivesIntoAfterScriptEvidenceFile() throws Exception {
        Map<String, Object> doc = new Yaml().load(service.generate(project()));
        Map<String, Object> job = (Map<String, Object>) doc.get("build_app");
        List<String> before = (List<String>) job.get("before_script");
        List<String> script = (List<String>) job.get("script");
        List<String> after = (List<String>) job.get("after_script");

        String projectDir = work.toAbsolutePath().toString().replace('\\', '/');
        byte[] registry = REGISTRY.getBytes(StandardCharsets.UTF_8);
        Map<String, String> env = new HashMap<>();
        env.put("CI_PROJECT_DIR", projectDir);
        env.put("CI_JOB_IMAGE", IMAGE);
        env.put("CI_JOB_NAME", "build_app");
        env.put("CI_JOB_ID", "17");
        env.put("CI_PIPELINE_ID", "13");
        env.put("CI_COMMIT_SHA", "c".repeat(40));
        env.put("DEPLOY_REQUEST_ID", "15");
        env.put("DEPLOYOPS_PINNED_BUILD", "1");
        env.put(BuildEnvironmentPinService.key("BUILD_IMAGE", "build_app"), IMAGE);
        env.put(BuildEnvironmentPinService.key("REPOSITORY_CONFIG", "build_app"), Base64.getEncoder().encodeToString(registry));
        env.put(BuildEnvironmentPinService.key("REPOSITORY_SHA256", "build_app"), DependencyCacheKeyService.sha256(registry));
        env.put(BuildEnvironmentPinService.key("NODE_MANAGER", "build_app"), "yarn");

        // 실제 helper 대신 같은 인자 규약(6번째 인자 = 증적 경로)으로 증적을 쓰는 stub. yarn 은 빌드 산출물을 만든다.
        String stubs = """
            node() { printf 'NODE_LOCK_NORMALIZATION=2\\nNODE_LOCK_ORIGINAL_SHA256=%s\\n' "$(printf o | sha256sum | cut -d ' ' -f 1)" > "$6"; printf yarn; }
            yarn() { case "$1" in run) mkdir -p build_dev && printf ok > build_dev/index.html && umask > "$CI_PROJECT_DIR/build-umask.txt";; esac; }
            """;
        Run build = bash("build", stubs + String.join("\n", before) + "\n" + String.join("\n", script), env);
        assertThat(build.exit()).as(build.output()).isZero();
        assertThat(Files.readString(work.resolve("build-umask.txt")).trim()).isNotEqualTo("0077");

        // after_script: 새 셸 — script 의 export(DEPLOYOPS_NODE_LOCK_EVIDENCE 등)는 보이지 않는다.
        env.put("CI_JOB_STATUS", "success");
        Run evidence = bash("after", String.join("\n", after), env);
        assertThat(evidence.exit()).as(evidence.output()).isZero();
        String recorded = Files.readString(work.resolve(GitlabCiContract.BUILD_ENVIRONMENT_FILE));
        assertThat(recorded).contains("JOB_NAME=build_app", "BUILD_IMAGE=" + IMAGE, "NODE_LOCK_NORMALIZATION=2", "NODE_LOCK_ORIGINAL_SHA256=");
        assertThat(work.resolve(GitlabCiTemplateService.NODE_LOCK_EVIDENCE_FILE)).doesNotExist();
    }

    @Test
    @SuppressWarnings("unchecked")
    void staleLockEvidenceFromEarlierRunIsNotReused() throws Exception {
        Files.writeString(work.resolve(GitlabCiTemplateService.NODE_LOCK_EVIDENCE_FILE), "NODE_LOCK_NORMALIZATION=forged\n");
        Map<String, Object> job = (Map<String, Object>) ((Map<String, Object>) new Yaml().load(service.generate(project()))).get("build_app");
        Map<String, String> env = Map.of("CI_PROJECT_DIR", work.toAbsolutePath().toString().replace('\\', '/'));
        // 고정 빌드가 아니면(레지스트리 파일 없음) 이전 실행이 남긴 증적은 before_script 가 지운다.
        Run build = bash("build", "yarn() { :; }\nnpm() { :; }\n" + String.join("\n", (List<String>) job.get("before_script")), env);
        assertThat(build.exit()).as(build.output()).isZero();
        assertThat(work.resolve(GitlabCiTemplateService.NODE_LOCK_EVIDENCE_FILE)).doesNotExist();
    }
}
