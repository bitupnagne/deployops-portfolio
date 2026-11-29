package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;
import com.portfolio.deployops.domain.ToolchainSpec;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class NodeToolchainCatalogTest {
    @Test void nodeCatalogUsesApprovedNodeAndManagerMaterialsWithoutJavaCompatibilityRules() throws Exception {
        var h = new ToolchainHarness();
        h.factory.files.put("recipes/node/Dockerfile.recipe", "node-approved-recipe\n");
        long node = h.approvedRaw("NODE_DIST", "nodejs", "22.13.0", "node/node-22.13.0.tar.gz", "node".getBytes());
        long manager = h.approvedRaw("YARN_DIST", "yarn", "1.22.22", "node/yarn-1.22.22.tar.gz", "yarn".getBytes());
        long base = h.approvedBase("b".repeat(64));
        var selection = new ToolchainCatalogService.Selection("NODE", null, node, manager, base);
        var plan = h.catalog.preview(ToolchainHarness.PROJECT, selection, h.operator(10));
        assertThat(plan.reuse()).isEqualTo("BUILD");
        assertThat(plan.canonicalSpec()).contains("\"nodeVersion\":\"22.13.0\"", "\"nodeManager\":\"yarn\"",
            "\"managerVersion\":\"1.22.22\"").doesNotContain("jdkVersion");
        assertThat(ToolchainSpec.fromCanonicalJson(plan.canonicalSpec()).toolVersion()).isEqualTo("1.22.22");
        assertThat(h.catalog.options().get("nodeSupported")).isEqualTo(true);
        h.runners = image -> new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PREPARED, "Runner verified");
        var request = h.request(ToolchainHarness.PROJECT, selection, "node-manager-build", h.operator(10));
        h.provisioning.advance(request.attemptId());
        assertThat(h.provisioning.get(request.requestId(), h.operator(10)).status()).isEqualTo("READY");
        assertThat(h.catalogRepository.imageBySpec(plan.specHash()).getAttestedVersions()).contains("node", "yarn");
    }

    @Test void nodeRecipeInstallsOriginalManagerOfflineAndProbesExactNodeAndManager() throws Exception {
        var recipe = Path.of("src/test/resources/factory/ci/toolchain-factory/node/Dockerfile.recipe");
        assertThat(Files.isRegularFile(recipe)).as("approved Node builder recipe").isTrue();
        assertThat(Files.readString(recipe)).contains("NODE_ARCHIVE_SHA256", "MANAGER_ARCHIVE_SHA256", "MANAGER_NAME")
            .doesNotContain("curl", "npm install -g", "corepack enable");
        // Task 10 보완: Node 배포본의 Corepack 을 지워 실행 중 관리자 자동 다운로드 경로 자체를 없앤다(승인 관리자 재료만 사용).
        assertThat(Files.readString(recipe)).contains("rm -rf /opt/node/lib/node_modules/corepack", "rm -f /opt/node/bin/corepack",
            "COREPACK_ENABLE_NETWORK=0", "test ! -e /opt/node/bin/corepack");
    }

    @Test void plainJavaJavacProcGetsJdkOnlyWithoutMavenOrGradle() throws Exception {
        var h = new ToolchainHarness();
        h.factory.files.put("recipes/jdk/Dockerfile.recipe", "approved-jdk-recipe\n");
        long jdk = h.approvedRaw("JDK", "temurin", "17.0.12", "jdk/jdk-17.tar.gz", "jdk".getBytes());
        long base = h.approvedBase("b".repeat(64));
        var selection = new ToolchainCatalogService.Selection("JDK", null, jdk, null, base);
        var plan = h.catalog.preview(ToolchainHarness.PROJECT, selection, h.operator(10));
        assertThat(plan.canonicalSpec()).contains("\"family\":\"JDK\"", "\"jdkVersion\":\"17.0.12\"")
            .doesNotContain("toolVersion", "gradle", "maven");
        assertThat(ToolchainSpec.fromCanonicalJson(plan.canonicalSpec()).family().name()).isEqualTo("JDK");
        h.runners = image -> new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PREPARED, "Runner verified");
        var request = h.request(ToolchainHarness.PROJECT, selection, "jdk-only-request", h.operator(10));
        h.provisioning.advance(request.attemptId());
        assertThat(h.provisioning.get(request.requestId(), h.operator(10)).status()).isEqualTo("READY");
        assertThat(h.catalogRepository.imageBySpec(plan.specHash()).getAttestedVersions()).contains("javac");
    }

    @Test void javaRuntimeImageLivesInTheRuntimeSlotNextToTheBuilderInsteadOfReplacingIt() throws Exception {
        var h = new ToolchainHarness();
        h.factory.files.put("recipes/gradle/Dockerfile.recipe", "approved-gradle-recipe\n");
        h.factory.files.put("recipes/java-runtime/Dockerfile.recipe", "approved-java-runtime-recipe\n");
        h.runners = image -> new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PREPARED, "Runner verified");
        var build = h.gradleMaterials("1.8.0_402");
        var builderSelection = h.selection("GRADLE", build);
        var builder = h.request(ToolchainHarness.PROJECT, builderSelection, "builder-request", h.operator(10));
        h.provisioning.advance(builder.attemptId());
        assertThat(h.provisioning.get(builder.requestId(), h.operator(10)).status()).isEqualTo("READY");

        long jre = h.approvedRaw("JRE", "temurin", "1.8.0_402", "jre/jre-8.tar.gz", "jre".getBytes());
        var runtimeSelection = new ToolchainCatalogService.Selection("JAVA_RUNTIME", null, jre, null, build.base());
        var plan = h.catalog.preview(ToolchainHarness.PROJECT, runtimeSelection, h.operator(10));
        assertThat(plan.kind()).isEqualTo("RUNTIME");
        assertThat(plan.canonicalSpec()).contains("\"family\":\"JAVA_RUNTIME\"", "\"kind\":\"RUNTIME\"", "\"jdkVersion\":\"1.8.0_402\"")
            .doesNotContain("toolVersion", "gradle");
        assertThat(ToolchainSpec.fromCanonicalJson(plan.canonicalSpec()).family()).isEqualTo(ToolchainSpec.Family.JAVA_RUNTIME);
        var runtime = h.request(ToolchainHarness.PROJECT, runtimeSelection, "runtime-request", h.operator(10));
        h.provisioning.advance(runtime.attemptId());
        assertThat(h.provisioning.get(runtime.requestId(), h.operator(10)).status()).isEqualTo("READY");

        var buildBinding = h.catalogRepository.binding(ToolchainHarness.PROJECT, "*", "BUILD");
        var runtimeBinding = h.catalogRepository.binding(ToolchainHarness.PROJECT, "*", "RUNTIME");
        assertThat(buildBinding).as("builder binding survives").isNotNull();
        assertThat(runtimeBinding).as("runtime binding").isNotNull();
        assertThat(runtimeBinding.getImageId()).isNotEqualTo(buildBinding.getImageId());
    }
}
