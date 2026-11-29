package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.LogTestDb.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.portfolio.deployops.domain.LogSegment;
import com.portfolio.deployops.dto.AgentProtocol;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** r18 독립 review 서버 측 지적(B1, 1, 2, 3, 5, 복원 사이드카, 손상 세그먼트) 회귀 시험. */
class LogReviewRegressionTest {
    @TempDir Path root;
    LogTestDb db;

    @BeforeEach void setUp() throws Exception { db = new LogTestDb(root); }

    // ---------------------------------------------------------------- B1 ReDoS

    /** 예전 key=value 정규식(결과 비교용). 짧은 입력에서만 쓴다. */
    static final Pattern OLD_KEY_VALUE = Pattern.compile(
        "(?i)\\b([A-Za-z0-9_.-]*(?:password|passwd|pwd|token|secret|private[_-]?key|gitlab\\.token|nexus\\.pass|DEPLOYOPS_DB_PASS)[A-Za-z0-9_.-]*\\s*[=:]\\s*)(\"[^\"]*\"|'[^']*'|[^\\s;&|]+)");

    static String oldKeyValue(String value) {
        var m = OLD_KEY_VALUE.matcher(value);
        StringBuilder out = new StringBuilder();
        while (m.find()) m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(m.group(1) + "***"));
        m.appendTail(out);
        return out.toString();
    }

    @Test void linearKeyValueMaskingMatchesTheOldRegexOnACorpus() {
        String[] corpus = {
            "password=abc", "DB_PASSWORD = 'x y'", "db.password: \"a b\" next", "a.token=1;b", "mytoken:  v|w", "token=", "token= ;x",
            "x.password=;secret=s2", "PRIVATE_KEY=k", "private-key:k2", "privatekey=k3", "gitlab.token=g", "nexus.pass=n", "deployops_db_pass=d",
            "..password=x", "-token=y", "pwd\t=\tz", "passwordless", "token \"quoted\"", "key=\"unterminated value", "secret='a'b", "id=1 password=2 token=3",
            "Password=X&token=Y", "url?access_token=abc&x=1", "tokens=1", "a-b.c_secret-d=e", "secret=  ", "pass word=x", "PASSWD:abc", "token=\"\""
        };
        SecretMaskingService service = new SecretMaskingService();
        for (String line : corpus) {
            // 다른 규칙(헤더·Bearer 등)이 끼지 않는 입력만 모았으므로 key=value 결과가 같아야 한다.
            assertThat(service.mask(line)).as(line).isEqualTo(oldKeyValue(line));
        }
    }

    @Test void linearPrivateKeyBlockAndPrecheckedRulesMatchTheOldRegexes() {
        Pattern oldBlock = Pattern.compile("-----BEGIN [^-]*PRIVATE KEY-----[\\s\\S]*?-----END [^-]*PRIVATE KEY-----", Pattern.CASE_INSENSITIVE);
        String[] corpus = {
            "a -----BEGIN RSA PRIVATE KEY-----\nMIIx\n-----END RSA PRIVATE KEY----- b",
            "-----begin private key-----x-----end private key-----y-----BEGIN PRIVATE KEY-----z",
            "-----BEGIN CERTIFICATE-----x-----END CERTIFICATE----- -----BEGIN EC PRIVATE KEY-----k-----END EC PRIVATE KEY-----",
            "-----BEGIN PRIVATE KEY----- no end", "-----BEGIN X-PRIVATE KEY-----a-----END PRIVATE KEY-----",
            "-----BEGIN PRIVATE KEY-----a-----END PUBLIC KEY-----b-----END PRIVATE KEY-----c",
            "-----BEGIN PRIVATE KEY----------END PRIVATE KEY-----"
        };
        SecretMaskingService service = new SecretMaskingService();
        for (String line : corpus) {
            assertThat(service.mask(line)).as(line).isEqualTo(oldBlock.matcher(line).replaceAll("***"));
        }
    }

    @Test @Timeout(20)
    void adversarialLinesAreMaskedInLinearTime() {
        LogMaskingService masking = new LogMaskingService(new SecretMaskingService());
        List<String> attacks = new ArrayList<>(List.of(
            "a.".repeat(8192), "a-".repeat(8192), "ab".repeat(8192), "password" + "a.".repeat(8000),
            "203.0.113.9 - - [23/Nov/2026:10:00:00 +0900] \"GET /" + "a.".repeat(3900) + " HTTP/1.1\" 404 153 \"-\" \"curl/8\"",
            "-----BEGIN PRIVATE KEY-----".repeat(600), "enc:v2:".repeat(2300), "https://a:".repeat(1600), "Bearer ".repeat(2300),
            "1".repeat(16000), "010-".repeat(4000), "-i ".repeat(5000)));
        for (String line : attacks) masking.mask(line, true, List.of()); // JIT 준비
        long start = System.nanoTime(), worst = 0;
        for (int round = 0; round < 20; round++) {
            for (String line : attacks) {
                long t = System.nanoTime();
                String masked = masking.mask(line, true, List.of());
                worst = Math.max(worst, System.nanoTime() - t);
                assertThat(masked).isNotNull().isNotEqualTo(LogMaskingService.TIMEOUT_MASK);
            }
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        // 12종 × 20회 = 240행(행마다 최대 16KiB). 예전 구현은 한 행에 2~6초였다(전체 시험과 함께 돌 때의 부하를 감안한 상한).
        assertThat(worst / 1_000_000).as("slowest adversarial line ms").isLessThan(300);
        assertThat(ms).as("240 adversarial lines took %d ms", ms).isLessThan(10_000);
    }

    @Test void exhaustedBudgetStoresAPlaceholderNeverTheUnmaskedLine() {
        LogMaskingService masking = new LogMaskingService(new SecretMaskingService());
        String line = "login password=hunter2 " + "x".repeat(5000);
        assertThat(masking.mask(line, true, List.of(), 1_000)).isEqualTo(LogMaskingService.TIMEOUT_MASK);
        assertThat(LogMaskingService.TIMEOUT_MASK).isEqualTo("[가림 처리 시간 초과로 생략]");
        assertThatThrownBy(() -> new SecretMaskingService().mask(line, 100)).isInstanceOf(SecretMaskingService.BudgetExceededException.class);
    }

    @Test void rateLimitIsCheckedBeforeMaskingSoAThrottledBatchCostsNoMaskingCpu() throws Exception {
        String big = "x".repeat(15_000);
        String cursor = null;
        for (int batch = 0; batch < 2; batch++) {
            List<AgentProtocol.LogEntry> rows = new ArrayList<>();
            for (int i = 0; i < 500; i++) rows.add(entry("2026-11-23T01:00:00Z", "a", big));
            assertThat(db.send(cursor, "c" + batch, rows).status()).isEqualTo(200);
            cursor = "c" + batch;
        }
        clearInvocations(db.masking);
        List<AgentProtocol.LogEntry> rows = new ArrayList<>();
        for (int i = 0; i < 500; i++) rows.add(entry("2026-11-23T01:00:00Z", "a", big));
        var limited = db.send(cursor, "c9", rows);
        assertThat(limited.status()).isEqualTo(503);
        assertThat(limited.body()).containsEntry("code", "LOG_RATE_LIMITED");
        verify(db.masking, never()).mask(anyString(), anyBoolean(), any());
        // 커서가 어긋난 배치도 마스킹 전에 409
        assertThat(db.send("stale", "c10", List.of(entry("2026-11-23T01:00:00Z", "a", "x"))).status()).isEqualTo(409);
        verify(db.masking, never()).mask(anyString(), anyBoolean(), any());
    }

    @Test @Timeout(15)
    void busyStreamLockReturns503InsteadOfQueueingTomcatThreads() throws Exception {
        var field = LogIngestService.class.getDeclaredField("streamLocks");
        field.setAccessible(true);
        @SuppressWarnings("unchecked") Map<String, ReentrantLock> locks = (Map<String, ReentrantLock>) field.get(db.ingest);
        ReentrantLock lock = locks.computeIfAbsent("7|journal", k -> new ReentrantLock());
        CountDownLatch held = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread holder = new Thread(() -> { lock.lock(); held.countDown(); try { release.await(); } catch (InterruptedException ignored) { } finally { lock.unlock(); } });
        holder.start();
        held.await();
        try {
            var busy = db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "x")));
            assertThat(busy.status()).isEqualTo(503);
            assertThat(busy.body()).containsEntry("code", "LOG_STREAM_BUSY").containsEntry("retryAfterSec", 5L);
        } finally {
            release.countDown();
            holder.join();
        }
        assertThat(db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "x"))).status()).isEqualTo(200);
    }

    // ---------------------------------------------------------------- 5 상태 코드

    @Test void missingOrUnboundServerIs401NotTheOldDeploy404() throws Exception {
        when(db.agents.authenticateBound("Bearer gone")).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "서버를 찾을 수 없습니다."));
        var outcome = db.send("Bearer gone", "journal", null, "c1", List.of());
        assertThat(outcome.status()).isEqualTo(401);
        assertThat(outcome.body()).containsEntry("code", "UNAUTHORIZED");
        when(db.agents.authenticateBound("Bearer odd")).thenThrow(new IllegalStateException("db"));
        assertThat(db.send("Bearer odd", "journal", null, "c1", List.of()).status()).isEqualTo(401);
    }

    @Test void nginxBacklogFromSevenDaysAgoLandsInItsOwnHourSegment() throws Exception {
        // 서버 시각 2026-11-23T01:30Z, 장애 뒤 밀린 access 로그 줄은 6일 23시간 전 시각을 가진다.
        var old = new AgentProtocol.LogEntry(micros("2026-11-16T02:15:30Z"), null, null, null, null, null, null, "GET /old 200", null);
        var recent = new AgentProtocol.LogEntry(micros("2026-11-23T01:29:00Z"), null, null, null, null, null, null, "GET /new 200", null);
        assertThat(db.send(WEB_AUTH, "nginx-access", null, "393221:200", List.of(old, recent)).status()).isEqualTo(200);
        assertThat(db.lines("v1/2026-11-16/s8/NGINX_ACCESS/-/02-1.log.gz")).extracting(LogStore.StoredLine::message).containsExactly("GET /old 200");
        assertThat(db.lines("v1/2026-11-23/s8/NGINX_ACCESS/-/01-1.log.gz")).extracting(LogStore.StoredLine::message).containsExactly("GET /new 200");
        // 그 시간대가 이미 봉인됐으면 같은 시간대의 다음 seq 로
        db.retention.sealDue();
        var later = new AgentProtocol.LogEntry(micros("2026-11-16T02:40:00Z"), null, null, null, null, null, null, "GET /late 200", null);
        assertThat(db.send(WEB_AUTH, "nginx-access", "393221:200", "393221:300", List.of(later)).status()).isEqualTo(200);
        assertThat(db.lines("v1/2026-11-16/s8/NGINX_ACCESS/-/02-2.log.gz")).extracting(LogStore.StoredLine::message).containsExactly("GET /late 200");
    }

    // ---------------------------------------------------------------- 3 label 확인

    @Test void labelsNotMatchingTheServersDeployTargetsAreStoredUnlabelledAndCounted() throws Exception {
        var foreign = new AgentProtocol.LogEntry(micros("2026-11-23T01:00:00Z"), "a", 99L, 5L, "PROD", "WAS", "out", "foreign", null);
        var wrongComponent = new AgentProtocol.LogEntry(micros("2026-11-23T01:00:01Z"), "b", 12L, 77L, "PROD", "WAS", "out", "comp", null);
        assertThat(db.send(null, "c1", List.of(foreign, wrongComponent)).status()).isEqualTo(200);
        LogSegment a = db.segments.findByPath("v1/2026-11-23/s7/CONTAINER/a/01-1.log.gz").orElseThrow();
        assertThat(a.projectId()).isNull();
        assertThat(a.componentId()).isNull();
        LogSegment b = db.segments.findByPath("v1/2026-11-23/s7/CONTAINER/b/01-1.log.gz").orElseThrow();
        assertThat(b.projectId()).isEqualTo(12L);
        assertThat(b.componentId()).as("12 의 배포 단위가 아닌 k 는 버린다").isNull();
        assertThat(db.ingest.unlabelledCount(7)).isEqualTo(1);
        assertThat(db.tail.tail(7, "CONTAINER", l -> Long.valueOf(99).equals(l.projectId()), 0, 10)).isEmpty();
    }

    @Test void containerNameReusedByAnotherProjectInTheSameHourGetsItsOwnSegment() throws Exception {
        var first = new AgentProtocol.LogEntry(micros("2026-11-23T01:00:00Z"), "web-1", 12L, 31L, "PROD", "WAS", "out", "old project", null);
        var second = new AgentProtocol.LogEntry(micros("2026-11-23T01:10:00Z"), "web-1", 13L, null, "PROD", "WAS", "out", "new project", null);
        assertThat(db.send(null, "c1", List.of(first, second)).status()).isEqualTo(200);
        var again = new AgentProtocol.LogEntry(micros("2026-11-23T01:20:00Z"), "web-1", 12L, 31L, "PROD", "WAS", "out", "old again", null);
        assertThat(db.send("c1", "c2", List.of(again)).status()).isEqualTo(200);
        LogSegment one = db.segments.findByPath("v1/2026-11-23/s7/CONTAINER/web-1/01-1.log.gz").orElseThrow();
        LogSegment two = db.segments.findByPath("v1/2026-11-23/s7/CONTAINER/web-1/01-2.log.gz").orElseThrow();
        assertThat(List.of(one.projectId(), two.projectId())).containsExactlyInAnyOrder(12L, 13L);
        LogSegment project12 = one.projectId() == 12L ? one : two;
        assertThat(db.lines(project12.relPath())).extracting(LogStore.StoredLine::message).containsExactly("old project", "old again");
    }

    // ---------------------------------------------------------------- 2 링버퍼 상한

    @Test void tailBufferHasGlobalAndPerServerBoundsWithLruEviction() {
        LogTailBuffer buffer = new LogTailBuffer(10_000, 5, 3);
        for (int i = 0; i < 10; i++) buffer.add(7, "CONTAINER", "c" + i, null, List.of(new LogStore.StoredLine(1, "out", "x".repeat(100))));
        assertThat(buffer.ringCount()).as("서버당 3개").isEqualTo(3);
        assertThat(buffer.tail(7, "CONTAINER", l -> true, 0, 100)).extracting(LogTailBuffer.TailLine::containerName).containsExactly("c7", "c8", "c9");
        for (int s = 1; s <= 6; s++) buffer.add(100 + s, "CONTAINER", "z", null, List.of(new LogStore.StoredLine(1, "out", "y")));
        assertThat(buffer.ringCount()).as("전체 5개").isEqualTo(5);
        buffer.add(200, "CONTAINER", "big", null, List.of(new LogStore.StoredLine(1, "out", "b".repeat(9_000))));
        assertThat(buffer.totalChars()).isLessThanOrEqualTo(10_000);
        assertThat(buffer.tail(200, "CONTAINER", l -> true, 0, 10)).hasSize(1);
    }

    // ---------------------------------------------------------------- 1 다운로드 슬롯

    @Test void downloadSlotIsReleasedEvenWhenOpeningTheResponseFails() throws Exception {
        var projects = mock(ProjectService.class);
        var query = new LogQueryService(projects, db.servers, db.agents, db.segments, db.streams, db.gaps, db.store, db.tail,
            db.settings, mock(AuditLogService.class), mock(RemoteDeployService.class));
        var operator = LogQueryServiceTest.user(1L, com.portfolio.deployops.domain.UserRole.OPERATOR);
        var request = new LogQueryService.SearchQuery(null, null, null, null, null, null, null, "", true, 0);
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> query.download(request, operator, name -> { throw new java.io.IOException("client gone"); }))
                .isInstanceOf(java.io.IOException.class);
        }
        assertThat(query.availableDownloadSlots()).isEqualTo(2);
        // 컨트롤러는 동기 쓰기(StreamingResponseBody·비동기 30초 제한 없음)
        var method = com.portfolio.deployops.controller.LogApiController.class.getMethod("download", Long.class, Long.class, String.class,
            String.class, String.class, String.class, String.class, String.class, boolean.class,
            com.portfolio.deployops.config.SecurityUserDetails.class, jakarta.servlet.http.HttpServletResponse.class);
        assertThat(method.getReturnType()).isEqualTo(void.class);
    }

    // ---------------------------------------------------------------- 복원 사이드카·손상 세그먼트

    @Test void staleSidecarOnAnUnsealedRowIsRemovedAndAppendingContinues() throws Exception {
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "one")));
        String rel = "v1/2026-11-23/s7/CONTAINER/a/01-1.log.gz";
        Files.writeString(root.resolve(rel + ".sha256"), "0".repeat(64) + "  01-1.log.gz\n");
        assertThat(db.reconciler.reconcile().staleSidecars()).isEqualTo(1);
        assertThat(Files.exists(root.resolve(rel + ".sha256"))).isFalse();
        Files.writeString(root.resolve(rel + ".sha256"), "0".repeat(64) + "  01-1.log.gz\n"); // 재기동 없이 생긴 경우도
        assertThat(db.send("c1", "c2", List.of(entry("2026-11-23T01:00:01Z", "a", "two"))).status()).isEqualTo(200);
        assertThat(db.lines(rel)).extracting(LogStore.StoredLine::message).containsExactly("one", "two");
    }

    @SuppressWarnings("unchecked")
    @Test void hashMismatchedSealedSegmentIsDamagedAndSearchSkipsItWithANote() throws Exception {
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "a", "kept"), entry("2026-11-23T01:00:00Z", "b", "tampered")));
        db.clock.set("2026-11-23T03:00:00Z");
        db.retention.sealDue();
        Path tampered = root.resolve("v1/2026-11-23/s7/CONTAINER/b/01-1.log.gz");
        byte[] bytes = Files.readAllBytes(tampered);
        bytes[bytes.length - 9] ^= 0x55; // 같은 길이, 다른 내용
        Files.write(tampered, bytes);
        assertThat(db.reconciler.reconcile().damaged()).isEqualTo(1);
        assertThat(db.segments.findByPath("v1/2026-11-23/s7/CONTAINER/b/01-1.log.gz").orElseThrow().state()).isEqualTo(LogSegment.STATE_DAMAGED);

        var projects = mock(ProjectService.class);
        var query = new LogQueryService(projects, db.servers, db.agents, db.segments, db.streams, db.gaps, db.store, db.tail,
            db.settings, mock(AuditLogService.class), mock(RemoteDeployService.class));
        query.setClock(db.clock);
        var operator = LogQueryServiceTest.user(1L, com.portfolio.deployops.domain.UserRole.OPERATOR);
        Map<String, Object> result = query.search(new LogQueryService.SearchQuery(null, null, null, null, null,
            "2026-11-23T09:00", "2026-11-23T11:00", "", true, 100), operator);
        assertThat((List<Map<String, Object>>) result.get("rows")).extracting(r -> r.get("message")).containsExactly("kept");
        assertThat(result.get("skippedSegments")).isEqualTo(1);
        assertThat((String) result.get("skippedNote")).contains("1개는 건너뛰었습니다");
        var out = new java.io.ByteArrayOutputStream();
        query.download(new LogQueryService.SearchQuery(null, null, null, null, null, "2026-11-23T09:00", "2026-11-23T11:00", "", true, 0),
            operator, name -> out);
        String text = new String(new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(out.toByteArray())).readAllBytes(),
            java.nio.charset.StandardCharsets.UTF_8);
        assertThat(text).contains("kept", "1개는 건너뛰었습니다").doesNotContain("tampered");
    }
}
