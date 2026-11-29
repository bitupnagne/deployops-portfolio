package com.portfolio.deployops.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class EmbeddedYamlImportTest {
    @TempDir Path directory;

    @Test
    void privateClasspathYamlOverridesDefaultsAndPreservesDbAndKeyLiterally() throws Exception {
        // The public copy ships no application YAML, so there are no YAML defaults to override.
        org.junit.jupiter.api.Assumptions.assumeTrue(getClass().getResource("/application.yml") != null, "application.yml is not part of the public copy");
        Files.writeString(directory.resolve("application-install.yml"), """
            {"spring":{"datasource":{"url":"jdbc:mariadb://qa-db:3306/qa_existing", "username":"qa_user", "password":"qa-password-$&'"}},
             "server":{"port":19090}, "app":{"crypto":{"secret-key":"qa-existing-key", "key-id":"qa-old-key-id", "previous-keys":"old=qa-retained-key"}, "sso":{"shared-secret":"qa-existing-sso"}}}
            """);
        Path parentDirectory = Files.createDirectory(directory.resolve("parent"));
        Files.writeString(parentDirectory.resolve("application-install.yml"), "{\"server\":{\"port\":19091}}");
        try (var parent = new URLClassLoader(new java.net.URL[] {parentDirectory.toUri().toURL()}, getClass().getClassLoader());
             var loader = new URLClassLoader(new java.net.URL[] {directory.toUri().toURL()}, parent) {
                 @Override
                 public java.net.URL getResource(String name) {
                     return "application-install.yml".equals(name) ? findResource(name) : super.getResource(name);
                 }
                 @Override
                 public java.util.Enumeration<java.net.URL> getResources(String name) throws java.io.IOException {
                     if (!"application-install.yml".equals(name)) return super.getResources(name);
                     var own = findResource(name);
                     return java.util.Collections.enumeration(own == null ? java.util.List.of() : java.util.List.of(own));
                 }
             }) {
            new ApplicationContextRunner()
                .withClassLoader(loader)
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withPropertyValues("spring.config.location=classpath:/application.yml")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var environment = context.getEnvironment();
                    assertThat(environment.getProperty("spring.datasource.url")).isEqualTo("jdbc:mariadb://qa-db:3306/qa_existing");
                    assertThat("qa-password-$&'".equals(environment.getProperty("spring.datasource.password"))).as("synthetic DB password preserved").isTrue();
                    assertThat(environment.getProperty("server.port")).isEqualTo("19090");
                    assertThat("qa-existing-key".equals(environment.getProperty("app.crypto.secret-key"))).as("synthetic crypto key preserved").isTrue();
                    assertThat(environment.getProperty("app.crypto.key-id")).isEqualTo("qa-old-key-id");
                    assertThat("old=qa-retained-key".equals(environment.getProperty("app.crypto.previous-keys"))).as("synthetic key ring preserved").isTrue();
                    assertThat("qa-existing-sso".equals(environment.getProperty("app.sso.shared-secret"))).as("synthetic SSO preserved").isTrue();
                });
        }
    }
}
