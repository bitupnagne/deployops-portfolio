package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.deployops.domain.TomcatRuntimeSpecification;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TomcatRuntimeServiceTest {

    private final TomcatRuntimeService service = new TomcatRuntimeService();

    @Test
    void springBoot2SuggestsTomcat9AndBoot3SuggestsTomcat101ButHumanConfirms() {
        Map<String, Object> boot2 = service.suggestTomcat(Map.of("api/build.gradle",
            "plugins {\n id 'org.springframework.boot' version '2.7.18'\n id 'war'\n}\n"));
        assertThat(boot2).containsEntry("servletNamespace", "JAVAX").containsEntry("suggestedTomcatMajor", "9")
            .containsEntry("confirmationRequired", true);

        Map<String, Object> boot3 = service.suggestTomcat(Map.of("pom.xml",
            "<project><parent><groupId>org.springframework.boot</groupId><artifactId>spring-boot-starter-parent</artifactId>"
                + "<version>3.3.5</version></parent><packaging>war</packaging></project>"));
        assertThat(boot3).containsEntry("servletNamespace", "JAKARTA").containsEntry("suggestedTomcatMajor", "10.1");

        Map<String, Object> kts = service.suggestTomcat(Map.of("build.gradle.kts",
            "plugins { id(\"org.springframework.boot\") version \"3.2.0\" }"));
        assertThat(kts).containsEntry("suggestedTomcatMajor", "10.1");

        Map<String, Object> servlet = service.suggestTomcat(Map.of("pom.xml",
            "<project><dependencies><dependency><groupId>javax.servlet</groupId><artifactId>javax.servlet-api</artifactId>"
                + "</dependency></dependencies></project>"));
        assertThat(servlet).containsEntry("suggestedTomcatMajor", "9");
    }

    @Test
    void conflictingOrMissingEvidenceRequiresManualChoice() {
        assertThat(service.suggestTomcat(Map.of("build.gradle", "apply plugin: 'war'")))
            .containsEntry("servletNamespace", "UNKNOWN").containsEntry("suggestedTomcatMajor", null);
        assertThat(service.suggestTomcat(Map.of("a/build.gradle", "id 'org.springframework.boot' version '2.7.1'",
                "b/build.gradle", "implementation 'jakarta.servlet:jakarta.servlet-api:6.0.0'")))
            .containsEntry("servletNamespace", "UNKNOWN");
        // 주석 안의 선언은 근거로 쓰지 않는다.
        assertThat(service.suggestTomcat(Map.of("build.gradle", "// id 'org.springframework.boot' version '3.0.0'")))
            .containsEntry("servletNamespace", "UNKNOWN");
    }

    @Test
    void reusesExistingSpecAndBuildsOnlyNewOne() {
        TomcatRuntimeSpecification spec = new TomcatRuntimeSpecification("temurin", "1.8.0_512", "b".repeat(64),
            "9.0.124", "c".repeat(64), "r/base@sha256:" + "a".repeat(64), "linux", "amd64", "d".repeat(64), "e".repeat(64));
        assertThat(service.plan(spec, Set.of(spec.specHash()))).isEqualTo("REUSE");
        assertThat(service.plan(spec, Set.of("0".repeat(64)))).isEqualTo("BUILD");
        assertThat(service.recipeRevision("FROM x\r\nRUN y\r\n")).isEqualTo(service.recipeRevision("FROM x\nRUN y\n"));
        assertThat(service.configRevision("<Server/>", "A=1")).isNotEqualTo(service.configRevision("<Server/>A", "=1"));
    }

    @Test
    void profileIsNormalizedToCanonicalJsonWithDefaults() {
        assertThat(service.normalizeProfile(null)).isNull();
        assertThat(service.normalizeProfile("  ")).isNull();
        assertThat(service.normalizeProfile("{}"))
            .isEqualTo("{\"contextPath\":\"/\",\"httpPort\":8080,\"jvmOptions\":[],\"writableDirectories\":[],"
                + "\"vendorReadOnlyPaths\":[],\"nativeLibraryPaths\":[]}");
        TomcatRuntimeService.WarRuntimeProfile profile = service.parseProfile(
            "{\"contextPath\":\"/shop/api\",\"httpPort\":9090,\"jvmOptions\":[\"-Xmx512m\",\"-Dspring.profiles.active=test\"],"
                + "\"writableDirectories\":[\"/data/app/logs\",\"/data/app/upload\"],"
                + "\"vendorReadOnlyPaths\":[\"/opt/vendor\"],\"nativeLibraryPaths\":[\"/opt/vendor/lib\"]}");
        assertThat(profile.warFileName()).isEqualTo("shop#api.war");
        assertThat(service.parseProfile("{\"contextPath\":\"/\"}").warFileName()).isEqualTo("ROOT.war");
        assertThat(service.requiredMounts(profile).get("tmpfs")).containsExactly(
            "/usr/local/tomcat/logs", "/usr/local/tomcat/temp", "/usr/local/tomcat/work", "/usr/local/tomcat/webapps-expanded");
        assertThat(service.requiredMounts(profile).get("writable")).containsExactly("/data/app/logs", "/data/app/upload");
        assertThat(service.requiredMounts(profile).get("readOnly")).containsExactly("/opt/vendor");
        // 허용 JVM 옵션
        assertThat(service.parseProfile("{\"writableDirectories\":[\"/data/app/dump\"],\"jvmOptions\":[\"-Xms256m\",\"-Xss1m\","
            + "\"-XX:+UseG1GC\",\"-XX:MaxMetaspaceSize=256m\",\"-XX:MaxRAMPercentage=75.0\",\"-XX:+HeapDumpOnOutOfMemoryError\","
            + "\"-XX:HeapDumpPath=/data/app/dump\",\"-Dspring.profiles.active=prod\",\"-Dfeature\"]}").jvmOptions()).hasSize(9);
    }

    @Test
    void pathsMustNotOverlapTomcatJreOrSystemInEitherDirection() {
        // 조상 경로: install -d -o 10001 이 소유를 바꾸거나, 마운트가 Tomcat/JRE 를 가린다.
        for (String path : java.util.List.of("/usr", "/usr/local", "/usr/local/bin", "/opt", "/var", "/home", "/data",
                "/usr/local/tomcat", "/usr/local/tomcat/logs", "/usr/local/tomcat/webapps", "/opt/java", "/opt/java/jre",
                "/var/lib/app", "/etc/app", "/root/x", "/usr/local/vendor")) {
            assertThatThrownBy(() -> service.parseProfile("{\"writableDirectories\":[\"" + path + "\"]}"))
                .as(path).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.parseProfile("{\"vendorReadOnlyPaths\":[\"" + path + "\"]}"))
                .as(path).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(service.parseProfile("{\"writableDirectories\":[\"/data/app\",\"/webapp/homepage/logs\",\"/home/app/upload\"],"
            + "\"vendorReadOnlyPaths\":[\"/opt/vendor\",\"/srv/license\"]}").writableDirectories()).hasSize(3);
        assertThatThrownBy(() -> service.parseProfile("{\"writableDirectories\":[\"/data/app\",\"/data/app/logs\"]}"))
            .hasMessageContaining("겹치지");
    }

    @Test
    void jvmOptionsAreAllowListed() {
        for (String option : java.util.List.of("-javaagent:/opt/vendor/a.jar", "-agentlib:jdwp=transport=dt_socket",
                "-agentpath:/opt/vendor/lib/x.so", "-XX:OnError=sh", "-XX:OnOutOfMemoryError=kill", "-Djava.security.manager",
                "-Djava.security.policy=/x", "-Dcatalina.base=/tmp", "-Dcatalina.home=/x", "-Ddeploy.http.port=1",
                "-Djava.library.path=/x", "-Xbootclasspath/a:/x", "-cp", "-XX:+UnlockDiagnosticVMOptions",
                "-Dorg.apache.catalina.startup.EXIT_ON_INIT_FAILURE=true", "-Xmx1g; rm -rf /",
                "-XX:HeapDumpPath=/tmp/dump")) {
            assertThatThrownBy(() -> service.parseProfile("{\"jvmOptions\":[\"" + option.replace("\"", "") + "\"]}"))
                .as(option).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void contextRootAliasAndNonIntegerPortsAreRejected() {
        for (String context : java.util.List.of("/ROOT", "/root", "/Root/api"))
            assertThatThrownBy(() -> service.parseProfile("{\"contextPath\":\"" + context + "\"}")).hasMessageContaining("ROOT");
        assertThat(service.parseProfile("{\"contextPath\":\"/rooted\"}").warFileName()).isEqualTo("rooted.war");
        for (String port : java.util.List.of("8080.9", "\"8080\"", "true", "1e4"))
            assertThatThrownBy(() -> service.parseProfile("{\"httpPort\":" + port + "}")).as(port).hasMessageContaining("정수");
    }

    @Test
    void profileRejectsUnsafeValues() {
        assertThatThrownBy(() -> service.parseProfile("{\"contextPath\":\"shop\"}")).hasMessageContaining("context");
        assertThatThrownBy(() -> service.parseProfile("{\"httpPort\":80}")).hasMessageContaining("1024");
        assertThatThrownBy(() -> service.parseProfile("{\"jvmOptions\":[\"-Xmx1g; rm -rf /\"]}")).hasMessageContaining("JVM");
        assertThatThrownBy(() -> service.parseProfile("{\"jvmOptions\":[\"-Djava.library.path=/x\"]}")).hasMessageContaining("전용 항목");
        assertThatThrownBy(() -> service.parseProfile("{\"writableDirectories\":[\"relative/logs\"]}")).hasMessageContaining("절대 경로");
        assertThatThrownBy(() -> service.parseProfile("{\"writableDirectories\":[\"/data/../etc\"]}")).hasMessageContaining("절대 경로");
        assertThatThrownBy(() -> service.parseProfile("{\"writableDirectories\":[\"/etc/app\"]}")).hasMessageContaining("시스템 경로");
        assertThatThrownBy(() -> service.parseProfile("{\"writableDirectories\":[\"/usr/local/tomcat/webapps\"]}")).hasMessageContaining("Tomcat");
        assertThatThrownBy(() -> service.parseProfile("{\"writableDirectories\":[\"/opt/vendor/tmp\"],\"vendorReadOnlyPaths\":[\"/opt/vendor\"]}"))
            .hasMessageContaining("겹치지");
        assertThatThrownBy(() -> service.parseProfile("{\"nativeLibraryPaths\":[\"/opt/other/lib\"],\"vendorReadOnlyPaths\":[\"/opt/vendor\"]}"))
            .hasMessageContaining("벤더 경로 안");
        assertThatThrownBy(() -> service.parseProfile("{\"unknown\":1}")).hasMessageContaining("알 수 없는");
        assertThatThrownBy(() -> service.parseProfile("[1]")).hasMessageContaining("객체");
    }

    @Test
    void appDockerfileCopiesOnlyTheWarOntoPinnedRuntimeAndDeclaresMounts() {
        String dockerfile = service.appDockerfile(service.parseProfile(
            "{\"contextPath\":\"/\",\"httpPort\":8080,\"jvmOptions\":[\"-Xms256m\"],\"writableDirectories\":[\"/data/app/logs\"],"
                + "\"vendorReadOnlyPaths\":[\"/opt/vendor\"],\"nativeLibraryPaths\":[\"/opt/vendor/lib\"]}"));
        assertThat(dockerfile)
            .contains("ARG RUNTIME_BASE_IMAGE\nFROM ${RUNTIME_BASE_IMAGE}\n")
            .contains("COPY --chown=0:0 app.war /usr/local/tomcat/webapps/ROOT.war\n")
            .contains("sha256sum -c -", "chmod 0444 /usr/local/tomcat/webapps/ROOT.war",
                "! test -e /data/app/logs && install -d -o 10001 -g 10001 -m 0750 /data/app/logs",
                "! test -e /opt/vendor && install -d -o 0 -g 0 -m 0755 /opt/vendor",
                "printf '<Context docBase=\"%s\"/>\\n' /usr/local/tomcat/webapps/ROOT.war > /usr/local/tomcat/conf/Catalina/localhost/ROOT.xml")
            .contains("USER 10001:10001\n")
            .contains("ENV DEPLOY_HTTP_PORT=8080 CATALINA_OPTS=\"-Xms256m -Djava.library.path=/opt/vendor/lib\" LD_LIBRARY_PATH=\"/opt/vendor/lib\"")
            .contains("deploy.mount.tmpfs=\"/usr/local/tomcat/logs,/usr/local/tomcat/temp,/usr/local/tomcat/work,/usr/local/tomcat/webapps-expanded\"",
                "deploy.mount.writable=\"/data/app/logs\"", "deploy.mount.read-only=\"/opt/vendor\"")
            .contains("EXPOSE 8080")
            .doesNotContain("COPY .", "apt-get", "curl", "wget", "/lib/ ");
        // 같은 줄에 COPY 는 하나뿐(WAR 1개)
        assertThat(dockerfile.lines().filter(line -> line.startsWith("COPY")).count()).isEqualTo(1);
    }
}
