package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.deployops.domain.ToolchainSpec;
import com.portfolio.deployops.domain.ToolchainSpec.Family;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * factory recipe 원문 계약과 "Java 계산 = factory shell 계산"(recipe hash·canonical specHash, Tomcat 포함)을
 * 실제 assemble-factory-project.sh / build-toolchain.sh 를 bash 로 실행해 확인한다(docker 호출 전 단계까지).
 */
class ToolchainFactoryRecipeTest {
    static final Path DIR = Path.of("src", "test", "resources", "factory", "ci", "toolchain-factory");
    static final String BASE = "registry.internal:5000/base/ubuntu-jammy@sha256:" + "b".repeat(64);
    @TempDir Path temp;

    static String bash() {
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        return windows ? Path.of(System.getenv().getOrDefault("ProgramFiles", "C:/Program Files"), "Git", "bin", "bash.exe").toString() : "/bin/bash";
    }

    static String slash(Path path) { return path.toAbsolutePath().toString().replace('\\', '/'); }

    static String run(Map<String, String> env, String... command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().keySet().removeIf(k -> k.startsWith("TOOLCHAIN_") || k.startsWith("CI_"));
        builder.environment().putAll(env);
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.waitFor();
        return output + "\nexit=" + process.exitValue();
    }

    static final String REGISTRY_REPOSITORY = "registry.internal:5000/deploy-toolchains/builders";
    static final String COMMIT = "a".repeat(40);
    static final String ATTEMPT = "0a1b2c3d-0000-4000-8000-000000000001";

    /** 닫힌 포트의 Nexus 로 조립한다: recipe·spec 검사를 통과하면 재료 다운로드 단계에서 빨리 멈춘다. */
    Path assemble() throws Exception {
        ToolchainHarness.requireCiTemplate(DIR.resolve("gitlab-ci.yml"));
        Path repo = temp.resolve("factory");
        String out = run(Map.of(), bash(), "--noprofile", "--norc", DIR.resolve("assemble-factory-project.sh").toAbsolutePath().toString(),
            repo.toAbsolutePath().toString().replace('\\', '/'), "--nexus-url", "http://127.0.0.1:9", "--raw-repositories", "toolchain-raw",
            "--registry-repository", REGISTRY_REPOSITORY, "--docker-cli-image", "registry.internal:5000/ci/docker-cli@sha256:" + "c".repeat(64));
        assertThat(out).contains("exit=0");
        return repo;
    }

    static Map<String, String> files(Path repo, Family family) throws Exception {
        Map<String, String> files = new TreeMap<>();
        for (String path : ToolchainFactoryTemplateService.recipeFiles(family)) files.put(path, Files.readString(repo.resolve(path)));
        return files;
    }

    Map<String, String> env(Path repo, ToolchainSpec spec, String recipeHash) {
        var materials = Map.of(
            "jdk", new ToolchainCatalogService.SelectedMaterial("jdk", 11L, "JDK", spec.jdkArchiveSha256(), "toolchain-raw", "jdk/j.tar.gz", null, spec.jdkVendor(), spec.jdkVersion()),
            "tool", new ToolchainCatalogService.SelectedMaterial("tool", spec.family().jdkOnly() ? 11L : 12L, "X", spec.toolArchiveSha256(), "toolchain-raw", spec.family().jdkOnly() ? "jdk/j.tar.gz" : "tool/t.zip", null, "v", spec.toolVersion()),
            "base", new ToolchainCatalogService.SelectedMaterial("base", 13L, "BASE_IMAGE", "b".repeat(64), null, null, BASE, "ubuntu", "22.04"));
        Map<String, String> env = new LinkedHashMap<>(ToolchainFactoryTemplateService.triggerVariables(
            ATTEMPT, spec, recipeHash, materials, COMMIT));
        env.put("CI_PIPELINE_ID", "1"); env.put("CI_JOB_ID", "2"); env.put("CI_COMMIT_SHA", COMMIT);
        env.put("CI_PROJECT_DIR", repo.toAbsolutePath().toString());
        return env;
    }

    @Test
    void javaAndFactoryShellComputeTheSameRecipeHashAndSpecHashForEveryFamily() throws Exception {
        Path repo = assemble();
        for (Family family : List.of(Family.MAVEN, Family.GRADLE, Family.TOMCAT_RUNTIME, Family.JAVA_RUNTIME)) {
            var recipe = ToolchainFactoryTemplateService.recipe(family, "a".repeat(40), files(repo, family));
            ToolchainSpec spec = switch (family) {
                case MAVEN -> new ToolchainSpec(family, "temurin", "1.8.0_402", "1".repeat(64), "3.9.9", "2".repeat(64), BASE, "linux", "amd64", recipe.recipeRevision(), null, null);
                case GRADLE -> new ToolchainSpec(family, "temurin", "1.8.0_402", "1".repeat(64), "8.5", "2".repeat(64), BASE, "linux", "amd64", recipe.recipeRevision(), null, null);
                case JAVA_RUNTIME -> new ToolchainSpec(family, "temurin", "1.8.0_402", "1".repeat(64), null, null, BASE, "linux", "amd64", recipe.recipeRevision(), null, null);
                default -> new ToolchainSpec(family, "temurin", "1.8.0_512", "1".repeat(64), "9.0.124", "2".repeat(64), BASE, "linux", "amd64", recipe.recipeRevision(), recipe.configRevision(), null);
            };
            // bash 의 dirname 이 Windows 역슬래시 경로를 못 읽으므로 / 로 넘긴다(스크립트는 자기 위치로 저장소 루트를 정한다).
            String script = slash(repo.resolve("factory/build-toolchain.sh"));
            // 정상: recipe·spec 재계산이 통과하고 다음 단계(고정된 Nexus 에서 재료 받기)에서 멈춘다.
            String ok = run(env(repo, spec, recipe.recipeHash()), bash(), "--noprofile", "--norc", script);
            assertThat(ok).as(family + " " + ok).contains("재료 다운로드 실패: toolchain-raw/jdk/j.tar.gz").doesNotContain("불일치");
            // pipeline 변수로 위치·대상·루트를 바꿔도 무시된다(factory.conf·스크립트 위치가 정본).
            Map<String, String> override = env(repo, spec, recipe.recipeHash());
            override.put("TOOLCHAIN_NEXUS_URL", "http://evil.example"); override.put("TOOLCHAIN_RAW_REPOSITORIES", "evil");
            override.put("TOOLCHAIN_REGISTRY_REPOSITORY", "evil.example/x"); override.put("TOOLCHAIN_FACTORY_ROOT", temp.toString());
            override.put("TOOLCHAIN_OUTPUT_DIR", temp.toString());
            assertThat(run(override, bash(), "--noprofile", "--norc", script))
                .contains("재료 다운로드 실패: toolchain-raw/jdk/j.tar.gz").doesNotContain("evil");
            // 승인 commit 이 아닌 commit 에서 실행되면 빌드 전에 멈춘다.
            Map<String, String> otherCommit = env(repo, spec, recipe.recipeHash());
            otherCommit.put("CI_COMMIT_SHA", "b".repeat(40));
            assertThat(run(otherCommit, bash(), "--noprofile", "--norc", script)).contains("승인된 factory commit");
            Map<String, String> noCommit = env(repo, spec, recipe.recipeHash());
            noCommit.remove("TOOLCHAIN_FACTORY_COMMIT");
            assertThat(run(noCommit, bash(), "--noprofile", "--norc", script)).contains("TOOLCHAIN_FACTORY_COMMIT 형식");
            // spec-only 옛 tag 는 받지 않는다(attempt 별 tag).
            Map<String, String> oldTag = env(repo, spec, recipe.recipeHash());
            oldTag.put("TOOLCHAIN_IMAGE_TAG", oldTag.get("TOOLCHAIN_IMAGE_TAG").substring(0, oldTag.get("TOOLCHAIN_IMAGE_TAG").length() - 9));
            assertThat(run(oldTag, bash(), "--noprofile", "--norc", script)).contains("TOOLCHAIN_IMAGE_TAG 형식");
            // recipe hash 가 다르면 첫 단계에서 거절
            assertThat(run(env(repo, spec, "0".repeat(64)), bash(), "--noprofile", "--norc", script)).contains("recipe hash 불일치");
            // spec 이 다르면(예: 다른 JDK patch 로 계산한 hash) 거절
            Map<String, String> forged = env(repo, spec, recipe.recipeHash());
            forged.put("TOOLCHAIN_JDK_VERSION", family == Family.TOMCAT_RUNTIME ? "1.8.0_522" : "1.8.0_412");
            assertThat(run(forged, bash(), "--noprofile", "--norc", script)).contains("specHash 재계산 불일치");
        }
        // base 이미지가 고정 registry 밖이면 거절, 저장소 이름에 . / .. 조각이 있으면 거절
        var gradleRecipe = ToolchainFactoryTemplateService.recipe(Family.GRADLE, COMMIT, files(repo, Family.GRADLE));
        for (String base : List.of("docker.io/library/ubuntu@sha256:" + "b".repeat(64), "registry.internal:5000/../base@sha256:" + "b".repeat(64))) {
            ToolchainSpec spec = new ToolchainSpec(Family.GRADLE, "temurin", "1.8.0_402", "1".repeat(64), "8.5", "2".repeat(64), base,
                "linux", "amd64", gradleRecipe.recipeRevision(), null, null);
            Map<String, String> env = env(repo, spec, gradleRecipe.recipeHash());
            env.put("TOOLCHAIN_BASE_MATERIAL", "13:" + "b".repeat(64));
            assertThat(run(env, bash(), "--noprofile", "--norc", slash(repo.resolve("factory/build-toolchain.sh"))))
                .containsAnyOf("내부 registry", "base 이미지 저장소 이름 형식 오류");
        }
        // 조립 결과: LF 고정·위치 고정
        assertThat(Files.readString(repo.resolve(".gitattributes"))).isEqualTo("* text eol=lf\n");
        assertThat(Files.readString(repo.resolve(".gitlab-ci.yml"))).contains("name: registry.internal:5000/ci/docker-cli@sha256:")
            .doesNotContain("__TOOLCHAIN_DOCKER_CLI_IMAGE__", "$TOOLCHAIN_DOCKER_CLI_IMAGE");
        assertThat(ToolchainFactoryTemplateService.parseFactoryConf(Files.readString(repo.resolve("factory/factory.conf"))))
            .containsEntry("TOOLCHAIN_REGISTRY_REPOSITORY", REGISTRY_REPOSITORY).containsEntry("TOOLCHAIN_RAW_REPOSITORIES", "toolchain-raw");
        // Tomcat 은 Task 12 recipe 를 그대로 복사해 쓴다(중복 관리 없음).
        assertThat(Files.readString(repo.resolve("recipes/tomcat/Dockerfile.recipe")))
            .isEqualTo(Files.readString(Path.of("src", "test", "resources", "factory", "ci", "runtime", "tomcat", "Dockerfile.recipe")));
    }

    @Test
    void recipesAssembleOnlyVerifiedLocalMaterialsOffline() throws Exception {
        for (String family : List.of("maven", "gradle")) {
            String recipe = Files.readString(DIR.resolve(family).resolve("Dockerfile.recipe"));
            assertThat(recipe).contains("ARG BASE_IMAGE\nFROM ${BASE_IMAGE}", "grep -Eq '@sha256:[0-9a-f]{64}$'",
                    "COPY jdk.tar.gz tool.archive /opt/toolchain-input/", "| sha256sum -c -", "--no-same-owner",
                    "deploy.toolchain.spec-hash=\"${TOOLCHAIN_SPEC_HASH}\"",
                    "java -version 2>&1 | awk -v v=\"\\\"$JDK_VERSION\\\"\" '($1==\"openjdk\"||$1==\"java\") && $2==\"version\" && $3==v")
                .doesNotContain("apt-get", "curl ", "wget ", "ADD http", "dnf ", "yum ", "apk add");
        }
        assertThat(Files.readString(DIR.resolve("maven/Dockerfile.recipe"))).contains("mvn -version | awk -v v=\"$TOOL_VERSION\" '$1==\"Apache\" && $2==\"Maven\" && $3==v");
        assertThat(Files.readString(DIR.resolve("gradle/Dockerfile.recipe"))).contains("grep -Fx \"Gradle $TOOL_VERSION\"");
        String script = Files.readString(DIR.resolve("build-toolchain.sh"));
        assertThat(script).contains("docker build --pull=false --network=none", "--provenance=false --sbom=false",
                "--network none --read-only --cap-drop ALL --security-opt no-new-privileges", "--user 65534:65534",
                "--password-stdin", "TAG_CONFLICT", "registry 조회 결과가 모호해 push 하지 않습니다",
                "허용되지 않은 RAW 저장소", "--max-redirs 0", "\"encoding\":\"base64\"", "factory/factory.conf",
                "GNU grep 이 필요합니다", "netrc 로 안전하게 전달할 수 없습니다")
            .doesNotContain("set -x", "echo \"$TOOLCHAIN_NEXUS_PASSWORD", "echo \"$TOOLCHAIN_REGISTRY_PASSWORD");
        // r17 D4: 익명 접근을 끈 Nexus 에서 base pull 이 unauthorized 였다. 로그인은 base pull 보다 먼저, 한 번만.
        int login = script.indexOf("docker login --username \"$TOOLCHAIN_REGISTRY_USER\"");
        int pull = script.indexOf("docker pull \"$TOOLCHAIN_BASE_IMAGE\"");
        assertThat(login).isPositive();
        assertThat(pull).isGreaterThan(login);
        assertThat(script.indexOf("docker login", login + 1)).isNegative();
        assertThat(script.indexOf("export DOCKER_CONFIG=\"$work/docker-config\"")).isPositive().isLessThan(login);
        String ci = Files.readString(ToolchainHarness.requireCiTemplate(DIR.resolve("gitlab-ci.yml")));
        assertThat(ci).contains("$CI_PIPELINE_SOURCE == \"api\" && $CI_COMMIT_REF_PROTECTED == \"true\"", "pull_policy: never",
            "tags: [toolchain-factory]", "resource_group: toolchain-$TOOLCHAIN_SPEC_HASH", "- toolchain-attestation.json",
            "name: __TOOLCHAIN_DOCKER_CLI_IMAGE__", "ci_pipeline_variables_minimum_override_role");
        for (String family : List.of("jdk", "node"))
            assertThat(Files.readString(DIR.resolve(family).resolve("Dockerfile.recipe"))).contains("USER 0:0", "--no-same-owner");
    }
}
