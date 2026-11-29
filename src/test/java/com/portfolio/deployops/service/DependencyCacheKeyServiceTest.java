package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.deployops.domain.BuildToolType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 의존성 캐시 키는 "의존성에 영향을 주는 입력" 만 따라 바뀌어야 한다.
 * 소스(.java) 수정마다 키가 바뀌면 캐시가 없는 것과 같고, 빌드 파일이 바뀌었는데 키가 같으면
 * 예전 결과를 그대로 쓰게 된다. job 안의 shell 계산과 Java 계산이 같은 값을 내는지도 확인한다.
 */
class DependencyCacheKeyServiceTest {

    private final DependencyCacheKeyService service = new DependencyCacheKeyService();
    @TempDir Path temporary;

    private Path project(String name) throws Exception {
        Path root = Files.createDirectories(temporary.resolve(name));
        write(root, "settings.gradle", "rootProject.name = 'sample'\ninclude 'api'\n");
        write(root, "build.gradle", "plugins { id 'java' }\ndependencies { implementation 'org.slf4j:slf4j-api:1.7.36' }\n");
        write(root, "api/build.gradle", "dependencies { implementation files('libs/vendor.jar') }\n");
        write(root, "gradle.properties", "org.gradle.jvmargs=-Xmx512m\n");
        Files.createDirectories(root.resolve("api/libs"));
        Files.write(root.resolve("api/libs/vendor.jar"), new byte[]{1, 2, 3, '\r', '\n'});
        write(root, "src/main/java/a/App.java", "class App {}\n");
        return root;
    }

    private void write(Path root, String path, String content) throws Exception {
        Path file = root.resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    @Test
    void sameInputsGiveSameHashRegardlessOfLineEndingsAndCreationOrder() throws Exception {
        Path a = project("a");
        Path b = Files.createDirectories(temporary.resolve("b"));
        // 다른 생성 순서 + CRLF
        Files.createDirectories(b.resolve("api/libs"));
        Files.write(b.resolve("api/libs/vendor.jar"), new byte[]{1, 2, 3, '\r', '\n'});
        write(b, "gradle.properties", "org.gradle.jvmargs=-Xmx512m\r\n");
        write(b, "src/main/java/a/App.java", "class App {}\r\n");
        write(b, "api/build.gradle", "dependencies { implementation files('libs/vendor.jar') }\r\n");
        write(b, "build.gradle", "plugins { id 'java' }\r\ndependencies { implementation 'org.slf4j:slf4j-api:1.7.36' }\r\n");
        write(b, "settings.gradle", "rootProject.name = 'sample'\r\ninclude 'api'\r\n");

        assertThat(service.dependencyInputHash(a)).matches("[0-9a-f]{64}").isEqualTo(service.dependencyInputHash(b));
    }

    @Test
    void sourceAndBuildOutputChangesDoNotChangeHash() throws Exception {
        Path root = project("p");
        String before = service.dependencyInputHash(root);
        write(root, "src/main/java/a/App.java", "class App { int changed; }\n");
        write(root, "src/main/java/a/Other.java", "class Other {}\n");
        write(root, "build/libs/app.jar", "output");
        write(root, ".gradle-home/caches/modules-2/files-2.1/x/y.jar", "cached");
        write(root, ".gradle-home/init.d/deploy-nexus.gradle", "init");
        write(root, ".m2/repository/x/pom.xml", "<project/>");
        write(root, "api/build/tmp/x.gradle", "generated");
        assertThat(service.dependencyInputHash(root)).isEqualTo(before);
    }

    @Test
    void buildFilesLocalJarsCatalogsAndLockfilesChangeHash() throws Exception {
        Path root = project("p");
        String base = service.dependencyInputHash(root);

        write(root, "api/build.gradle", "dependencies { implementation files('libs/vendor2.jar') }\n");
        String buildChanged = service.dependencyInputHash(root);
        assertThat(buildChanged).isNotEqualTo(base);

        Files.write(root.resolve("api/libs/vendor.jar"), new byte[]{9});
        String jarChanged = service.dependencyInputHash(root);
        assertThat(jarChanged).isNotEqualTo(buildChanged);

        write(root, "gradle/libs.versions.toml", "[versions]\nslf4j = \"1.7.36\"\n");
        String catalog = service.dependencyInputHash(root);
        assertThat(catalog).isNotEqualTo(jarChanged);

        write(root, "gradle.lockfile", "org.slf4j:slf4j-api:1.7.36=runtimeClasspath\n");
        String lock = service.dependencyInputHash(root);
        assertThat(lock).isNotEqualTo(catalog);

        write(root, "config/gradle/common.gradle", "ext.x = 1\n");
        assertThat(service.dependencyInputHash(root)).isNotEqualTo(lock);
    }

    @Test
    void mavenPomChangesHash() throws Exception {
        Path root = Files.createDirectories(temporary.resolve("m"));
        write(root, "pom.xml", "<project><version>1</version></project>\n");
        write(root, "module/pom.xml", "<project/>\n");
        String before = service.dependencyInputHash(root);
        write(root, "module/src/main/java/A.java", "class A {}\n");
        assertThat(service.dependencyInputHash(root)).isEqualTo(before);
        write(root, "module/pom.xml", "<project><dependencies/></project>\n");
        assertThat(service.dependencyInputHash(root)).isNotEqualTo(before);
    }

    @Test
    void keyCombinesBuilderConfigRevisionAndProtectionScope() {
        String dep = "a".repeat(64);
        String config = service.repositoryConfigRevisionHash("repositories { maven { url 'http://n/' } }\n");
        assertThat(config).isEqualTo(service.repositoryConfigRevisionHash("repositories { maven { url 'http://n/' } }\r\n"));
        assertThat(service.repositoryConfigRevisionHash(null)).isEqualTo(service.repositoryConfigRevisionHash("none"))
            .isNotEqualTo(config);

        String key = service.cacheKey("reg/builder@sha256:" + "1".repeat(64), dep, config, true);
        assertThat(key).matches("[0-9a-f]{64}")
            .isEqualTo(service.cacheKey("reg/builder@sha256:" + "1".repeat(64), dep, config, true))
            .isNotEqualTo(service.cacheKey("reg/builder@sha256:" + "2".repeat(64), dep, config, true))
            .isNotEqualTo(service.cacheKey("reg/builder@sha256:" + "1".repeat(64), "b".repeat(64), config, true))
            .isNotEqualTo(service.cacheKey("reg/builder@sha256:" + "1".repeat(64), dep,
                service.repositoryConfigRevisionHash("other"), true))
            .isNotEqualTo(service.cacheKey("reg/builder@sha256:" + "1".repeat(64), dep, config, false));
    }

    @Test
    void cacheSlotSeparatesToolAndJobAndAllowsManualGeneration() {
        assertThat(service.cacheSlot(BuildToolType.GRADLE, "build_app"))
            .isEqualTo("deploy-deps-gradle-build_app-v1-g$DEPENDENCY_CACHE_GENERATION")
            .doesNotContain("/");
        assertThat(service.cacheSlot(BuildToolType.MAVEN, "build_app_api"))
            .isEqualTo("deploy-deps-maven-build_app_api-v1-g$DEPENDENCY_CACHE_GENERATION");
    }

    @Test
    void inJobShellComputesSameKeyAsJavaAndPurgesOnChange() throws Exception {
        Path root = project("shell");
        Path initScript = temporary.resolve("init.gradle");
        Files.writeString(initScript, "allprojects { }\r\n");
        String image = "reg.internal:5000/ci/gradle@sha256:" + "3".repeat(64);
        String expected = service.cacheKey(image, service.dependencyInputHash(root),
            service.repositoryConfigRevisionHash("allprojects { }\n"), true);

        String out = runPrepare(root, initScript, image);
        Path marker = root.resolve(".gradle-home/caches/modules-2/.deploy-cache-key");
        assertThat(Files.readString(marker).trim()).isEqualTo(expected);
        assertThat(out).contains(expected);

        // 같은 입력: 기존 캐시 파일 유지
        write(root, ".gradle-home/caches/modules-2/files-2.1/g/a.jar", "cached");
        write(root, "src/main/java/a/App.java", "class App { int x; }\n");
        runPrepare(root, initScript, image);
        assertThat(root.resolve(".gradle-home/caches/modules-2/files-2.1/g/a.jar")).exists();

        // 의존성 입력 변경: 이전 캐시 폐기 후 새 키 기록
        write(root, "build.gradle", "plugins { id 'java' }\n");
        runPrepare(root, initScript, image);
        assertThat(root.resolve(".gradle-home/caches/modules-2/files-2.1/g/a.jar")).doesNotExist();
        assertThat(Files.readString(marker).trim()).isNotEqualTo(expected)
            .isEqualTo(service.cacheKey(image, service.dependencyInputHash(root),
                service.repositoryConfigRevisionHash("allprojects { }\n"), true));
    }

    @Test
    void cleanupRemovesGradleLockFilesAndInitScriptCopy() throws Exception {
        Path root = project("cleanup");
        write(root, ".gradle-home/caches/modules-2/modules-2.lock", "");
        write(root, ".gradle-home/caches/modules-2/gc.properties", "");
        write(root, ".gradle-home/caches/modules-2/metadata-2.97/x.lock", "");
        write(root, ".gradle-home/caches/modules-2/files-2.1/g/a.jar", "keep");
        write(root, ".gradle-home/init.d/deploy-nexus.gradle", "init");
        // 프로젝트 CI 변수로 들어온 외부 GRADLE_USER_HOME 은 건드리지 않는다.
        Path external = Files.createDirectories(temporary.resolve("external-gradle-home/init.d"));
        Files.writeString(external.resolve("keep.gradle"), "keep");
        runBash(root, service.cleanupScript(BuildToolType.GRADLE), Map.of(
            "CI_PROJECT_DIR", root.toString().replace('\\', '/'),
            "GRADLE_USER_HOME", external.getParent().toString().replace('\\', '/')));
        assertThat(external.resolve("keep.gradle")).exists();
        assertThat(root.resolve(".gradle-home/caches/modules-2/modules-2.lock")).doesNotExist();
        assertThat(root.resolve(".gradle-home/caches/modules-2/gc.properties")).doesNotExist();
        assertThat(root.resolve(".gradle-home/caches/modules-2/metadata-2.97/x.lock")).doesNotExist();
        assertThat(root.resolve(".gradle-home/init.d")).doesNotExist();
        assertThat(root.resolve(".gradle-home/caches/modules-2/files-2.1/g/a.jar")).exists();
    }

    @Test
    void mavenCleanupRemovesFailureMarkersAndLocks() throws Exception {
        Path root = Files.createDirectories(temporary.resolve("mvn"));
        write(root, ".m2/repository/g/a/1/a-1.jar.lastUpdated", "");
        write(root, ".m2/repository/.locks/x", "");
        write(root, ".m2/repository/g/a/1/a-1.jar", "keep");
        runBash(root, service.cleanupScript(BuildToolType.MAVEN), Map.of(
            "CI_PROJECT_DIR", root.toString().replace('\\', '/')));
        assertThat(root.resolve(".m2/repository/g/a/1/a-1.jar.lastUpdated")).doesNotExist();
        assertThat(root.resolve(".m2/repository/.locks")).doesNotExist();
        assertThat(root.resolve(".m2/repository/g/a/1/a-1.jar")).exists();
    }

    private String runPrepare(Path root, Path initScript, String image) throws Exception {
        return runBash(root, service.prepareScript(BuildToolType.GRADLE), Map.of(
            "CI_PROJECT_DIR", root.toString().replace('\\', '/'),
            "GRADLE_INIT_SCRIPT_FILE", initScript.toString().replace('\\', '/'),
            "CI_JOB_IMAGE", image, "CI_COMMIT_REF_PROTECTED", "true"));
    }

    private String runBash(Path root, String command, Map<String, String> env) throws Exception {
        Path script = temporary.resolve("job-" + System.nanoTime() + ".sh");
        // GitLab Runner bash 와 같은 엄격 모드로 실행한다.
        Files.writeString(script, "set -eo pipefail\n" + command + "\n");
        boolean windows = System.getProperty("os.name").toLowerCase().contains("win");
        String bash = windows ? Path.of(System.getenv().getOrDefault("ProgramFiles", "C:/Program Files"), "Git", "bin", "bash.exe").toString() : "/bin/bash";
        Path output = temporary.resolve("out-" + System.nanoTime() + ".log");
        ProcessBuilder builder = new ProcessBuilder(bash, "--noprofile", "--norc", script.toAbsolutePath().toString())
            .directory(root.toFile()).redirectErrorStream(true).redirectOutput(output.toFile());
        builder.environment().putAll(env);
        Process process = builder.start();
        assertThat(process.waitFor(Duration.ofSeconds(30).toMillis(), TimeUnit.MILLISECONDS)).isTrue();
        String log = Files.readString(output);
        assertThat(process.exitValue()).as(log).isZero();
        return log;
    }
}
