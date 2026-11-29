package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SharedDependencyPackTest {
    @TempDir Path root;
    @Test void deterministicDataOnlyImageBindsExactContentScopeBuilderAndPlatform() throws Exception {
        Path input = root.resolve("library.jar"); Files.writeString(input, "approved artifact");
        var file = new SharedDependencyPack.SourceFile("com/acme/demo/1.0/demo-1.0.jar", Files.size(input),
            SharedDependencyPack.hash(input), input);
        var spec = new SharedDependencyPack.Spec("team-a", 1, "maven2", "internal:5000/builders@sha256:"+"a".repeat(64), "linux/amd64");
        var one = SharedDependencyPack.create(spec, List.of(file), Files.createDirectory(root.resolve("one")));
        var two = SharedDependencyPack.create(spec, List.of(file), Files.createDirectory(root.resolve("two")));
        assertThat(one.manifestDigest()).isEqualTo(two.manifestDigest());
        assertThat(one.layerDigest()).isEqualTo(two.layerDigest());
        String config = Files.readString(one.configFile());
        assertThat(config).contains(one.cacheKey()).doesNotContain("Entrypoint", "Cmd", "Env");
        assertThat(SharedDependencyPack.key(new SharedDependencyPack.Spec("team-b",1,"maven2",spec.builderReference(),spec.platform()), one.contentHash()))
            .isNotEqualTo(one.cacheKey());
    }
    @Test void changedBytesAndTraversalAreRejectedBeforePublishing() throws Exception {
        Path input=root.resolve("one.jar");Files.writeString(input,"changed");
        var spec = new SharedDependencyPack.Spec("scope",1,"maven2","r:5000/b@sha256:"+"a".repeat(64),"linux/amd64");
        assertThatThrownBy(()->SharedDependencyPack.create(spec,List.of(new SharedDependencyPack.SourceFile("../escape",7,"b".repeat(64),input)),root))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->SharedDependencyPack.create(spec,List.of(new SharedDependencyPack.SourceFile("a/b.jar",7,"b".repeat(64),input)),root))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
