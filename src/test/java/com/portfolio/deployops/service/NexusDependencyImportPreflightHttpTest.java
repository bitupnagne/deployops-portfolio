package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.DependencyImportHarness.*;
import static org.assertj.core.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

/** 실제 HTTP(GET 해시)로 NEW/SAME_CONTENT/CONFLICT 와 원격·로컬 해시 증거를 만들고, 읽기 전용임을 확인한다. */
class NexusDependencyImportPreflightHttpTest {
    @TempDir Path temp;
    DependencyImportHarness h;

    @BeforeEach void setup() throws Exception { h = new DependencyImportHarness(temp); }
    @AfterEach void close() { h.close(); }

    @Test void preflightClassifiesByRemoteContentHashAndNeverWrites() throws Exception {
        var requester = h.operator(10);
        var view = h.service.create(PROJECT, h.manifest("complete"), requester);
        h.receive(view.batchId(), "complete", requester);
        String same = "org/example/util/2.1/util-2.1.pom", conflict = "org/example/util/2.1/util-2.1.jar";
        h.nexus.put(same, Files.readAllBytes(PACKAGES.resolve("complete/repository").resolve(same)));
        // same path and same length, different bytes: never treated as the same content
        byte[] original = Files.readAllBytes(PACKAGES.resolve("complete/repository").resolve(conflict));
        byte[] altered = original.clone(); altered[altered.length - 1] ^= 1;
        h.nexus.put(conflict, altered);
        var result = h.preflight.preflight(view.batchId());
        assertThat(result.counts()).containsEntry("NEW", 6L).containsEntry("SAME_CONTENT", 1L).containsEntry("CONFLICT", 1L);
        var sameEvidence = result.items().stream().filter(e -> e.path().equals(same)).findFirst().orElseThrow();
        assertThat(sameEvidence.remoteSha256()).isEqualTo(sameEvidence.localSha256());
        var conflictEvidence = result.items().stream().filter(e -> e.path().equals(conflict)).findFirst().orElseThrow();
        assertThat(conflictEvidence.action()).isEqualTo("CONFLICT");
        assertThat(conflictEvidence.remoteSha256()).isEqualTo(FakeNexus.digest("SHA-256", altered)).isNotEqualTo(conflictEvidence.localSha256());
        assertThat(result.items().stream().filter(e -> e.action().equals("NEW"))).allSatisfy(e -> assertThat(e.remoteSha256()).isNull());
        assertThat(h.nexus.totalPuts()).isZero();

        String firstHash = result.preflightHash();
        assertThat(h.preflight.preflight(view.batchId()).preflightHash()).isEqualTo(firstHash);
        h.nexus.assets.remove(conflict);
        assertThat(h.preflight.preflight(view.batchId()).preflightHash()).isNotEqualTo(firstHash);
        assertThat(h.nexus.totalPuts()).isZero();
    }

    @Test void repositoryThatAllowsRedeployIsRefusedBeforeAnyRemoteRead() throws Exception {
        var requester = h.operator(10);
        var view = h.service.create(PROJECT, h.manifest("complete"), requester);
        h.nexus.writePolicy = "ALLOW";
        assertThatThrownBy(() -> h.preflight.preflight(view.batchId())).hasMessageContaining("ALLOW_ONCE");
    }
}
