package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.LogTestDb.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.deployops.domain.LogSegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogStoreReconcilerTest {
    @TempDir Path root;
    LogTestDb db;

    @BeforeEach void setUp() throws Exception { db = new LogTestDb(root); }

    @Test void reconcileMarksMissingAndDamagedTruncatesTailsAndQuarantinesOrphans() throws Exception {
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "missing", "m"), entry("2026-11-23T01:00:00Z", "short", "s"),
            entry("2026-11-23T01:00:00Z", "tail", "t")));
        Files.delete(root.resolve("v1/2026-11-23/s7/CONTAINER/missing/01-1.log.gz"));
        Path shortFile = root.resolve("v1/2026-11-23/s7/CONTAINER/short/01-1.log.gz");
        try (var channel = java.nio.channels.FileChannel.open(shortFile, StandardOpenOption.WRITE)) { channel.truncate(5); }
        Path tail = root.resolve("v1/2026-11-23/s7/CONTAINER/tail/01-1.log.gz");
        long committed = Files.size(tail);
        Files.write(tail, new byte[] {9, 9, 9}, StandardOpenOption.APPEND);
        Path orphan = root.resolve("v1/2026-11-23/s7/CONTAINER/tail/01-2.log.gz");
        Files.write(orphan, new byte[] {1, 2});
        Path junk = root.resolve("v1/2026-11-23/s7/CONTAINER/tail/notes.txt");
        Files.write(junk, new byte[] {3});

        var report = db.reconciler.reconcile();

        assertThat(report.checked()).isEqualTo(3);
        assertThat(report.missing()).isEqualTo(1);
        assertThat(report.damaged()).isEqualTo(1);
        assertThat(report.truncated()).isEqualTo(1);
        assertThat(report.quarantined()).isEqualTo(2);
        assertThat(state("missing")).isEqualTo(LogSegment.STATE_MISSING);
        assertThat(state("short")).isEqualTo(LogSegment.STATE_DAMAGED);
        assertThat(Files.size(tail)).isEqualTo(committed);
        assertThat(Files.exists(orphan)).isFalse();
        assertThat(Files.exists(root.resolve("quarantine/v1/2026-11-23/s7/CONTAINER/tail/01-2.log.gz"))).isTrue();
        // 다시 돌려도 결과가 같다(멱등).
        var again = db.reconciler.reconcile();
        assertThat(again.missing() + again.damaged() + again.truncated() + again.quarantined()).isZero();
    }

    @Test void sealedSegmentWithLostSidecarIsRestoredWhenHashMatches() throws Exception {
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "x")));
        db.clock.set("2026-11-23T03:00:00Z");
        db.retention.sealDue();
        Path sidecar = root.resolve("v1/2026-11-23/s7/CONTAINER/a/01-1.log.gz.sha256");
        Files.delete(sidecar);
        db.reconciler.reconcile();
        assertThat(Files.exists(sidecar)).isTrue();
        assertThat(state("a")).isEqualTo(LogSegment.STATE_OK);
    }

    private String state(String container) {
        return db.segments.findByPath("v1/2026-11-23/s7/CONTAINER/" + container + "/01-1.log.gz").orElseThrow().state();
    }
}
