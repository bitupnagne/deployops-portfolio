package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.LogTestDb.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.deployops.domain.LogSegment;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class LogStoreTest {
    @TempDir Path root;
    LogTestDb db;
    static final String REL = "v1/2026-11-23/s7/CONTAINER/a/01-1.log.gz";

    @BeforeEach void setUp() throws Exception { db = new LogTestDb(root); }

    @Test void pathsAreStrictAndNeverLeaveTheStore() {
        assertThat(LogStore.relPath(LocalDateTime.parse("2026-11-23T05:00"), 3, "NGINX_ACCESS", null, 2))
            .isEqualTo("v1/2026-11-23/s3/NGINX_ACCESS/-/05-2.log.gz");
        assertThatThrownBy(() -> LogStore.relPath(LocalDateTime.parse("2026-11-23T05:00"), 3, "CONTAINER", "..", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LogStore.relPath(LocalDateTime.parse("2026-11-23T05:00"), 3, "CONTAINER", "a/../../b", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LogStore.relPath(LocalDateTime.parse("2026-11-23T05:00"), 3, "OTHER", "a", 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> db.store.resolve("v1/../../etc/passwd")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> db.store.resolve("/etc/passwd")).isInstanceOf(IllegalArgumentException.class);
        assertThat(db.store.resolve(REL)).startsWithRaw(root);
    }

    @Test void appendWritesOneGzipMemberPerBatchReadableByStandardGunzip() throws Exception {
        long first = db.store.append(REL, 0, LogStore.encodeMember(List.of(new LogStore.StoredLine(1_763_860_000_000_001L, "out", "a"))));
        long second = db.store.append(REL, first, LogStore.encodeMember(List.of(new LogStore.StoredLine(1_763_860_000_000_002L, "err", "b\\c"))));
        byte[] file = Files.readAllBytes(root.resolve(REL));
        assertThat(file.length).isEqualTo((int) second);
        // 두 번째 member 의 gzip 헤더(1f 8b)가 첫 member 바로 뒤에 있다.
        assertThat(file[(int) first] & 0xff).isEqualTo(0x1f);
        assertThat(file[(int) first + 1] & 0xff).isEqualTo(0x8b);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (var in = new GZIPInputStream(new ByteArrayInputStream(file))) { in.transferTo(out); }
        assertThat(out.toString(StandardCharsets.UTF_8))
            .isEqualTo("2025-11-23T01:06:40.000001Z\tout\ta\n2025-11-23T01:06:40.000002Z\terr\tb\\\\c\n");
        assertThat(LogStore.parse("2025-11-23T01:06:40.000002Z\terr\tb\\\\c").message()).isEqualTo("b\\c");
    }

    @Test void failedDbCommitLeavesTailThatTheNextAppendTruncates() throws Exception {
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "kept")));
        // 다음 배치의 DB 반영이 실패하도록 log_stream 갱신을 막는다(파일 append 는 이미 끝난 뒤).
        new JdbcTemplate(db.ds).execute("CREATE TRIGGER fail_cas BEFORE UPDATE ON log_stream FOR EACH ROW CALL '" + FailTrigger.class.getName() + "'");
        var failed = db.send("c1", "c2", List.of(entry("2026-11-23T01:00:01Z", "a", "lost")));
        assertThat(failed.status()).isEqualTo(500);
        LogSegment row = db.segments.findByPath(REL).orElseThrow();
        assertThat(Files.size(root.resolve(REL))).isGreaterThan(row.committedLength());
        assertThat(db.streams.find(7, "journal").orElseThrow().cursor()).isEqualTo("c1");
        new JdbcTemplate(db.ds).execute("DROP TRIGGER fail_cas");
        assertThat(db.send("c1", "c2", List.of(entry("2026-11-23T01:00:01Z", "a", "retried"))).status()).isEqualTo(200);
        assertThat(db.lines(REL)).extracting(LogStore.StoredLine::message).containsExactly("kept", "retried");
        assertThat(Files.size(root.resolve(REL))).isEqualTo(db.segments.findByPath(REL).orElseThrow().committedLength());
    }

    @Test void sealWritesSha256SidecarAndLateRowsGoToNewSeq() throws Exception {
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "before seal")));
        db.clock.set("2026-11-23T02:09:00Z");
        assertThat(db.retention.sealDue()).isZero(); // 01시 버킷은 02:10 이후 봉인
        db.clock.set("2026-11-23T02:11:00Z");
        assertThat(db.retention.sealDue()).isEqualTo(1);
        LogSegment sealed = db.segments.findByPath(REL).orElseThrow();
        assertThat(sealed.sealed()).isTrue();
        String sidecar = Files.readString(root.resolve(REL + ".sha256"));
        assertThat(sidecar).isEqualTo(sealed.sha256() + "  01-1.log.gz\n");
        assertThat(LogStore.sha256(root.resolve(REL))).isEqualTo(sealed.sha256());
        byte[] before = Files.readAllBytes(root.resolve(REL));
        // 늦게 도착한 01시 행은 봉인 파일을 건드리지 않고 seq 2 로 간다.
        assertThat(db.send("c1", "c2", List.of(entry("2026-11-23T01:59:59Z", "a", "late"))).status()).isEqualTo(200);
        assertThat(Files.readAllBytes(root.resolve(REL))).isEqualTo(before);
        assertThat(db.lines("v1/2026-11-23/s7/CONTAINER/a/01-2.log.gz")).extracting(LogStore.StoredLine::message).containsExactly("late");
        db.clock.set("2026-11-23T02:20:00Z");
        db.retention.sealDue();
        LogSegment second = db.segments.findByPath("v1/2026-11-23/s7/CONTAINER/a/01-2.log.gz").orElseThrow();
        assertThat(second.prevSha256()).isEqualTo(sealed.sha256());
    }

    @Test void missingFileAtSealTimeIsMarkedMissing() throws Exception {
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "x")));
        Files.delete(root.resolve(REL));
        db.clock.set("2026-11-23T03:00:00Z");
        db.retention.sealDue();
        assertThat(db.segments.findByPath(REL).orElseThrow().state()).isEqualTo(LogSegment.STATE_MISSING);
    }

    public static class FailTrigger implements org.h2.api.Trigger {
        @Override public void fire(java.sql.Connection conn, Object[] oldRow, Object[] newRow) throws java.sql.SQLException {
            throw new java.sql.SQLException("simulated failure");
        }
    }
}
