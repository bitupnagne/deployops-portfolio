package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.portfolio.deployops.domain.BuildToolType;
import com.portfolio.deployops.domain.PipelineType;
import com.portfolio.deployops.domain.Project;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

/**
 * 만들어 준 {@code .gitlab-ci.yml} 이 <b>진짜 YAML 인지</b> 확인한다.
 *
 * <p>다른 테스트는 "이 문자열이 들어 있나" 를 본다. 그것만으로는 부족하다 —
 * 프로젝트 이름이나 빌드 명령에 따옴표 하나만 섞여도 문서 전체가 깨질 수 있는데,
 * 문자열 검사로는 통과한다. 우리는 이 파일을 <b>MR 로 저장소에 올린다.</b>
 * 깨진 채로 올라가면 GitLab 이 파이프라인을 거절하고, 처음 쓰는 사람은
 * "권장 예시대로 했는데 안 된다" 는 자리에 다시 서게 된다 — 이 기능이 없애려던 바로 그 자리다.
 *
 * <p>그래서 파서에 실제로 먹여 본다. 값은 사람이 넣는 것이라 무엇이든 들어올 수 있다고 본다.
 */
class GitlabCiTemplateYamlValidityTest {

    private final GitlabCiTemplateService service = new GitlabCiTemplateService();

    private static Project.ProjectBuilder base() {
        return Project.builder()
            .id(1L)
            .name("workhub-server")
            .gitlabProjectId(100L)
            .buildTool(BuildToolType.MAVEN)
            .artifactPath("target/app.jar")
            .imageRepository("203.0.113.136:5000/workhub/workhub-server");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parse(String yaml) {
        return new Yaml().load(yaml);
    }

    @Test
    @SuppressWarnings("unchecked")
    void mavenUsesPreparedImagesAndInternalSettingsWithoutSkippingTests() {
        Map<String, Object> doc = parse(service.generate(base().artifactPath(null).build()));
        Map<String, Object> workflow = (Map<String, Object>) doc.get("workflow");
        List<Map<String, Object>> workflowRules = (List<Map<String, Object>>) workflow.get("rules");
        Map<String, Object> build = (Map<String, Object>) doc.get("build_app");
        Map<String, Object> image = (Map<String, Object>) doc.get("build_and_push_image");
        assertThat(workflowRules).hasSize(2);
        assertThat(workflowRules.get(0)).containsEntry("if", "$CI_PIPELINE_SOURCE == \"api\"")
            .containsEntry("when", "always");
        assertThat(workflowRules.get(1)).containsEntry("when", "never");
        assertThat(build.get("image")).isEqualTo("$DEPLOYOPS_BUILD_IMAGE_BUILD_APP");
        assertThat((Map<String, Object>) build.get("variables")).containsEntry("DEPLOYOPS_BUILD_IMAGE_BUILD_APP", "$MAVEN_BUILD_IMAGE");
        assertThat(image.get("image")).isEqualTo("$DOCKER_BUILD_IMAGE");
        assertThat((List<String>) build.get("script"))
            .containsExactly("mvn -B -ntp --settings \"$MAVEN_SETTINGS_FILE\" clean verify");
        assertThat((List<String>) build.get("before_script"))
            .anySatisfy(command -> assertThat(command).contains("test -f", "MAVEN_SETTINGS_FILE"))
            .anySatisfy(command -> assertThat(command).contains("NEXUS_MAVEN_PASSWORD", "exit 1"))
            .anySatisfy(command -> assertThat(command).contains("command -v java"))
            .anySatisfy(command -> assertThat(command).contains("command -v mvn"))
            .noneSatisfy(command -> assertThat(command).contains("command -v node"))
            .noneSatisfy(command -> assertThat(command).contains("JDK 21"));
        Map<String, Object> artifacts = (Map<String, Object>) build.get("artifacts");
        assertThat(artifacts.get("when")).isEqualTo("always");
        assertThat((List<String>) artifacts.get("paths")).containsExactly("target/*.jar", GitlabCiContract.BUILD_ENVIRONMENT_FILE);
        assertThat((Map<String, Object>) artifacts.get("reports")).containsKey("junit");
        assertThat((List<String>) image.get("script"))
            .anySatisfy(command -> assertThat(command)
                .contains("Dockerfile.release", "--network=none", "--pull=false", "JAR_SHA256", "RUNTIME_BASE_IMAGE"));
    }


    @ParameterizedTest
    @EnumSource(PipelineType.class)
    @DisplayName("세 파이프라인 타입 모두 파싱되는 YAML 을 낸다")
    void everyPipelineTypeProducesParseableYaml(PipelineType pipelineType) {
        String yaml = service.generate(base().pipelineType(pipelineType).build());

        assertThatCode(() -> parse(yaml)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @EnumSource(PipelineType.class)
    @DisplayName("선언한 stage 와 job 이 실제로 맞물린다")
    void jobsReferenceDeclaredStages(PipelineType pipelineType) {
        Map<String, Object> doc = parse(service.generate(base().pipelineType(pipelineType).build()));

        List<String> stages = (List<String>) doc.get("stages");
        assertThat(stages).containsExactly("build", "image");

        // stage 이름이 어긋나면 GitLab 이 통째로 거절한다. 눈으로는 잘 안 보이는 종류의 오타다.
        Map<String, Object> buildJob = (Map<String, Object>) doc.get("build_app");
        Map<String, Object> imageJob = (Map<String, Object>) doc.get("build_and_push_image");
        assertThat(buildJob).isNotNull();
        assertThat(imageJob).isNotNull();
        assertThat(buildJob.get("stage")).isEqualTo("build");
        assertThat(imageJob.get("stage")).isEqualTo("image");

        // 이미지 단계는 빌드 결과를 받아야 한다.
        assertThat((List<String>) imageJob.get("needs")).containsExactly("build_app");
    }

    /*
      사람이 넣는 값이라 무엇이든 들어온다. 따옴표·역슬래시·콜론은
      YAML 에서 전부 의미를 가지므로, 이스케이프가 하나라도 새면 문서가 깨진다.
    */
    @ParameterizedTest
    @ValueSource(strings = {
        "mvn -Dmsg=\"hello world\" package",
        "sh -c 'echo a: b'",
        "build.bat C:\\\\app\\\\out",
        "npm run build -- --env name=\"x\"",
        "echo '#not-a-comment' && make",
    })
    @DisplayName("빌드 명령에 따옴표·역슬래시·콜론이 있어도 문서가 깨지지 않는다")
    void quotingSurvivesAwkwardBuildCommands(String buildCommand) {
        String yaml = service.generate(base().buildCommand(buildCommand).build());

        Map<String, Object> doc = parse(yaml);
        Map<String, Object> buildJob = (Map<String, Object>) doc.get("build_app");
        List<String> script = (List<String>) buildJob.get("script");

        // 깨지지 않는 것만으로는 부족하다 — 넣은 명령이 <그대로> 나와야 한다.
        assertThat(script).containsExactly(buildCommand);
    }

    @Test
    @DisplayName("생성 CI는 폐쇄망 설치기와 같은 공용 Runner 태그를 쓴다")
    void generatedCiUsesOfflineRunnerTag() {
        Map<String, Object> doc = parse(
            service.generate(base().name("결제 API (운영)").build()));

        Map<String, Object> buildJob = (Map<String, Object>) doc.get("build_app");
        List<String> tags = (List<String>) buildJob.get("tags");

        assertThat(tags).hasSize(1);
        assertThat(tags).containsExactly("offline");
    }

    @Test
    @DisplayName("빌드 명령을 안 정한 프로젝트도 YAML 로는 성립한다")
    void unsetBuildCommandStillProducesValidYaml() {
        String yaml = service.generate(base().buildTool(BuildToolType.NONE).build());

        Map<String, Object> doc = parse(yaml);
        Map<String, Object> buildJob = (Map<String, Object>) doc.get("build_app");
        List<String> script = (List<String>) buildJob.get("script");

        // 일부러 실패하는 명령이지만, 파일 자체는 성립해야 그 실패 메시지가 사람에게 보인다.
        assertThat(script).hasSize(1);
        assertThat(script.get(0)).contains("exit 1");
    }

    @Test
    @DisplayName("이미지 단계가 dotenv 로 태그와 지문을 돌려준다")
    void imageJobReportsTagAndDigestBack() {
        Map<String, Object> doc = parse(service.generate(base().build()));

        Map<String, Object> imageJob = (Map<String, Object>) doc.get("build_and_push_image");
        Map<String, Object> artifacts = (Map<String, Object>) imageJob.get("artifacts");
        Map<String, Object> reports = (Map<String, Object>) artifacts.get("reports");

        // 이 경로로 이미지 태그·지문이 배포시스템에 들어온다. 이름이 바뀌면 배포가 이미지를 못 찾는다.
        assertThat(reports.get("dotenv")).isEqualTo("deploy-image.env");
    }

    @Test
    @DisplayName("이미지 태그 패턴은 GitLab 변수 확장 전에 원문이 보존된다")
    void imageTagPatternDisablesGitlabVariableExpansion() {
        Map<String, Object> doc = parse(service.generate(base()
            .imageTagPattern("release-${commitSha}-${pipelineId}")
            .build()));

        Map<String, Object> variables = (Map<String, Object>) doc.get("variables");
        Map<String, Object> pattern = (Map<String, Object>) variables.get("DEPLOY_IMAGE_TAG_PATTERN");
        assertThat(pattern.get("value")).isEqualTo("release-${commitSha}-${pipelineId}");
        assertThat(pattern.get("expand")).isEqualTo(false);
    }
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("Gradle job은 modules-2만 캐시하고 보호 ref만 캐시를 저장한다")
    void gradleJobCachesOnlyModuleCacheAndPushesOnlyFromProtectedRefs() {
        Map<String, Object> doc = parse(service.generate(base().buildTool(BuildToolType.GRADLE)
            .buildCommand("gradle --no-daemon war").artifactPath("**/build/libs/*.war").build()));
        Map<String, Object> build = (Map<String, Object>) doc.get("build_app");
        Map<String, Object> cache = (Map<String, Object>) build.get("cache");
        assertThat(cache.get("key")).isEqualTo("deploy-deps-gradle-build_app-v1-g$DEPENDENCY_CACHE_GENERATION");
        assertThat((List<String>) cache.get("paths")).containsExactly(".gradle-home/caches/modules-2/");
        assertThat(cache.get("policy")).isEqualTo("$DEPENDENCY_CACHE_POLICY");
        assertThat(cache.get("when")).isEqualTo("on_success");
        Map<String, Object> variables = (Map<String, Object>) build.get("variables");
        assertThat(variables).containsEntry("DEPENDENCY_CACHE_POLICY", "pull")
            .containsEntry("DEPENDENCY_CACHE_GENERATION", "0")
            // 프로젝트 CI 변수 GRADLE_USER_HOME 이 덮어쓰지 못하게 job 셸에서 export 한다.
            .doesNotContainKey("GRADLE_USER_HOME");
        assertThat((List<String>) build.get("before_script"))
            .contains("export GRADLE_USER_HOME=\"$CI_PROJECT_DIR/.gradle-home\"")
            .anyMatch(command -> command.contains("DEPLOYOPS_REPOSITORY_SHA256_BUILD_APP") && command.contains("GRADLE_INIT_SCRIPT_FILE"));

        List<Map<String, Object>> rules = (List<Map<String, Object>>) build.get("rules");
        assertThat(rules).hasSize(2);
        assertThat(rules.get(0)).containsEntry("if", "$CI_COMMIT_REF_PROTECTED == \"true\"");
        assertThat((Map<String, Object>) rules.get(0).get("variables")).containsEntry("DEPENDENCY_CACHE_POLICY", "pull-push");
        assertThat(rules.get(1)).doesNotContainKey("if").containsEntry("when", "on_success");
        assertThat((Map<String, Object>) rules.get(1).get("variables")).containsEntry("DEPENDENCY_CACHE_POLICY", "pull");

        List<String> before = (List<String>) build.get("before_script");
        int init = indexOf(before, "init.d/deploy-nexus.gradle");
        int key = indexOf(before, ".deploy-cache-key");
        assertThat(init).isNotNegative();
        assertThat(key).isGreaterThan(init);
        assertThat(before.get(key)).contains("GRADLE_INIT_SCRIPT_FILE", "CI_JOB_IMAGE", "CI_COMMIT_REF_PROTECTED", "rm -rf");
        assertThat((List<String>) build.get("after_script"))
            .anySatisfy(command -> assertThat(command).contains("*.lock", "gc.properties", "init.d"));

        Map<String, Object> artifacts = (Map<String, Object>) build.get("artifacts");
        assertThat((List<String>) artifacts.get("paths")).containsExactly("**/build/libs/*.war", GitlabCiContract.BUILD_ENVIRONMENT_FILE);
        assertThat((List<String>) artifacts.get("exclude")).containsExactly(".gradle-home/**", ".m2/**");
        // 캐시 대상에 init script·자격증명·wrapper 배포본이 들어가지 않는다.
        assertThat(String.valueOf(cache)).doesNotContain("init.d", "wrapper", "credentials", "gradle.properties");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("Maven job은 작업 폴더의 로컬 저장소를 캐시하고 사용자 MAVEN_OPTS를 보존한다")
    void mavenJobUsesProjectLocalRepositoryCache() {
        Map<String, Object> doc = parse(service.generate(base().artifactPath(null).build()));
        Map<String, Object> build = (Map<String, Object>) doc.get("build_app");
        Map<String, Object> cache = (Map<String, Object>) build.get("cache");
        assertThat(cache.get("key")).isEqualTo("deploy-deps-maven-build_app-v1-g$DEPENDENCY_CACHE_GENERATION");
        assertThat((List<String>) cache.get("paths")).containsExactly(".m2/repository/");
        assertThat(cache.get("policy")).isEqualTo("$DEPENDENCY_CACHE_POLICY");
        List<String> before = (List<String>) build.get("before_script");
        assertThat(before).anySatisfy(command -> assertThat(command)
            .contains("export MAVEN_OPTS=", "${MAVEN_OPTS:+$MAVEN_OPTS }", "-Dmaven.repo.local=$CI_PROJECT_DIR/.m2/repository", "*[[:space:]]*)"));
        assertThat(before.get(indexOf(before, ".deploy-cache-key"))).contains("MAVEN_SETTINGS_FILE");
        assertThat((List<String>) build.get("after_script"))
            .anySatisfy(command -> assertThat(command).contains(".lastUpdated", ".locks"));
        assertThat((List<String>) ((Map<String, Object>) build.get("artifacts")).get("exclude"))
            .containsExactly(".gradle-home/**", ".m2/**");
        // 기존 Maven 명령은 그대로 둔다.
        assertThat((List<String>) build.get("script"))
            .containsExactly("mvn -B -ntp --settings \"$MAVEN_SETTINGS_FILE\" clean verify");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("Node는 보호 ref에서만 다운로드 캐시를 저장하며 node_modules는 보관하지 않는다")
    void nodeCachesOnlyPackageDownloads() {
        Map<String, Object> doc = parse(service.generate(base().buildTool(BuildToolType.NPM)
            .buildCommand("npm ci && npm run build").artifactPath("dist").build()));
        Map<String, Object> build = (Map<String, Object>) doc.get("build_app");
        assertThat(build).containsKey("rules");
        // Node 는 의존성 캐시 정리가 없고 after_script 에는 승인 빌드 환경 증적 한 줄만 있다.
        assertThat((List<String>) build.get("after_script")).singleElement().asString().contains(GitlabCiContract.BUILD_ENVIRONMENT_FILE);
        Map<String, Object> cache = (Map<String, Object>) build.get("cache");
        assertThat(cache).containsEntry("key", "$DEPLOYOPS_NODE_CACHE_BUILD_APP")
            .containsEntry("policy", "$DEPENDENCY_CACHE_POLICY")
            .containsEntry("paths", List.of(".npm/", ".yarn-download-cache/"));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("WAR 실행 설정이 있으면 이미지 job이 runtime digest 위에 WAR 한 개만 담는 Dockerfile을 만든다")
    void warRuntimeProfileBuildsAppImageFromPinnedTomcatRuntime() {
        Map<String, Object> doc = parse(service.generate(base().buildTool(BuildToolType.GRADLE)
            .buildCommand("gradle --no-daemon war").artifactPath("build/libs/*.war")
            .warRuntimeProfile("{\"contextPath\":\"/shop\",\"httpPort\":9090,\"jvmOptions\":[\"-Xmx512m\"],"
                + "\"writableDirectories\":[\"/data/app/logs\"],\"vendorReadOnlyPaths\":[\"/opt/vendor\"],"
                + "\"nativeLibraryPaths\":[\"/opt/vendor/lib\"]}").build()));
        Map<String, Object> image = (Map<String, Object>) doc.get("build_and_push_image");
        List<String> script = (List<String>) image.get("script");
        String war = script.stream().filter(c -> c.contains("Dockerfile.deploy-war")).findFirst().orElseThrow();
        assertThat(war).contains("RUNTIME_BASE_IMAGE", "@sha256:[0-9a-f]{64}", "set -- build/libs/*.war",
                "test \"$#\" -eq 1", "WAR_SHA256", "--network=none", "--pull=false",
                "FROM ${RUNTIME_BASE_IMAGE}", "/usr/local/tomcat/webapps/shop.war", "DEPLOY_HTTP_PORT=9090",
                "-Djava.library.path=/opt/vendor/lib", "LD_LIBRARY_PATH", "/data/app/logs")
            .doesNotContain("-f \"$DOCKERFILE_PATH\"");
        assertThat(script).noneSatisfy(c -> assertThat(c).contains("Dockerfile.release"));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("WAR 실행 설정이 없으면 기존 Dockerfile 빌드를 그대로 쓴다")
    void withoutWarRuntimeProfileKeepsRepositoryDockerfileBuild() {
        Map<String, Object> doc = parse(service.generate(base().buildTool(BuildToolType.GRADLE)
            .buildCommand("gradle war").artifactPath("build/libs/*.war").build()));
        List<String> script = (List<String>) ((Map<String, Object>) doc.get("build_and_push_image")).get("script");
        assertThat(script).noneSatisfy(c -> assertThat(c).contains("Dockerfile.deploy-war"))
            .anySatisfy(c -> assertThat(c).contains("-f \"$DOCKERFILE_PATH\""));
    }

    @ParameterizedTest
    @EnumSource(value = BuildToolType.class, names = {"MAVEN", "GRADLE", "NPM", "NONE"})
    @SuppressWarnings("unchecked")
    @DisplayName("고정 빌드는 빌드 job·이미지 job 이 실제 사용 환경 증적을 artifact 로 남긴다(비고정 빌드는 파일을 만들지 않는다)")
    void pinnedBuildsLeaveEnvironmentEvidenceInBothJobs(BuildToolType tool) {
        var project = base().buildTool(tool).artifactPath(tool == BuildToolType.NONE ? null : "out/app.jar");
        if (tool == BuildToolType.NPM) project.buildFilePath("package.json");
        if (tool == BuildToolType.NONE) project.buildCommand("make");
        Map<String, Object> doc = parse(service.generate(project.build()));
        Map<String, Object> build = (Map<String, Object>) doc.get("build_app");
        // 증적은 빌드 명령과 다른 셸(after_script)의 마지막 줄에서, 성공한 job 만 쓴다.
        List<String> after = (List<String>) build.get("after_script");
        assertThat(after.getLast()).startsWith("if [ \"${DEPLOYOPS_PINNED_BUILD:-}\" = 1 ] && [ \"${CI_JOB_STATUS:-}\" = success ]; then")
            .contains("JOB_NAME=%s", "CI_JOB_IMAGE", "DEPLOY_REQUEST_ID", "$CI_PROJECT_DIR/" + GitlabCiContract.BUILD_ENVIRONMENT_FILE)
            .doesNotContain("PASSWORD", "REPOSITORY_CONFIG");
        assertThat(after.getLast()).contains(tool == BuildToolType.NONE ? "\"-\"" : "DEPLOYOPS_REPOSITORY_SHA256_BUILD_APP");
        assertThat(((List<String>) build.get("script")).toString()).doesNotContain(GitlabCiContract.BUILD_ENVIRONMENT_FILE);
        assertThat(((List<String>) build.get("before_script")).getFirst()).contains("CI_JOB_IMAGE", "@sha256:",
            "rm -f \"$CI_PROJECT_DIR/" + GitlabCiContract.BUILD_ENVIRONMENT_FILE);
        assertThat((List<String>) ((Map<String, Object>) build.get("artifacts")).get("paths"))
            .contains(GitlabCiContract.BUILD_ENVIRONMENT_FILE);
        Map<String, Object> image = (Map<String, Object>) doc.get("build_and_push_image");
        List<String> imageScript = (List<String>) image.get("script");
        int runtime = indexOf(imageScript, "export RUNTIME_BASE_IMAGE");
        assertThat(imageScript.get(runtime + 1)).contains(GitlabCiContract.RUNTIME_ENVIRONMENT_FILE, "CI_JOB_ID");
        int layers = indexOf(imageScript, "RootFS.Layers");
        int evidence = indexOf(imageScript, ">> \"$CI_PROJECT_DIR/" + GitlabCiContract.RUNTIME_ENVIRONMENT_FILE);
        assertThat(layers).isGreaterThan(indexOf(imageScript, "docker build"));
        assertThat(evidence).isEqualTo(layers + 1);
        assertThat(imageScript.get(evidence)).contains("${RUNTIME_BASE_IMAGE:--}");
        assertThat(indexOf(imageScript, "docker push")).isGreaterThan(evidence);
        assertThat((List<String>) ((Map<String, Object>) image.get("artifacts")).get("paths"))
            .contains(GitlabCiContract.ARTIFACT_FILE, GitlabCiContract.RUNTIME_ENVIRONMENT_FILE);
    }

    private static int indexOf(List<String> commands, String needle) {
        for (int i = 0; i < commands.size(); i++) if (commands.get(i).contains(needle)) return i;
        return -1;
    }

    @Test
    @SuppressWarnings("unchecked")
    void sharedOciCacheRestoresOnlyInAPinnedProtectedPipelineAndIsOptionalForBuild() {
        Map<String, Object> doc = parse(service.generate(base().buildTool(BuildToolType.GRADLE)
            .buildCommand("gradle bootJar").artifactPath("build/libs/app.jar").build()));
        Map<String, Object> restore = (Map<String, Object>) doc.get("restore_cache_build_app");
        assertThat(restore).containsEntry("stage", ".pre").containsEntry("image", "$DOCKER_BUILD_IMAGE")
            .containsEntry("allow_failure", true);
        var rules = (List<Map<String, Object>>) restore.get("rules");
        assertThat(rules.getFirst().get("if").toString()).contains("$CI_COMMIT_REF_PROTECTED", "$DEPLOYOPS_PINNED_BUILD",
            "$DEPLOYOPS_OCI_CACHE_IMAGE_BUILD_APP");
        assertThat(restore.get("script").toString()).contains("docker pull", "docker create --pull never", "docker cp", "DEPLOYOPS_OCI_CACHE_NONCE");
        assertThat(restore.get("artifacts").toString()).contains(".deployops-oci/build_app/");

        Map<String, Object> build = (Map<String, Object>) doc.get("build_app");
        assertThat(build.get("needs")).isEqualTo(List.of(Map.of("job", "restore_cache_build_app", "optional", true, "artifacts", true)));
        var scripts = (List<String>) build.get("before_script");
        assertThat(indexOf(scripts, "files-2.1")).isGreaterThan(indexOf(scripts, ".deploy-cache-key"));
        assertThat(scripts.get(indexOf(scripts, "files-2.1"))).contains("DEPLOYOPS_OCI_CACHE_NONCE", "sha1sum", "Nexus");
    }
}
