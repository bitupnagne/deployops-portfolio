package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.LogTestDb.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.portfolio.deployops.domain.LogSegment;
import com.portfolio.deployops.dto.AgentProtocol;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class LogIngestServiceTest {
    @TempDir Path root;
    LogTestDb db;

    @BeforeEach void setUp() throws Exception { db = new LogTestDb(root); }

    @Test void firstBatchIsAcceptedAndStoredAsMultiMemberGzipSegment() throws Exception {
        var first = db.send(null, "c1", List.of(entry("2026-11-23T01:00:01Z", "shop-was-1", "hello"), entry("2026-11-23T01:00:02Z", "shop-was-1", "tab\there")));
        assertThat(first.status()).isEqualTo(200);
        assertThat(first.body()).containsEntry("accepted", 2).containsEntry("cursor", "c1");
        var second = db.send("c1", "c2", List.of(entry("2026-11-23T01:10:00Z", "shop-was-1", "line\nbreak")));
        assertThat(second.status()).isEqualTo(200);
        String rel = LogStore.relPath(java.time.LocalDateTime.parse("2026-11-23T01:00"), 7, "CONTAINER", "shop-was-1", 1);
        assertThat(rel).isEqualTo("v1/2026-11-23/s7/CONTAINER/shop-was-1/01-1.log.gz");
        LogSegment segment = db.segments.findByPath(rel).orElseThrow();
        assertThat(segment.lineCount()).isEqualTo(3);
        assertThat(segment.projectId()).isEqualTo(12L);
        assertThat(segment.committedLength()).isEqualTo(Files.size(root.resolve(rel)));
        assertThat(db.lines(rel)).extracting(LogStore.StoredLine::message).containsExactly("hello", "tab\there", "line\nbreak");
        assertThat(db.streams.find(7, "journal").orElseThrow().cursor()).isEqualTo("c2");
        assertThat(db.tail.tail(7, "CONTAINER", l -> true, 0, 10)).hasSize(3);
    }

    @Test void staleCursorIsRejectedWith409AndServerCursorWithoutStoringAnything() throws Exception {
        assertThat(db.send(null, "c1", List.of(entry("2026-11-23T01:00:01Z", "a", "one"))).status()).isEqualTo(200);
        var conflict = db.send("old-cursor", "c9", List.of(entry("2026-11-23T01:00:02Z", "a", "two")));
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.body()).containsEntry("code", "LOG_CURSOR_MISMATCH").containsEntry("cursor", "c1");
        var nullConflict = db.send(null, "c9", List.of(entry("2026-11-23T01:00:02Z", "a", "two")));
        assertThat(nullConflict.status()).isEqualTo(409);
        // 응답 유실 후 같은 배치 재전송: 서버 커서가 이미 nextCursor → 409 cursor=c1 이면 에이전트는 ACK 로 본다.
        assertThat(db.send(null, "c1", List.of(entry("2026-11-23T01:00:01Z", "a", "one"))).body()).containsEntry("cursor", "c1");
        assertThat(db.segments.page(0, 10)).singleElement().extracting(LogSegment::lineCount).isEqualTo(1L);
    }

    @Test void unauthenticatedRevokedOrRoleMismatchedAgentGets401() throws Exception {
        when(db.agents.authenticateBound("Bearer revoked")).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        var denied = db.send("Bearer revoked", "journal", null, "c1", List.of());
        assertThat(denied.status()).isEqualTo(401);
        assertThat(denied.body()).containsEntry("code", "UNAUTHORIZED");
        // 역할 불일치(서버 역할이 바뀐 등록)는 authenticateBound 가 409 로 거부하지 않고 401 로 바꿔 준다.
        when(db.agents.authenticateBound("Bearer moved")).thenThrow(new ResponseStatusException(HttpStatus.CONFLICT));
        assertThat(db.send("Bearer moved", "journal", null, "c1", List.of()).status()).isEqualTo(401);
        assertThat(db.segments.page(0, 10)).isEmpty();
    }

    @Test void wasCannotSendNginxStreamButWebCan() throws Exception {
        var refused = db.send(AUTH, "nginx-access", null, "1:0", List.of(new AgentProtocol.LogEntry(micros("2026-11-23T01:00:00Z"), null, null, null, null, null, null, "GET /", null)));
        assertThat(refused.status()).isEqualTo(400);
        assertThat(refused.body()).containsEntry("code", "LOG_STREAM_NOT_ALLOWED");
        var accepted = db.send(WEB_AUTH, "nginx-error", null, "393221:120", List.of(new AgentProtocol.LogEntry(micros("2026-11-23T01:00:00Z"), null, null, null, null, null, null, "upstream timed out", null)));
        assertThat(accepted.status()).isEqualTo(200);
        String rel = "v1/2026-11-23/s8/NGINX_ERROR/-/01-1.log.gz";
        assertThat(db.lines(rel)).singleElement().satisfies(l -> assertThat(l.stream()).isEqualTo("err"));
    }

    @Test void gzipBombAndOversizedBodiesAre413() throws Exception {
        byte[] bomb = gzip(new byte[9 * 1024 * 1024]);
        assertThat(bomb.length).isLessThan(AgentProtocol.LOG_MAX_COMPRESSED_BYTES);
        var inflated = db.ingest.ingest(AUTH, "gzip", bomb);
        assertThat(inflated.status()).isEqualTo(413);
        assertThat(db.ingest.ingest(AUTH, "gzip", new byte[AgentProtocol.LOG_MAX_COMPRESSED_BYTES + 1]).status()).isEqualTo(413);
        assertThat(db.ingest.ingest(AUTH, "gzip", "not gzip".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(400);
        assertThat(db.ingest.ingest(AUTH, "br", new byte[10]).status()).isEqualTo(415);
    }

    @Test void moreThan5000EntriesIs413() throws Exception {
        List<AgentProtocol.LogEntry> many = new ArrayList<>();
        for (int i = 0; i < 5001; i++) many.add(entry("2026-11-23T01:00:00Z", "a", "x"));
        var outcome = db.send(null, "c1", many);
        assertThat(outcome.status()).isEqualTo(413);
        assertThat(outcome.body()).containsEntry("code", "LOG_BATCH_TOO_LARGE");
    }

    @Test void longLineIsClippedTo16KiBAndMarkedTruncated() throws Exception {
        String longLine = "가".repeat(10_000); // 30,000 바이트
        assertThat(db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", longLine))).status()).isEqualTo(200);
        String stored = db.lines("v1/2026-11-23/s7/CONTAINER/a/01-1.log.gz").getFirst().message();
        assertThat(stored).endsWith("…[잘림]");
        String body = stored.substring(0, stored.length() - " …[잘림]".length());
        assertThat(body.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(16 * 1024);
        assertThat(body).matches("가+");
    }

    @Test void invalidContainerNameForPathTraversalIsRejectedWithIndex() throws Exception {
        for (String name : List.of("../../etc", "a/b", ".hidden", "", "a\\b", "x".repeat(129))) {
            var outcome = db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "ok", "fine"), entry("2026-11-23T01:00:00Z", name, "evil")));
            assertThat(outcome.status()).as(name).isEqualTo(400);
            assertThat(outcome.body()).containsEntry("code", "LOG_ENTRY_INVALID").containsEntry("index", 1);
        }
        assertThat(Files.exists(root.resolve("v1"))).isFalse();
        assertThat(db.streams.find(7, "journal")).isEmpty();
    }

    @Test void secretsAndPiiAreMaskedAtIngestionAndPiiCanBeTurnedOff() throws Exception {
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "login password=hunter2 rrn=900101-1234567 card 4111-1111-1111-1111 tel 010-1234-5678")));
        String masked = db.lines("v1/2026-11-23/s7/CONTAINER/a/01-1.log.gz").getFirst().message();
        assertThat(masked).doesNotContain("hunter2", "900101-1234567", "4111-1111-1111-1111", "1234-5678")
            .contains("******-*******", "****-****-****-1111", "010-****-5678");
        db.setting(LogSettingsService.PII_ENABLED, "false");
        db.send("c1", "c2", List.of(entry("2026-11-23T01:00:01Z", "a", "token=abc tel 010-1234-5678")));
        String second = db.lines("v1/2026-11-23/s7/CONTAINER/a/01-1.log.gz").get(1).message();
        assertThat(second).contains("010-1234-5678").doesNotContain("token=abc");
    }

    @Test void extraAdminPatternIsAppliedAtIngestion() throws Exception {
        db.setting(LogSettingsService.EXTRA_PATTERNS, "CUST-[0-9]{6}");
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "customer CUST-123456 paid")));
        assertThat(db.lines("v1/2026-11-23/s7/CONTAINER/a/01-1.log.gz").getFirst().message()).isEqualTo("customer *** paid");
    }

    @Test void highWatermarkReturns507AndDisabledIngestReturns503() throws Exception {
        db.store.overrideUsageForTest(90);
        var full = db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "x")));
        assertThat(full.status()).isEqualTo(507);
        assertThat(full.body()).containsEntry("code", "LOG_STORE_FULL").containsEntry("retryAfterSec", 300L);
        // r18 R4: 거부 사유와 시각을 서버별로 기억하고, 다음 배치가 저장되면 지운다.
        assertThat(db.ingest.lastRefusal(7L)).isNotNull();
        assertThat(db.ingest.lastRefusal(7L).code()).isEqualTo("LOG_STORE_FULL");
        assertThat(db.ingest.lastRefusal(7L).at()).isNotNull();
        assertThat(db.ingest.lastRefusal(8L)).isNull();
        db.store.overrideUsageForTest(10);
        assertThat(db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "x"))).status()).isEqualTo(200);
        assertThat(db.ingest.lastRefusal(7L)).isNull();
        db.setting(LogSettingsService.INGEST_ENABLED, "false");
        var off = db.send("c1", "c2", List.of(entry("2026-11-23T01:00:01Z", "a", "x")));
        assertThat(off.status()).isEqualTo(503);
        assertThat(off.body()).containsEntry("code", "LOG_INGEST_DISABLED");
        assertThat(db.ingest.shippingConfig(7, "ACTIVE").enabled()).isFalse();
    }

    @Test void perServerRateLimitReturns503WithRetryAfter() throws Exception {
        db.store.overrideUsageForTest(10);
        String big = "x".repeat(15_000);
        String cursor = null;
        int limited = 0;
        for (int batch = 0; batch < 3 && limited == 0; batch++) {
            List<AgentProtocol.LogEntry> rows = new ArrayList<>();
            for (int i = 0; i < 500; i++) rows.add(entry("2026-11-23T01:00:00Z", "a", big)); // 7.5 MB
            var outcome = db.send(cursor, "c" + batch, rows);
            if (outcome.status() == 503) {
                limited++;
                assertThat(outcome.body()).containsEntry("code", "LOG_RATE_LIMITED");
                assertThat((Long) outcome.body().get("retryAfterSec")).isPositive();
            } else {
                assertThat(outcome.status()).isEqualTo(200);
                cursor = "c" + batch;
            }
        }
        assertThat(limited).isEqualTo(1);
        db.clock.advanceMillis(3_000);
        List<AgentProtocol.LogEntry> rows = new ArrayList<>();
        for (int i = 0; i < 500; i++) rows.add(entry("2026-11-23T01:00:00Z", "a", big));
        assertThat(db.send(cursor, "after-wait", rows).status()).isEqualTo(200);
    }

    @Test void futureTimestampIsClampedToReceiveTime() throws Exception {
        db.send(null, "c1", List.of(entry("2027-01-01T00:00:00Z", "a", "from the future")));
        assertThat(db.segments.page(0, 10)).singleElement().satisfies(s -> assertThat(s.relPath()).startsWith("v1/2026-11-23/s7/CONTAINER/a/01-"));
    }

    @Test void gapIsRecordedEvenWithoutEntries() throws Exception {
        var gap = new AgentProtocol.LogGap(micros("2026-11-23T00:00:00Z"), micros("2026-11-23T00:30:00Z"), "LOCAL_ROTATED");
        var outcome = db.ingest.ingest(AUTH, "gzip", db.gzipJson(new AgentProtocol.LogBatch(1, "journal", null, "c1", gap, List.of())));
        assertThat(outcome.status()).isEqualTo(200);
        assertThat(db.gaps.overlapping(List.of(7L), null, java.time.LocalDateTime.parse("2026-11-22T23:00"), java.time.LocalDateTime.parse("2026-11-23T02:00"), 10))
            .singleElement().satisfies(g -> assertThat(g.reason()).isEqualTo("LOCAL_ROTATED"));
        var bad = new AgentProtocol.LogGap(micros("2026-11-23T00:00:00Z"), micros("2026-11-23T00:30:00Z"), "WHATEVER");
        assertThat(db.ingest.ingest(AUTH, "gzip", db.gzipJson(new AgentProtocol.LogBatch(1, "journal", "c1", "c2", bad, List.of()))).status()).isEqualTo(400);
    }

    @Test void backupRestoredRewoundCursorMakesAgentResendWithoutDuplicateLines() throws Exception {
        db.clock.set("2026-11-23T02:30:00Z");
        // 백업 시점: c1 까지 수락
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:01Z", "a", "one")));
        LogSegment atBackup = db.segments.findByPath("v1/2026-11-23/s7/CONTAINER/a/01-1.log.gz").orElseThrow();
        // 백업 뒤: c2, c3 수락, 다음 시간대 세그먼트도 새로 생김
        db.send("c1", "c2", List.of(entry("2026-11-23T01:20:00Z", "a", "two")));
        db.send("c2", "c3", List.of(entry("2026-11-23T02:05:00Z", "a", "three")));
        // DB 를 백업 시점으로 복원(세그먼트 파일은 지금 상태 그대로 남아 있다고 가정 — 더 나쁜 경우)
        db.jdbc.update("UPDATE log_stream SET cursor_value='c1' WHERE server_id=7");
        db.jdbc.update("UPDATE log_segment SET committed_length=?, line_count=1 WHERE id=?", atBackup.committedLength(), atBackup.id());
        db.jdbc.update("DELETE FROM log_segment WHERE rel_path='v1/2026-11-23/s7/CONTAINER/a/02-1.log.gz'");
        var report = db.reconciler.reconcile();
        assertThat(report.truncated()).isEqualTo(1);
        assertThat(report.quarantined()).isEqualTo(1);
        // 에이전트는 로컬 상태 c3 로 보내 409 → 서버 커서 c1 부터 다시 보낸다.
        var conflict = db.send("c3", "c4", List.of(entry("2026-11-23T02:10:00Z", "a", "four")));
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.body()).containsEntry("cursor", "c1");
        assertThat(db.send("c1", "c3", List.of(entry("2026-11-23T01:20:00Z", "a", "two"), entry("2026-11-23T02:05:00Z", "a", "three"))).status()).isEqualTo(200);
        assertThat(db.send("c3", "c4", List.of(entry("2026-11-23T02:10:00Z", "a", "four"))).status()).isEqualTo(200);
        assertThat(db.lines("v1/2026-11-23/s7/CONTAINER/a/01-1.log.gz")).extracting(LogStore.StoredLine::message).containsExactly("one", "two");
        assertThat(db.lines("v1/2026-11-23/s7/CONTAINER/a/02-1.log.gz")).extracting(LogStore.StoredLine::message).containsExactly("three", "four");
        assertThat(Files.exists(root.resolve("quarantine/v1/2026-11-23/s7/CONTAINER/a/02-1.log.gz"))).isTrue();
    }

    @Test void heartbeatShippingConfigFollowsRoleStateAndSetting() {
        var was = db.ingest.shippingConfig(7, "ACTIVE");
        assertThat(was.enabled()).isTrue();
        assertThat(was.streams()).containsExactly("journal");
        assertThat(was.maxEntries()).isEqualTo(5000);
        assertThat(was.maxBatchBytes()).isEqualTo(1048576);
        assertThat(db.ingest.shippingConfig(8, "ACTIVE").streams()).containsExactly("journal", "nginx-access", "nginx-error");
        assertThat(db.ingest.shippingConfig(7, "PENDING").enabled()).isFalse();
        assertThat(db.ingest.shippingConfig(99, "ACTIVE").enabled()).isFalse();
    }
}
