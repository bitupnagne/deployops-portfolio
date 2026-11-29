package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** r17: 한 플랫폼 optional 만 모은 Yarn Classic 묶음이 승인된 뒤 빌드에서야 404 로 실패했다. */
class NpmDependencyManifestServiceTest {

    private Map<String, Object> manifest(String manager, String lockFile, List<Map<String, Object>> omissions) {
        var item = Map.of("path", "demo/1.0.0/package.tgz", "name", "demo", "version", "1.0.0", "size", 3,
            "sha256", "b".repeat(64), "integrity", "sha512-" + java.util.Base64.getEncoder().encodeToString(new byte[64]),
            "resolved", "https://registry.npmjs.org/demo/-/demo-1.0.0.tgz", "lockEntries", List.of("demo@^1.0.0"));
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("schemaVersion", 1); data.put("format", "npm");
        data.put("lock", Map.of("file", lockFile, "manager", manager, "sha256", "a".repeat(64)));
        data.put("target", "linux-x64-glibc");
        data.put("inventory", List.of(item)); data.put("issues", List.of()); data.put("omissions", omissions);
        data.put("manifestHash", NexusDependencyManifestService.sha256(NexusDependencyManifestService.pythonJson(data)));
        data.put("collectorVersion", "1.0.0"); data.put("status", "COMPLETE");
        return data;
    }

    @Test
    void yarnClassicBundleMissingOtherPlatformOptionalsIsIncompleteAtImport() {
        var omitted = List.<Map<String, Object>>of(Map.of("code", "PLATFORM_OPTIONAL", "name", "@esbuild/darwin-arm64"),
            Map.of("code", "PLATFORM_OPTIONAL", "name", "@esbuild/win32-x64"));
        var parsed = NpmDependencyManifestService.parse(manifest("yarn@1.22.22", "yarn.lock", omitted),
            NexusDependencyManifestService.Limits.defaults());
        assertThat(parsed.serverStatus()).isEqualTo("INCOMPLETE");
        assertThat(parsed.blockingOmissions()).singleElement().satisfies(problem -> {
            assertThat(problem.get("reason")).isEqualTo("YARN_OPTIONAL_PLATFORM_OMITTED");
            assertThat(String.valueOf(problem.get("detail"))).contains("2개", "모든 OS·CPU");
        });
    }

    @Test
    void npmSkipsOtherPlatformOptionalsSoTheSameOmissionStaysComplete() {
        var omitted = List.<Map<String, Object>>of(Map.of("code", "PLATFORM_OPTIONAL", "name", "@esbuild/darwin-arm64"));
        var parsed = NpmDependencyManifestService.parse(manifest("npm@10.9.2", "package-lock.json", omitted),
            NexusDependencyManifestService.Limits.defaults());
        assertThat(parsed.serverStatus()).isEqualTo("COMPLETE");
        var yarnComplete = NpmDependencyManifestService.parse(manifest("yarn@1.22.22", "yarn.lock",
            List.of(Map.of("code", "ENGINES_OPTIONAL", "name", "fsevents"))), NexusDependencyManifestService.Limits.defaults());
        assertThat(yarnComplete.serverStatus()).isEqualTo("COMPLETE");
    }
}
