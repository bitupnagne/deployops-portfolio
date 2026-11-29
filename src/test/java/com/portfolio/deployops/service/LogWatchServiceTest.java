package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.deployops.domain.LogWatchIncident;
import com.portfolio.deployops.dto.AgentProtocol;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** r19 AI 로그 감시 주기: 커서(재시작·지연·중복 없음), 묶기, 규칙·AI 판정, 실행 표식, 보관 삭제. */
class LogWatchServiceTest {
    @TempDir Path root;
    LogWatchTestKit kit;

    @BeforeEach
    void setUp() throws Exception {
        kit = new LogWatchTestKit(root);
        kit.enable("2026-11-23T01:00:00");
    }

    @AfterEach
    void tearDown() { kit.close(); }

    private List<LogWatchIncident> incidents() {
        return kit.db.jdbc.queryForList("SELECT id FROM log_watch_incident ORDER BY id", Long.class).stream()
            .map(id -> kit.repository.findById(id).orElseThrow()).toList();
    }

    @Test
    @DisplayName("스택트레이스는 앞뒤 문맥과 함께 한 사건이 되고, 다시 돌려도 같은 줄을 두 번 세지 않는다")
    void stackBecomesOneIncidentAndIsNotCountedTwice() throws Exception {
        List<AgentProtocol.LogEntry> rows = new ArrayList<>();
        rows.add(LogWatchTestKit.line("2026-11-23T01:29:00.000Z", "INFO 요청 시작 /orders/1"));
        rows.addAll(LogWatchTestKit.stack("2026-11-23T01:29:01.000Z", "A-1001"));
        rows.add(LogWatchTestKit.line("2026-11-23T01:29:01.500Z", "INFO 다음 요청"));
        assertThat(kit.sendWas(rows).status()).isEqualTo(200);

        LogWatchService.CycleResult first = kit.watch.runCycle();
        assertThat(first.status()).isEqualTo("OK");
        assertThat(first.incidentsNew()).isEqualTo(1);
        LogWatchIncident incident = incidents().getFirst();
        assertThat(incident.occurrenceCount()).isEqualTo(1);
        assertThat(incident.projectId()).isEqualTo(12L);
        assertThat(incident.environment()).isEqualTo("PROD");
        assertThat(incident.exceptionClass()).isEqualTo("java.sql.SQLException");
        assertThat(incident.excerpt()).contains("요청 시작", "OrderService.find", "... 12 more", "다음 요청");
        assertThat(incident.excerpt()).doesNotContain("hunter2");
        assertThat(incident.judgeSource()).isEqualTo(LogWatchIncident.SOURCE_RULE);
        assertThat(incident.judgeNote()).contains("AI 판단 꺼짐");
        assertThat(incident.verdict()).isEqualTo(LogWatchIncident.ERROR);
        assertThat(incident.searchHint()).isEqualTo("java.sql.SQLException");

        LogWatchService.CycleResult second = kit.watch.runCycle();
        assertThat(second.lines()).isZero();
        assertThat(incidents().getFirst().occurrenceCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("주문 번호만 다른 같은 오류는 한 사건으로 묶이고, 재시작한 감시도 커서부터 이어 읽는다")
    void sameErrorWithDifferentIdsIsGroupedAndRestartResumesFromCursor() throws Exception {
        kit.sendWas(LogWatchTestKit.stack("2026-11-23T01:29:01.000Z", "A-1001"));
        kit.watch.runCycle();
        kit.sendWas(LogWatchTestKit.stack("2026-11-23T01:29:20.000Z", "A-2002"));
        kit.db.clock.set("2026-11-23T01:31:00Z");

        kit.watch.shutdown();                          // 앱 종료: 실행 표식을 놓는다
        LogWatchService restarted = kit.newWatch();   // 앱 재시작: 메모리 상태 없이 DB 커서만 남음
        LogWatchService.CycleResult result = restarted.runCycle();
        assertThat(result.incidentsNew()).isZero();
        assertThat(result.incidentsUpdated()).isEqualTo(1);
        assertThat(incidents()).hasSize(1);
        assertThat(incidents().getFirst().occurrenceCount()).isEqualTo(2);
        assertThat(restarted.runCycle().lines()).isZero();
        assertThat(incidents().getFirst().occurrenceCount()).isEqualTo(2);
    }

    @Test
    @DisplayName("한 주기 줄 수 상한에 걸리면 member 중간 위치(줄 수)를 남기고 다음 주기에 나머지를 읽는다")
    void lineCapStopsMidMemberAndContinuesWithoutDuplicates() throws Exception {
        kit.watchSetting(LogWatchSettingsService.MAX_LINES, "1000");
        List<AgentProtocol.LogEntry> rows = new ArrayList<>();
        for (int i = 0; i < 1500; i++) {
            String ts = String.format("2026-11-23T01:2%d:%02d.%03dZ", 5 + i / 600, (i / 10) % 60, i % 1000);
            rows.add(LogWatchTestKit.line(ts, i == 1200 ? "FATAL 결제 모듈 초기화 실패" : "INFO 정상 처리 " + i));
        }
        assertThat(kit.sendWas(rows).status()).isEqualTo(200);

        LogWatchService.CycleResult first = kit.watch.runCycle();
        assertThat(first.lines()).isEqualTo(1000);
        assertThat(first.lineCapHit()).isTrue();
        assertThat(first.status()).isEqualTo("LAGGING");
        assertThat(incidents()).isEmpty();

        LogWatchService.CycleResult second = kit.watch.runCycle();
        assertThat(second.lines()).isEqualTo(500);
        assertThat(second.lineCapHit()).isFalse();
        assertThat(incidents()).hasSize(1);
        assertThat(incidents().getFirst().normalizedText()).contains("FATAL 결제 모듈 초기화 실패");
        assertThat(kit.watch.runCycle().lines()).isZero();
        assertThat(incidents().getFirst().occurrenceCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("따라잡기 한도보다 오래된 로그는 판단하지 않고 감시 지연으로 남긴다")
    void linesOlderThanCatchUpAreSkippedAndReportedAsLag() throws Exception {
        kit.watchSetting(LogWatchSettingsService.MAX_CATCHUP_MINUTES, "10");
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:10:00.000Z", "ERROR 오래된 오류"),
            LogWatchTestKit.line("2026-11-23T01:29:00.000Z", "ERROR 최근 오류")));
        LogWatchService.CycleResult result = kit.watch.runCycle();
        assertThat(result.skippedLines()).isEqualTo(1);
        assertThat(result.status()).isEqualTo("LAGGING");
        assertThat(result.message()).contains("감시 지연");
        assertThat(result.lagSec()).isGreaterThanOrEqualTo(600);
        assertThat(incidents()).extracting(LogWatchIncident::normalizedText).containsExactly("ERROR 최근 오류");
        var run = kit.repository.latestRun().orElseThrow();
        assertThat(run.status()).isEqualTo("LAGGING");
        assertThat(run.skippedLines()).isEqualTo(1);
    }

    @Test
    @DisplayName("감시를 켜기 전의 로그는 범위 밖이라 세지도 지연으로 보지도 않는다")
    void linesBeforeStartAreOutOfScope() throws Exception {
        kit.watchSetting(LogWatchSettingsService.STARTED_AT, "2026-11-23T01:28:00");
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:27:00.000Z", "ERROR 켜기 전"),
            LogWatchTestKit.line("2026-11-23T01:29:00.000Z", "ERROR 켠 뒤")));
        LogWatchService.CycleResult result = kit.watch.runCycle();
        assertThat(result.skippedLines()).isZero();
        assertThat(result.status()).isEqualTo("OK");
        assertThat(incidents()).extracting(LogWatchIncident::normalizedText).containsExactly("ERROR 켠 뒤");
    }

    private long[] cursorAndCommitted(String hourStart) {
        return kit.db.jdbc.queryForObject("SELECT c.processed_length,c.skip_lines,s.committed_length FROM log_segment s"
                + " JOIN log_watch_cursor c ON c.segment_id=s.id WHERE s.hour_start=?",
            (r, n) -> new long[] {r.getLong(1), r.getLong(2), r.getLong(3)}, LocalDateTime.parse(hourStart));
    }

    @Test
    @DisplayName("R4: 따라잡기 한도보다 오래 멈춘 동안 조용한 세그먼트에 덧붙은 줄은 다음 주기에 건너뛴 줄·감시 지연으로 남고 커서는 끝까지 간다")
    void quietSegmentAfterLongStopIsReportedAsLag() throws Exception {
        kit.watchSetting(LogWatchSettingsService.MAX_CATCHUP_MINUTES, "1");
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:29:30.000Z", "INFO 정상 처리")));
        LogWatchService.CycleResult before = kit.watch.runCycle();
        assertThat(before.status()).isEqualTo("OK");
        assertThat(before.lines()).isEqualTo(1);

        // Deploy 가 2분 30초 멈춘 사이의 오류 2줄이 다시 뜬 뒤 같은 세그먼트에 덧붙는다. 그 뒤 새 줄은 없다.
        kit.db.clock.set("2026-11-23T01:32:30Z");
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:30:10.000Z", "ERROR 멈춘 사이 오류 1"),
            LogWatchTestKit.line("2026-11-23T01:30:20.000Z", "ERROR 멈춘 사이 오류 2")));
        LogWatchService.CycleResult after = kit.watch.runCycle();
        assertThat(after.skippedLines()).isEqualTo(2);
        assertThat(after.status()).isEqualTo("LAGGING");
        assertThat(after.lagSec()).isGreaterThanOrEqualTo(60);
        assertThat(after.message()).contains("감시 지연", "2줄");
        assertThat(incidents()).isEmpty();
        var run = kit.repository.latestRun().orElseThrow();
        assertThat(run.skippedLines()).isEqualTo(2);
        assertThat(run.lagSec()).isGreaterThanOrEqualTo(60);
        long[] cursor = cursorAndCommitted("2026-11-23T01:00:00");
        assertThat(cursor[0]).isEqualTo(cursor[2]);
        assertThat(cursor[1]).isZero();

        LogWatchService.CycleResult next = kit.watch.runCycle();   // 한 번만 센다
        assertThat(next.skippedLines()).isZero();
        assertThat(next.lines()).isZero();
        assertThat(next.status()).isEqualTo("OK");
    }

    @Test
    @DisplayName("R4: 줄이 덧붙은 뒤 시간이 지나 봉인된 세그먼트도 건너뛴 줄로 남긴다(영영 빠지지 않는다)")
    void sealedSegmentWithUnreadTailIsReportedAsLag() throws Exception {
        kit.watchSetting(LogWatchSettingsService.STARTED_AT, "2026-11-23T00:00:00");
        kit.db.clock.set("2026-11-23T00:55:00Z");
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T00:50:00.000Z", "INFO 정상 처리")));
        assertThat(kit.watch.runCycle().lines()).isEqualTo(1);

        kit.db.clock.set("2026-11-23T01:00:30Z");
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T00:58:00.000Z", "ERROR 멈추기 직전 오류"),
            LogWatchTestKit.line("2026-11-23T00:58:01.000Z", "ERROR 멈추기 직전 오류 2"),
            LogWatchTestKit.line("2026-11-23T00:58:02.000Z", "INFO 그다음")));
        // 감시가 돌지 못한 채(앱 정지) 시간이 지나 그 세그먼트가 봉인된다.
        kit.db.clock.set("2026-11-23T02:15:00Z");
        assertThat(kit.db.retention.sealDue()).isEqualTo(1);
        assertThat(kit.db.jdbc.queryForObject("SELECT sealed FROM log_segment WHERE hour_start=?", Boolean.class,
            LocalDateTime.parse("2026-11-23T00:00:00"))).isTrue();

        LogWatchService.CycleResult result = kit.watch.runCycle();
        assertThat(result.skippedLines()).isEqualTo(3);
        assertThat(result.lines()).isEqualTo(3);       // 커서 뒤 줄 수는 읽어서 센다(줄 상한 안)
        assertThat(result.status()).isEqualTo("LAGGING");
        assertThat(result.message()).contains("감시 지연");
        assertThat(incidents()).isEmpty();
        long[] cursor = cursorAndCommitted("2026-11-23T00:00:00");
        assertThat(cursor[0]).isEqualTo(cursor[2]);
        assertThat(cursor[1]).isZero();
        assertThat(kit.watch.runCycle().skippedLines()).isZero();
    }

    @Test
    @DisplayName("R4: 처음 보는 오래된 세그먼트는 읽지 않고 줄 수만 건너뛴 줄로 세고, 감시 시작 기준에 걸친 세그먼트는 기준 이후 줄만 센다")
    void unseenOldSegmentsAreCountedWithoutReading() throws Exception {
        kit.watchSetting(LogWatchSettingsService.STARTED_AT, "2026-11-23T02:05:00");
        kit.watchSetting(LogWatchSettingsService.MAX_CATCHUP_MINUTES, "10");
        kit.db.clock.set("2026-11-23T03:40:00Z");
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T02:00:00.000Z", "ERROR 켜기 전"),
            LogWatchTestKit.line("2026-11-23T02:10:00.000Z", "ERROR 켠 뒤 1"),
            LogWatchTestKit.line("2026-11-23T02:20:00.000Z", "ERROR 켠 뒤 2")));
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T03:05:00.000Z", "ERROR 다음 시간 1"),
            LogWatchTestKit.line("2026-11-23T03:06:00.000Z", "ERROR 다음 시간 2")));
        assertThat(kit.db.jdbc.queryForObject("SELECT COUNT(*) FROM log_segment", Integer.class)).isEqualTo(2);

        LogWatchService.CycleResult result = kit.watch.runCycle();
        assertThat(result.skippedLines()).isEqualTo(4);   // 02시 세그먼트 2줄(기준 전 1줄 제외) + 03시 세그먼트 2줄
        assertThat(result.lines()).isEqualTo(3);          // 03시 세그먼트는 읽지 않았다
        assertThat(result.segments()).isEqualTo(1);
        assertThat(result.status()).isEqualTo("LAGGING");
        assertThat(incidents()).isEmpty();
        for (String hour : List.of("2026-11-23T02:00:00", "2026-11-23T03:00:00")) {
            long[] cursor = cursorAndCommitted(hour);
            assertThat(cursor[0]).isEqualTo(cursor[2]);
        }
        assertThat(kit.watch.runCycle().skippedLines()).isZero();

        // 보관 정리는 감시 시작 기준 이후 세그먼트의 커서를 지우지 않는다(지우면 다시 세게 된다).
        kit.db.clock.set("2026-11-25T00:00:00Z");
        assertThat(kit.watch.purge().cursors()).isZero();
        assertThat(kit.watch.runCycle().skippedLines()).isZero();
    }

    @Test
    @DisplayName("R2: Spring Boot 기본 형식(머리 줄 뒤 빈 줄)의 같은 예외 3번은 스레드 이름이 달라도 사건 1개·건수 3")
    void springBootBlankLineExceptionIsOneIncident() throws Exception {
        String[][] calls = {{"01:29:01", "io-8080-exec-10", "101"}, {"01:29:05", "nio-8080-exec-2", "102"}, {"01:29:09", "nio-8080-exec-7", "103"}};
        List<AgentProtocol.LogEntry> rows = new ArrayList<>();
        for (String[] c : calls) {
            String ts = "2026-11-23T" + c[0] + ".000Z";
            rows.add(LogWatchTestKit.line(ts, "2026-11-23T" + c[0] + ".866Z ERROR 1 --- [r7-fresh-service] [" + c[1]
                + "] com.portfolio.qa.Application                : 주문 조회 실패 order=" + c[2]));
            rows.add(LogWatchTestKit.line(ts, ""));
            rows.add(LogWatchTestKit.line(ts, "java.lang.IllegalStateException: order service failed for order " + c[2]));
            rows.add(LogWatchTestKit.line(ts, "\tat com.portfolio.qa.Application.boom(Application.java:34) ~[!/:1.0.0]"));
            rows.add(LogWatchTestKit.line(ts, "\tat java.base/java.lang.reflect.Method.invoke(Method.java:580) ~[na:na]"));
            rows.add(LogWatchTestKit.line(ts, ""));
        }
        rows.add(LogWatchTestKit.line("2026-11-23T01:29:12.000Z", "2026-11-23T01:29:12.000Z  INFO 1 --- [r7-fresh-service] [nio-8080-exec-1] com.portfolio.qa.Application : 정상"));
        assertThat(kit.sendWas(rows).status()).isEqualTo(200);
        kit.watch.runCycle();
        List<LogWatchIncident> found = incidents();
        assertThat(found).hasSize(1);
        LogWatchIncident incident = found.getFirst();
        assertThat(incident.occurrenceCount()).isEqualTo(3);
        assertThat(incident.exceptionClass()).isEqualTo("java.lang.IllegalStateException");
        assertThat(incident.normalizedText()).contains("com.portfolio.qa.Application", "주문 조회 실패").doesNotContain("exec");
        assertThat(incident.excerpt()).contains("주문 조회 실패 order=101", "IllegalStateException", "Application.boom");
    }

    @Test
    @DisplayName("R2: ERROR 머리 줄 + 빈 줄 + OutOfMemoryError 는 사건 1개이고 장애(규칙)다")
    void oomHeadAndErrorAreOneOutage() throws Exception {
        String ts = "2026-11-23T01:29:01.000Z";
        kit.sendWas(List.of(
            LogWatchTestKit.line(ts, "2026-11-23T01:29:01.906Z ERROR 1 --- [r7-fresh-service] [nio-8080-exec-6] com.portfolio.qa.Application : batch worker stopped"),
            LogWatchTestKit.line(ts, ""),
            LogWatchTestKit.line(ts, "java.lang.OutOfMemoryError: Java heap space"),
            LogWatchTestKit.line(ts, "\tat com.portfolio.qa.Application.oom(Application.java:46) ~[!/:1.0.0]"),
            LogWatchTestKit.line(ts, "")));
        kit.watch.runCycle();
        List<LogWatchIncident> found = incidents();
        assertThat(found).hasSize(1);
        assertThat(found.getFirst().verdict()).isEqualTo(LogWatchIncident.OUTAGE);
        assertThat(found.getFirst().exceptionClass()).isEqualTo("java.lang.OutOfMemoryError");
        assertThat(found.getFirst().occurrenceCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Nginx 5xx 가 1분에 기준 이상이면 장애(규칙) 사건 하나가 되고 그 분의 나머지는 건수로 더해진다")
    void nginx5xxSurgeBecomesOutage() throws Exception {
        kit.watchSetting(LogWatchSettingsService.HTTP_5XX_THRESHOLD, "20");
        List<AgentProtocol.LogEntry> rows = new ArrayList<>();
        for (int i = 0; i < 25; i++)
            rows.add(LogWatchTestKit.nginx(String.format("2026-11-23T01:29:%02d.000Z", i),
                "10.0.0.5 - - [23/Nov/2026:10:29:" + String.format("%02d", i) + " +0900] \"GET /api/pay/" + i + " HTTP/1.1\" 502 157 \"-\" \"curl\""));
        rows.add(LogWatchTestKit.nginx("2026-11-23T01:29:40.000Z", "10.0.0.5 - - [23/Nov/2026:10:29:40 +0900] \"GET / HTTP/1.1\" 200 10 \"-\" \"curl\""));
        assertThat(kit.sendWebAccess(rows).status()).isEqualTo(200);
        kit.watch.runCycle();
        List<LogWatchIncident> found = incidents();
        assertThat(found).hasSize(1);
        LogWatchIncident surge = found.getFirst();
        assertThat(surge.source()).isEqualTo("NGINX_ACCESS");
        assertThat(surge.verdict()).isEqualTo(LogWatchIncident.OUTAGE);
        assertThat(surge.occurrenceCount()).isEqualTo(25);
        assertThat(surge.excerpt()).contains("5xx 20건", "502");
        assertThat(surge.projectId()).isNull();
        assertThat(kit.notices).hasSize(1);   // AI 꺼짐 + 장애 4 → 알림 연결 지점 호출
        kit.watch.runCycle();
        assertThat(kit.notices).hasSize(1);   // 사건마다 한 번
    }

    @Test
    @DisplayName("AI 가 켜져 있으면 가짜 OpenAI 호환 서버의 JSON 판정을 쓰고 모델명을 남긴다")
    void aiJudgmentFromOpenAiCompatibleServer() throws Exception {
        try (var llm = new LogWatchTestKit.FakeLlm(body -> body.contains("SQLException")
            ? "<think>로그를 본다</think>{\"verdict\":\"OUTAGE\",\"severity\":5,\"reason\":\"DB 연결 거부로 주문 조회가 실패합니다.\",\"action\":[\"DB 상태 확인\",\"연결 풀 설정 확인\"]}"
            : "{}")) {
            kit.enableAi(llm);
            kit.sendWas(LogWatchTestKit.stack("2026-11-23T01:29:01.000Z", "A-1001"));
            LogWatchService.CycleResult result = kit.watch.runCycle();
            assertThat(result.aiCalls()).isEqualTo(1);
            assertThat(result.aiFailures()).isZero();
            assertThat(result.aiStatus()).isEqualTo("OK");
            LogWatchIncident incident = incidents().getFirst();
            assertThat(incident.judgeSource()).isEqualTo(LogWatchIncident.SOURCE_AI);
            assertThat(incident.verdict()).isEqualTo(LogWatchIncident.OUTAGE);
            assertThat(incident.severity()).isEqualTo(5);
            assertThat(incident.reason()).isEqualTo("DB 연결 거부로 주문 조회가 실패합니다.");
            assertThat(incident.actionItems()).isEqualTo("DB 상태 확인\n연결 풀 설정 확인");
            assertThat(incident.modelName()).isEqualTo("qwen-test-27b");
            assertThat(incident.aiPending()).isFalse();
            String request = llm.requests.getFirst();
            assertThat(request).contains("결제 API", "PROD", "지어내지 마세요", "한국어로만").doesNotContain("hunter2");
            assertThat(kit.notices).extracting(IncidentNotifier.Notice::judgeSource).containsExactly("AI");

            // 같은 오류가 재판단 간격 안에 다시 나오면 AI 를 다시 부르지 않는다.
            kit.sendWas(LogWatchTestKit.stack("2026-11-23T01:29:30.000Z", "A-2002"));
            assertThat(kit.watch.runCycle().aiCalls()).isZero();
            assertThat(llm.requests).hasSize(1);
        }
    }

    @Test
    @DisplayName("AI 답이 약속한 JSON 이 아니면 규칙 판정으로 대체하고 'AI 판단 없음'을 남긴다")
    void invalidAiAnswerFallsBackToRule() throws Exception {
        try (var llm = new LogWatchTestKit.FakeLlm(body -> "이 로그는 장애로 보입니다. 확인하세요.")) {
            kit.enableAi(llm);
            kit.sendWas(LogWatchTestKit.stack("2026-11-23T01:29:01.000Z", "A-1001"));
            LogWatchService.CycleResult result = kit.watch.runCycle();
            assertThat(result.aiCalls()).isEqualTo(1);
            assertThat(result.aiFailures()).isEqualTo(1);
            assertThat(result.aiStatus()).isEqualTo("FAIL");
            LogWatchIncident incident = incidents().getFirst();
            assertThat(incident.judgeSource()).isEqualTo(LogWatchIncident.SOURCE_RULE);
            assertThat(incident.judgeNote()).startsWith("AI 판단 없음").contains("JSON");
            assertThat(incident.verdict()).isEqualTo(LogWatchIncident.ERROR);
            assertThat(incident.aiPending()).isFalse();
        }
    }

    @Test
    @DisplayName("AI 서버에 연결할 수 없으면 한 번만 시도하고 남은 사건은 규칙 판정으로 둔다")
    void unreachableAiStopsAfterFirstFailure() throws Exception {
        try (var llm = new LogWatchTestKit.FakeLlm(body -> "{}")) {
            kit.enableAi(llm);
            llm.close();   // 포트는 남고 서버는 없음 → 연결 거부
            kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:29:00.000Z", "ERROR 첫째 오류"),
                LogWatchTestKit.line("2026-11-23T01:29:10.000Z", "FATAL 둘째 오류")));
            LogWatchService.CycleResult result = kit.watch.runCycle();
            assertThat(result.aiCalls()).isEqualTo(1);
            assertThat(incidents()).hasSize(2).allSatisfy(i -> {
                assertThat(i.judgeSource()).isEqualTo(LogWatchIncident.SOURCE_RULE);
                assertThat(i.judgeNote()).startsWith("AI 판단 없음");
                assertThat(i.aiPending()).isFalse();
            });
        }
    }

    @Test
    @DisplayName("AI 사용이 꺼져 있으면(AI 설정) 감시는 규칙만으로 돌고 AI 를 부르지 않는다")
    void watchRunsOnRulesWhenAiIsOff() throws Exception {
        kit.watchSetting(LogWatchSettingsService.AI_ENABLED, "true");
        kit.ai.put("ai.enabled", "false");
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:29:00.000Z", "java.lang.OutOfMemoryError: Java heap space")));
        LogWatchService.CycleResult result = kit.watch.runCycle();
        assertThat(result.aiStatus()).isEqualTo("OFF");
        LogWatchIncident incident = incidents().getFirst();
        assertThat(incident.verdict()).isEqualTo(LogWatchIncident.OUTAGE);
        assertThat(incident.severity()).isEqualTo(5);
        assertThat(incident.judgeNote()).contains("AI 사용 꺼짐");
    }

    @Test
    @DisplayName("해결한 사건이 다시 나오면 새 사건으로 다시 열리고 알림 연결 지점이 다시 불린다")
    void resolvedIncidentReopens() throws Exception {
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:29:00.000Z", "java.lang.OutOfMemoryError: Java heap space")));
        kit.watch.runCycle();
        long id = incidents().getFirst().id();
        assertThat(kit.notices).hasSize(1);
        kit.repository.resolve(id, "관리자", LocalDateTime.parse("2026-11-23T01:30:00"));
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:29:50.000Z", "java.lang.OutOfMemoryError: Java heap space")));
        kit.watch.runCycle();
        LogWatchIncident reopened = kit.repository.findById(id).orElseThrow();
        assertThat(reopened.status()).isEqualTo(LogWatchIncident.STATUS_NEW);
        assertThat(reopened.reopenedCount()).isEqualTo(1);
        assertThat(reopened.resolvedBy()).isNull();
        assertThat(kit.notices).hasSize(2);
    }

    @Test
    @DisplayName("제외 패턴(전체·프로젝트)에 걸린 후보는 사건이 되지 않는다")
    void excludePatternsDropCandidates() throws Exception {
        kit.watchSetting(LogWatchSettingsService.EXCLUDE_PATTERNS, "ClientAbortException");
        kit.repository.saveRule(12, "", "무시할 오류", "관리자", LocalDateTime.parse("2026-11-23T01:00:00"));
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:29:00.000Z", "ERROR org.apache.catalina.connector.ClientAbortException: 끊김"),
            LogWatchTestKit.line("2026-11-23T01:29:05.000Z", "ERROR 무시할 오류 발생"),
            LogWatchTestKit.line("2026-11-23T01:29:10.000Z", "ERROR 진짜 오류")));
        kit.watch.runCycle();
        assertThat(incidents()).extracting(LogWatchIncident::normalizedText).containsExactly("ERROR 진짜 오류");
    }

    @Test
    @DisplayName("다른 인스턴스가 실행 표식을 쥐고 있으면 이 인스턴스는 건너뛴다")
    void leaseKeepsSingleRunner() throws Exception {
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:29:00.000Z", "ERROR 오류")));
        assertThat(kit.watch.runCycle().status()).isEqualTo("OK");
        LogWatchService other = kit.newWatch();
        assertThat(other.runCycle().status()).isEqualTo("SKIPPED");
        kit.db.clock.set("2026-11-23T01:40:00Z");   // 임대(5분) 만료 뒤에는 넘겨받는다
        assertThat(other.runCycle().status()).isNotEqualTo("SKIPPED");
    }

    @Test
    @DisplayName("보관 기간이 지난 사건·14일 지난 실행 기록·지워진 세그먼트의 커서를 지운다")
    void purgeRemovesExpiredRows() throws Exception {
        kit.sendWas(List.of(LogWatchTestKit.line("2026-11-23T01:29:00.000Z", "ERROR 오류")));
        kit.watch.runCycle();
        assertThat(kit.db.jdbc.queryForObject("SELECT COUNT(*) FROM log_watch_cursor", Integer.class)).isEqualTo(1);
        kit.db.jdbc.update("DELETE FROM log_segment");
        kit.db.clock.set("2026-11-23T02:00:00Z");
        LogWatchService.Purge early = kit.watch.purge();
        assertThat(early.incidents()).isZero();
        assertThat(early.cursors()).isEqualTo(1);
        kit.db.clock.set("2027-03-01T00:00:00Z");   // 기본 90일(로그 보관과 같음) 뒤
        LogWatchService.Purge late = kit.watch.purge();
        assertThat(late.incidents()).isEqualTo(1);
        assertThat(late.runs()).isGreaterThanOrEqualTo(1);
        assertThat(kit.watchSettings.effectiveRetentionDays()).isEqualTo(90);
        kit.watchSetting(LogWatchSettingsService.RETENTION_DAYS, "30");
        assertThat(kit.watchSettings.effectiveRetentionDays()).isEqualTo(30);
    }
}
