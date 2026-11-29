package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Tomcat runtime recipe 가 오프라인·고정 재료·비root·최소 설정 계약을 지키는지 원문으로 확인한다. */
class TomcatRuntimeRecipeTest {

    private static final Path DIR = Path.of("src", "test", "resources", "factory", "ci", "runtime", "tomcat");

    @Test
    void recipeAssemblesOnlyVerifiedLocalMaterialsOnPinnedBase() throws Exception {
        String recipe = Files.readString(DIR.resolve("Dockerfile.recipe"));
        assertThat(recipe)
            .contains("ARG BASE_IMAGE\nFROM ${BASE_IMAGE}")
            .contains("grep -Eq '@sha256:[0-9a-f]{64}$'")
            .contains("COPY jre.tar.gz tomcat.tar.gz server.xml setenv.sh /opt/runtime-input/")
            .contains("| sha256sum -c -")
            .contains("--network=none")
            .doesNotContain("apt-get", "curl ", "wget ", "ADD http", "# syntax=", "dnf ", "yum ");
        // 기본 앱·관리 도구·사용자 DB 제거, 비root, 버전 probe
        assertThat(recipe).contains("rm -rf /usr/local/tomcat/webapps /usr/local/tomcat/webapps.dist",
                "/usr/local/tomcat/conf/tomcat-users.xml",
                "install -d -o 0 -g 0 -m 0755 /usr/local/tomcat/webapps /usr/local/tomcat/conf/Catalina/localhost","--uid 10001", "USER 10001:10001",
                "java -version 2>&1 | grep -F \"\\\"$JRE_VERSION\\\"\"",
                "catalina.sh version | grep -F \"Apache Tomcat/$TOMCAT_VERSION\"",
                "test -z \"$(ls -A /usr/local/tomcat/webapps)\"",
                "grep -q '<Server port=\"-1\"'", "! test -w /usr/local/tomcat/conf/server.xml")
            .contains("CMD [\"catalina.sh\", \"run\"]");
        // 공식 tar.gz 권한(0750/0640/0600)에서도 실행 계정이 읽고 실행할 수 있어야 한다.
        assertThat(recipe).contains("chmod -R u+rwX,go+rX,go-w /usr/local/tomcat /opt/java/jre",
                "test -x /usr/local/tomcat/bin/catalina.sh && test -r /usr/local/tomcat/conf/web.xml",
                "test -r /usr/local/tomcat/lib/catalina.jar",
                "printf '%s' \"$JRE_VERSION\" | grep -Eq '^[A-Za-z0-9._+-]{1,64}$'",
                "for tool in groupadd useradd sha256sum install", "grep -q 'GNU tar'")
            .doesNotContain("chmod -R go-w /usr");
        // 업무 라이브러리를 공용 lib 에 넣지 않는다.
        assertThat(recipe).doesNotContain("COPY lib", "COPY *.jar", "/usr/local/tomcat/lib/ ", "/usr/local/tomcat/lib/*");
    }

    @Test
    void serverXmlDisablesShutdownPortAndDefaultApps() throws Exception {
        String server = Files.readString(DIR.resolve("server.xml"));
        assertThat(server).contains("<Server port=\"-1\" shutdown=\"SHUTDOWN\">",
                "port=\"${deploy.http.port}\"", "appBase=\"webapps-expanded\" unpackWARs=\"true\"", "autoDeploy=\"false\"", "deployXML=\"false\" deployIgnore=\".*\"",
                "showServerInfo=\"false\"")
            .doesNotContain("UserDatabase", "AJP", "AprLifecycleListener", "<Context");
        String setenv = Files.readString(DIR.resolve("setenv.sh"));
        assertThat(setenv).contains("-Ddeploy.http.port=${DEPLOY_HTTP_PORT:-8080}", "-Dfile.encoding=UTF-8", "UMASK=0027");
    }

    @Test
    void revisionsComeFromRecipeAndConfigSources() throws Exception {
        TomcatRuntimeService service = new TomcatRuntimeService();
        String recipe = Files.readString(DIR.resolve("Dockerfile.recipe"));
        String revision = service.recipeRevision(recipe);
        assertThat(revision).matches("[0-9a-f]{64}").isEqualTo(service.recipeRevision(recipe.replace("\n", "\r\n")));
        assertThat(service.configRevision(Files.readString(DIR.resolve("server.xml")), Files.readString(DIR.resolve("setenv.sh"))))
            .matches("[0-9a-f]{64}");
    }
}
