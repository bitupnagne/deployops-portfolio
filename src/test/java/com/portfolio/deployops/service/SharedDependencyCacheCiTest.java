package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.BuildToolType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class SharedDependencyCacheCiTest {
    @TempDir Path workspace;

    @Test void onlyTheCurrentRestoreReceiptCanSeedTheGradleArtifactStore() throws Exception {
        byte[] original = "fixture artifact".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        Path module = Path.of("org", "example", "dep", "1.2.3", "dep-1.2.3.jar");
        Path cache = workspace.resolve(".deployops-oci/build_app");
        Path target = workspace.resolve(".gradle-home/caches/modules-2");
        Path file = cache.resolve("repository").resolve(module);
        Files.createDirectories(file.getParent());
        Files.createDirectories(target);
        Files.write(file, original);
        Files.writeString(cache.resolve("receipt"), "older-pipeline");
        Path seeded = target.resolve("files-2.1/org.example/dep/1.2.3")
            .resolve(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(original)))
            .resolve(module.getFileName());

        assertThat(seed(target)).contains("Nexus");
        assertThat(seeded).doesNotExist();

        Files.createDirectories(file.getParent());
        Files.write(file, original);
        Files.writeString(cache.resolve("receipt"), "a".repeat(32));

        assertThat(seed(target)).contains("공용 OCI 의존성 사용");
        assertThat(Files.readAllBytes(seeded)).isEqualTo(original);
        assertThat(cache).doesNotExist();
    }

    @Test void restoreRemovesTheTemporaryContainerAndPulledCacheImageFromTheSharedDaemon() throws Exception {
        String ref = "nexus.local:5000/cache/s-abc@sha256:" + "b".repeat(64);
        Path bin = workspace.resolve("bin");
        Files.createDirectories(bin);
        Path log = workspace.resolve("docker.log");
        Path docker = bin.resolve("docker");
        String logPath = log.toString().replace('\\', '/');
        Files.writeString(docker, "#!/bin/bash\nprintf '%s\\n' \"$*\" >> '" + logPath + "'\n"
            + "case \"$1\" in image) [ \"$2\" = inspect ] && echo linux/amd64;; create) echo cache-container;; cp) mkdir -p \"${3%/}\";; esac\nexit 0\n");
        docker.toFile().setExecutable(true);
        Path script = workspace.resolve("restore.sh");
        Files.writeString(script, SharedDependencyCacheCi.restoreScript("build_app"));
        boolean windows = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
        String bash = windows ? Path.of(System.getenv().getOrDefault("ProgramFiles", "C:/Program Files"), "Git", "bin", "bash.exe").toString() : "/bin/bash";
        var command = new ProcessBuilder(bash, "--noprofile", "--norc", script.toString()).directory(workspace.toFile()).redirectErrorStream(true);
        var env = command.environment();
        String binPath = bin.toString().replace('\\', '/');
        if (windows) binPath = "/" + binPath.charAt(0) + binPath.substring(2);
        env.put("PATH", binPath + ":/usr/bin:/bin");
        env.put("CI_PROJECT_DIR", workspace.toString().replace('\\', '/'));
        env.put("NEXUS_REGISTRY", "nexus.local:5000");
        env.put(SharedDependencyCacheCi.imageKey("build_app"), ref);
        env.put(SharedDependencyCacheCi.platformKey("build_app"), "linux/amd64");
        env.put(SharedDependencyCacheCi.NONCE, "a".repeat(32));
        env.put("DEPLOYOPS_CACHE_REGISTRY_USER", "reader");
        env.put("DEPLOYOPS_CACHE_REGISTRY_PASSWORD", "TEST_ONLY_VALUE");
        var process = command.start();
        assertThat(process.waitFor(20, TimeUnit.SECONDS)).isTrue();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.exitValue()).as(output).isZero();
        String calls = Files.readString(log);
        assertThat(calls).contains("rm cache-container").contains("image rm " + ref);
        assertThat(calls.indexOf("image rm " + ref)).isGreaterThan(calls.indexOf("cp cache-container"));
    }

    private String seed(Path target) throws Exception {
        Path script = workspace.resolve("seed.sh");
        Files.writeString(script, SharedDependencyCacheCi.seedScript("build_app", BuildToolType.GRADLE));
        boolean windows = System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win");
        String bash = windows ? Path.of(System.getenv().getOrDefault("ProgramFiles", "C:/Program Files"), "Git", "bin", "bash.exe").toString() : "/bin/bash";
        var command = new ProcessBuilder(bash, "--noprofile", "--norc", "-e", "-u", script.toString())
            .directory(workspace.toFile()).redirectErrorStream(true);
        command.environment().put("CI_PROJECT_DIR", workspace.toString().replace('\\', '/'));
        command.environment().put("DEPLOY_CACHE_DIR", target.toString().replace('\\', '/'));
        command.environment().put(SharedDependencyCacheCi.NONCE, "a".repeat(32));
        command.environment().put(SharedDependencyCacheCi.imageKey("build_app"), "nexus.local:5000/cache/shared@sha256:" + "b".repeat(64));
        var process = command.start();
        assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.exitValue()).as(output).isZero();
        return output;
    }
}
