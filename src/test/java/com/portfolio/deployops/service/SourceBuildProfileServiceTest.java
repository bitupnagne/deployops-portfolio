package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;

import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.ServerType;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class SourceBuildProfileServiceTest {
    private final SourceBuildProfileService service = new SourceBuildProfileService();
    private static final String BOOT = "<project><parent><artifactId>spring-boot-starter-parent</artifactId></parent><properties><java.version>8</java.version></properties></project>";

    @Test void mavenBootPreservesEvidenceAndRunsTestsWithoutInventingRuntimeVersion() {
        var result = service.inspect(Map.of("pom.xml", BOOT), null, null);
        assertThat(result).containsEntry("sourceType", "MAVEN_BOOT").containsEntry("selectionRequired", false);
        assertThat(settings(result)).containsEntry("buildCommand", "mvn -B -ntp --settings \"$MAVEN_SETTINGS_FILE\" clean verify -DskipTests");
        assertThat(result.get("evidence").toString()).contains("Java=8");
        assertThat((String) result.get("generatedDockerfile")).contains("ARG RUNTIME_BASE_IMAGE", "USER 10001:10001")
            .doesNotContain("temurin", "21", "skipTests");
    }

    @Test void ordinaryPomAndCommentOnlyBootDoNotPretendToBeSpringBoot() {
        for (String pom : new String[]{"<project/>", "<project><!-- <artifactId>spring-boot-starter-web</artifactId> --></project>"}) {
            var result = service.inspect(Map.of("pom.xml", pom), null, null);
            assertThat(result).containsEntry("selectionRequired", true).containsEntry("sourceType", "UNKNOWN");
            assertThat(result).doesNotContainKey("generatedDockerfile");
        }
    }

    @Test void gradleBootIsDeclarativeOnlyAndDefaultCommandSkipsTests() {
        var result = service.inspect(Map.of("build.gradle.kts", "plugins { id(\"org.springframework.boot\") version \"3.5.0\" }"), null, null);
        assertThat(result).containsEntry("sourceType", "GRADLE_BOOT");
        assertThat(settings(result)).containsEntry("buildCommand", "gradle --no-daemon clean bootJar -x test");
        assertThat(result.get("warnings").toString()).contains("실행하지 않았습니다", "JDK");
    }

    @Test void warDoesNotAssumeTomcat10OrUnwritableNonrootTomcat() {
        var result = service.inspect(Map.of("pom.xml", "<project><packaging>war</packaging></project>"), null, null);
        assertThat(result).containsEntry("sourceType", "WAR_TOMCAT");
        assertThat((String) result.get("generatedDockerfile")).contains("ROOT.war", "catalina.sh")
            .doesNotContain("tomcat:10", "USER 10001");
        assertThat(result.get("warnings").toString()).contains("javax/jakarta", "Java", "상용 WAS");
    }

    @Test void gradleWarKeepsGradleArtifactAndCommand() {
        var result = service.inspect(Map.of("build.gradle", "plugins { id 'war' }"), null, null);
        assertThat(result).containsEntry("sourceType", "WAR_TOMCAT");
        assertThat(settings(result)).containsEntry("artifactPath", "build/libs/*.war").containsEntry("buildTool", "GRADLE");
    }

    @Test void reactStaticAndPlainStaticWarnAboutActualOutput() {
        var react = service.inspect(Map.of("package.json", "{\"dependencies\":{\"react\":\"19\"},\"scripts\":{\"build\":\"vite build\"}}"), null, null);
        assertThat(react).containsEntry("sourceType", "REACT_STATIC");
        assertThat(settings(react)).containsEntry("artifactPath", "dist");
        assertThat(settings(react).get("buildCommand")).asString().contains("npm ci && npm run build", "DEPLOYOPS_NODE_MANAGER");
        assertThat(react.get("warnings").toString()).contains("SSR");
        var plain = service.inspect(Map.of("index.html", "<html></html>"), null, null);
        assertThat(plain).containsEntry("sourceType", "STATIC");
        assertThat(plain.get("warnings").toString()).contains("dist 디렉터리는 예시");
    }

    @Test void vueWithYarnAndLocalBuildUsesTheApprovedManagerInCi() {
        var files = Map.of("ui/package.json", """
            {"packageManager":"yarn@1.22.22","dependencies":{"vue":"3"},"scripts":{"build:local":"vite build"}}
            """);
        var result = service.inspect(files, Project.builder().dockerContextPath("ui").build(), null);
        assertThat(result).containsEntry("sourceType", "VUE_STATIC");
        assertThat(settings(result)).containsEntry("buildTool", "NPM").containsEntry("artifactPath", "ui/dist");
        assertThat(settings(result).get("buildCommand")).asString()
            .contains("\"$DEPLOYOPS_NODE_MANAGER\" run build:local", "cd 'ui/' && yarn install --frozen-lockfile");
    }

    @Test void plainJavaProcBuildsExecutableJarInsideTheDockerContext() {
        var files = Map.of("proc/src/test/Main.java", "package test; public class Main { public static void main(String[] args) {} }");
        var result = service.inspect(files, Project.builder().dockerContextPath("proc").build(), null);
        assertThat(result).containsEntry("sourceType", "JAVA_PROC");
        assertThat(settings(result)).containsEntry("buildTool", "NONE").containsEntry("artifactPath", "proc/.deploy-java/app.jar");
        assertThat(settings(result).get("buildCommand")).asString().contains("javac", "jar cfe 'proc/.deploy-java/app.jar' 'test.Main'");
        assertThat((String) result.get("generatedDockerfile"))
            .contains("COPY --chown=10001:10001 .deploy-java/app.jar /app/app.jar", "USER 10001:10001");
    }

    @Test void procRequiresExecutableJarAndDoesNotClaimArbitraryMainWorks() {
        var result = service.inspect(Map.of("pom.xml", "<project><configuration><mainClass>qa.Main</mainClass></configuration></project>"), null, null);
        assertThat(result).containsEntry("sourceType", "JAVA_PROC");
        assertThat(result.get("warnings").toString()).contains("실행 가능한 JAR", "Main-Class", "런타임 의존성");
    }

    @Test void multipleEntryPointsNeedExplicitChoiceAndDraftDoesNotChangeProject() {
        var project = Project.builder().buildCommand("keep-this").artifactPath("keep.jar").build();
        var files = Map.of("api/pom.xml", BOOT, "ui/package.json", "{\"dependencies\":{\"react\":\"19\"}}");
        assertThat(service.inspect(files, project, null)).containsEntry("selectionRequired", true).containsEntry("recognition", "AMBIGUOUS");
        var selected = service.inspect(files, project, "MAVEN_BOOT");
        assertThat(selected).containsEntry("selectionRequired", false).containsEntry("recognition", "SELECTED");
        assertThat(settings(selected).get("buildCommand")).asString().contains("-f 'api/pom.xml'", "clean verify -DskipTests");
        assertThat(project.getBuildCommand()).isEqualTo("keep-this");
        assertThat(project.getArtifactPath()).isEqualTo("keep.jar");
    }

    @Test void selectedComponentContextIgnoresOtherManifest() {
        var project = Project.builder().dockerContextPath("ui").build();
        var result = service.inspect(Map.of("pom.xml", BOOT, "ui/package.json", "{\"dependencies\":{\"react\":\"19\"}}"), project, null);
        assertThat(result).containsEntry("sourceType", "REACT_STATIC").containsEntry("selectionRequired", false);
        assertThat(settings(result)).containsEntry("artifactPath", "ui/dist");
        assertThat((String) result.get("generatedDockerfile")).contains("COPY dist/ /dist/");
    }

    @Test void webContainerUsesTheConfiguredRuntimePortAndDistDirectory() {
        var component = DeployComponent.builder().role(ServerType.WEB).artifactType(ArtifactType.CONTAINER)
            .containerPorts("18080:8081").healthCheckPort(18080).artifactPath("ui/release/").build();
        var project = Project.builder().dockerContextPath("ui").components(List.of(component)).build();
        var result = service.inspect(Map.of("ui/package.json", "{\"dependencies\":{\"react\":\"19\"}}"), project, null);
        assertThat((String) result.get("generatedDockerfile"))
            .contains("USER 101:101", "listen 8081", "try_files $uri $uri/ /index.html",
                "root /usr/share/nginx/html", "COPY release/ /usr/share/nginx/html/", "EXPOSE 8081",
                "HEALTHCHECK", "http://127.0.0.1:8081/")
            .doesNotContain("listen 18080", "/dist/", "127.0.0.1:18080");
        // r18 N3: SPA 대체 때문에 없는 경로도 200 이므로, 항상 200 "ok" 인 고정 상태 확인 경로를 둔다.
        String dockerfile = (String) result.get("generatedDockerfile");
        assertThat(dockerfile)
            .contains("location = /healthz { access_log off; default_type text/plain; return 200 \"ok\"; }",
                "wget -q -O /dev/null http://127.0.0.1:8081/healthz || curl -fsS -o /dev/null http://127.0.0.1:8081/healthz || exit 1");
        assertThat(dockerfile.indexOf("location = /healthz")).isLessThan(dockerfile.indexOf("location / { try_files"));
        assertThat(DeployComponentService.WEB_CONTAINER_HEALTH_PATH).isEqualTo("/healthz");
        assertThat(settings(result)).containsEntry("pipelineType", "DOCKER");
    }

    @Test void webContainerDraftMakesStaticFilesReadableByNonRootNginx() {
        // r17 D11: CI umask 077 로 0600 이 된 산출물도 비root nginx 가 읽게 USER 101 전에 권한을 연다(BuildKit 불필요).
        var component = DeployComponent.builder().role(ServerType.WEB).artifactType(ArtifactType.CONTAINER)
            .containerPorts("18080:8081").healthCheckPort(18080).artifactPath("build_dev").build();
        var project = Project.builder().components(List.of(component)).build();
        String dockerfile = (String) service.inspect(Map.of("package.json", "{\"dependencies\":{\"react\":\"19\"}}"), project, null)
            .get("generatedDockerfile");
        int copy = dockerfile.indexOf("COPY build_dev/ /usr/share/nginx/html/");
        int chmod = dockerfile.indexOf("RUN chmod -R a+rX /usr/share/nginx/html");
        int user = dockerfile.indexOf("USER 101:101");
        assertThat(copy).isPositive();
        assertThat(chmod).isGreaterThan(copy).isLessThan(user);
        assertThat(dockerfile).doesNotContain("--chmod", "--mount");
    }

    @Test void webContainerWithoutUnitArtifactPathInheritsProjectPathInsteadOfDist() {
        var component = DeployComponent.builder().role(ServerType.WEB).artifactType(ArtifactType.CONTAINER)
            .containerPorts("18080:8081").healthCheckPort(18080).artifactPath(" ").build();
        var project = Project.builder().artifactPath("build_dev").components(List.of(component)).build();
        var result = service.inspect(Map.of("package.json", "{\"dependencies\":{\"react\":\"19\"}}"), project, null);
        assertThat(settings(result)).containsEntry("artifactPath", "build_dev");
        assertThat((String) result.get("generatedDockerfile")).contains("COPY build_dev/ /usr/share/nginx/html/");

        var bare = Project.builder().components(List.of(component)).build();
        var warned = service.inspect(Map.of("package.json", "{\"dependencies\":{\"react\":\"19\"}}"), bare, null);
        assertThat(warned.get("warnings").toString()).contains("산출물 경로가 비어 있어", "배포 단위 산출물 경로에 입력");
    }

    @Test void plainStaticWebContainerReturns404InsteadOfSpaFallback() {
        var component = DeployComponent.builder().role(ServerType.WEB).artifactType(ArtifactType.CONTAINER)
            .containerPorts("18090:8080").healthCheckPort(18090).build();
        var project = Project.builder().components(List.of(component)).build();
        var result = service.inspect(Map.of(), project, "STATIC");
        assertThat((String) result.get("generatedDockerfile"))
            .contains("try_files $uri $uri/ =404", "listen 8080", "USER 101:101").doesNotContain("/index.html;");
    }

    @Test void privilegedContainerPortIsNotDraftedForNonRootWeb() {
        var component = DeployComponent.builder().role(ServerType.WEB).artifactType(ArtifactType.CONTAINER)
            .containerPorts("18080:80").healthCheckPort(18080).build();
        var project = Project.builder().components(List.of(component)).build();
        var result = service.inspect(Map.of("package.json", "{\"dependencies\":{\"react\":\"19\"}}"), project, null);
        assertThat(result).doesNotContainKey("generatedDockerfile");
        assertThat(result.get("warnings").toString()).contains("1024 이상");
    }

    @Test void doctypeAndExternalEntityAreRejectedWithoutReadingOrResolvingThem() {
        String xml = "<!DOCTYPE project [<!ENTITY x SYSTEM 'file:///does-not-exist/secret'>]><project><artifactId>&x;</artifactId></project>";
        var result = service.inspect(Map.of("pom.xml", xml), null, null);
        assertThat(result).containsEntry("selectionRequired", true);
        assertThat(result.get("warnings").toString()).contains("DOCTYPE").doesNotContain("secret");
        assertThat(result.get("evidence").toString()).isEqualTo("[]");
    }

    @Test void invalidJsonAndUnrecognizedSourcesRequireExplicitChoice() {
        var result = service.inspect(Map.of("package.json", "not-json", "README.md", "anything"), null, null);
        assertThat(result).containsEntry("selectionRequired", true);
        assertThat(result).doesNotContainKey("generatedDockerfile");
        var selected = service.inspect(Map.of(), null, "JAVA_PROC");
        assertThat(selected).containsEntry("selectionRequired", false).containsEntry("draftOnly", true);
        assertThat(selected.get("warnings").toString()).contains("근거를 충분히 찾지 못했습니다");
        assertThatThrownBy(() -> service.inspect(Map.of(), null, "SHELL")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void unsafeManifestPathNeverBecomesShellBuildCommand() {
        var result = service.inspect(Map.of("a';touch hacked;/pom.xml", BOOT), null, null);
        assertThat(result).containsEntry("selectionRequired", true);
        assertThat(result).doesNotContainKey("generatedDockerfile");
    }

    @Test void fallbackCannotUseAnotherComponentOrMissingConfiguredManifest() {
        var outside = Map.of("ui/main.c", "int main(){return 0;}", "ui/index.html", "<html/>");
        assertThat(service.inspect(outside, Project.builder().dockerContextPath("api").build(), null))
            .containsEntry("sourceType", "UNKNOWN").containsEntry("selectionRequired", true);
        assertThat(service.inspect(outside, Project.builder().buildFilePath("api/pom.xml").build(), null))
            .containsEntry("sourceType", "UNKNOWN").containsEntry("selectionRequired", true);
    }

    @Test void subdirectoryCCompileArtifactAndDockerContextHaveMatchingPaths() {
        var result = service.inspect(Map.of("ui/main.c", "int main(){return 0;}"),
            Project.builder().dockerContextPath("ui").build(), null);
        assertThat(result).containsEntry("sourceType", "C");
        assertThat(settings(result)).containsEntry("buildCommand", "gcc -O2 -Wall -Wextra -o ui/app ui/main.c")
            .containsEntry("artifactPath", "ui/app");
        assertThat((String) result.get("generatedDockerfile")).contains("COPY app /opt/app/app").doesNotContain("dnf install");
    }

    @Test void generatedDraftAndSingleImageCiUseTheSameInternalRuntimeArgument() {
        var profile = service.inspect(Map.of("pom.xml", BOOT), null, null);
        var project = Project.builder().id(1L).gitlabProjectId(2L).name("safe-example")
            .imageRepository("registry.internal/example/service").dockerfilePath("Dockerfile").build();
        String ci = new GitlabCiTemplateService().generate(project);
        assertThat((String) profile.get("generatedDockerfile")).contains("ARG RUNTIME_BASE_IMAGE", "FROM ${RUNTIME_BASE_IMAGE}");
        Map<String, Object> document = new Yaml().load(ci);
        assertThat(document.get("build_and_push_image")).isInstanceOf(Map.class);
        var imageJob = (Map<?, ?>) document.get("build_and_push_image");
        assertThat(imageJob.get("script")).isInstanceOf(List.class);
        var scripts = (List<?>) imageJob.get("script");
        assertThat(scripts).allSatisfy(command -> assertThat(command).isInstanceOf(String.class));
        var builds = scripts.stream().map(String.class::cast).filter(command -> command.contains("docker build ")).toList();
        assertThat(builds).hasSize(1);
        assertThat(builds.getFirst()).contains("else set --; if [ -n \"${RUNTIME_BASE_IMAGE:-}\" ]; then",
            "printf '%s' \"$RUNTIME_BASE_IMAGE\" | grep -Eq '^.+@sha256:[0-9a-f]{64}$' || exit 1",
            "set -- --build-arg \"RUNTIME_BASE_IMAGE=$RUNTIME_BASE_IMAGE\"",
            "docker build --network=none --pull=false \"$@\" -f \"$DOCKERFILE_PATH\" -t \"$IMAGE_REPOSITORY:$IMAGE_TAG\" \"$DOCKER_CONTEXT_PATH\"")
            .doesNotContain("else docker build -f");
    }

    @SuppressWarnings("unchecked")
    @Test void warSuggestsTomcatMajorFromServletNamespaceButNeedsConfirmation() {
        var boot2 = service.inspect(Map.of("build.gradle", "plugins { id 'war'\n id 'org.springframework.boot' version '2.7.18' }"), null, null);
        assertThat((Map<String, Object>) boot2.get("tomcatRuntime")).containsEntry("suggestedTomcatMajor", "9")
            .containsEntry("confirmationRequired", true);
        var boot3 = service.inspect(Map.of("build.gradle", "plugins { id 'war'\n id 'org.springframework.boot' version '3.3.0' }"), null, null);
        assertThat((Map<String, Object>) boot3.get("tomcatRuntime")).containsEntry("suggestedTomcatMajor", "10.1");
        var jar = service.inspect(Map.of("build.gradle", "plugins { id 'org.springframework.boot' version '3.3.0' }"), null, null);
        assertThat(jar).doesNotContainKey("tomcatRuntime");
    }

    @SuppressWarnings("unchecked") private Map<String, Object> settings(Map<String, Object> result) { return (Map<String, Object>) result.get("suggestions"); }

    @Test void gradleJavaVersionIsReadFromToolchainAndCompatibilityDeclarations() {
        assertThat(SourceBuildProfileService.gradleJavaVersion("java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }")).isEqualTo("21");
        assertThat(SourceBuildProfileService.gradleJavaVersion("sourceCompatibility = JavaVersion.VERSION_17")).isEqualTo("17");
        assertThat(SourceBuildProfileService.gradleJavaVersion("sourceCompatibility = JavaVersion.VERSION_1_8")).isEqualTo("1.8");
        assertThat(SourceBuildProfileService.gradleJavaVersion("sourceCompatibility = '1.8'")).isEqualTo("1.8");
        assertThat(SourceBuildProfileService.gradleJavaVersion("targetCompatibility = 17")).isEqualTo("17");
        assertThat(SourceBuildProfileService.gradleJavaVersion("plugins { id 'java' }")).isEmpty();
        var result = service.inspect(Map.of("build.gradle", "plugins { id 'org.springframework.boot' version '3.3.5' }\njava { toolchain { languageVersion = JavaLanguageVersion.of(21) } }"), null, null);
        assertThat(result.get("evidence").toString()).contains("Java=21");
        assertThat(result.get("warnings").toString()).doesNotContain("Java 버전은 확정하지 않았습니다");
    }

    @Test void jarDockerfileUsesAppWorkdirMatchingTheManagedLogVolume() {
        var result = service.inspect(Map.of("pom.xml", BOOT), null, null);
        assertThat((String) result.get("generatedDockerfile")).contains("WORKDIR /app", "/app/app.jar").doesNotContain("/opt/app");
        assertThat(result.get("warnings").toString()).contains("테스트는 별도 단계");
    }
}
