package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.LogTestDb.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.dto.AgentProtocol;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.server.ResponseStatusException;

class LogQueryServiceTest {
    @TempDir Path root;
    LogTestDb db;
    final ProjectService projects = mock(ProjectService.class);
    final AuditLogService audit = mock(AuditLogService.class);
    final RemoteDeployService remote = mock(RemoteDeployService.class);
    LogQueryService query;
    final SecurityUserDetails developer = user(21L, UserRole.DEVELOPER);
    final SecurityUserDetails operator = user(22L, UserRole.OPERATOR);
    Project shop;

    static SecurityUserDetails user(long id, UserRole role) {
        return new SecurityUserDetails(User.builder().id(id).loginId("u" + id).name("u" + id).role(role).build());
    }

    @BeforeEach void setUp() throws Exception {
        db = new LogTestDb(root);
        query = new LogQueryService(projects, db.servers, db.agents, db.segments, db.streams, db.gaps, db.store, db.tail, db.settings, audit, remote);
        query.setClock(db.clock);
        Server was = db.servers.findById(7L).orElseThrow();
        shop = Project.builder().id(12L).name("shop").serverGroups(List.of(ServerGroup.builder().id(1L).name("g").servers(List.of(was)).build())).build();
        when(projects.findByIdWithDetails(eq(12L), any())).thenReturn(shop);
        when(projects.findByIdWithDetails(eq(99L), any())).thenThrow(new AccessDeniedException("no"));
        when(remote.artifactTypeOf(any(), any())).thenReturn(ArtifactType.CONTAINER);
        when(db.agents.status(7L)).thenReturn(new HashMap<>(Map.of("registrationState", "ACTIVE", "readiness", Map.of("capabilities", List.of("logs-v1")))));
        when(db.agents.runtime(7L)).thenReturn(new AgentQueueService.RuntimeStatus(null, true, null));
        // 01:00Z(KST 10:00) 프로젝트 12 행, 01:20Z 다른 프로젝트(13) 행
        db.send(null, "c1", List.of(entry("2026-11-23T01:00:00Z", "shop-was", "Order 42 FAILED"), entry("2026-11-23T01:05:00Z", "shop-was", "ok")));
        db.send("c1", "c2", List.of(new AgentProtocol.LogEntry(LogTestDb.micros("2026-11-23T01:20:00Z"), "other-was", 13L, null, "PROD", "WAS", "out", "Order other FAILED", null)));
        db.ingest.ingest(LogTestDb.AUTH, "gzip", db.gzipJson(new AgentProtocol.LogBatch(1, "journal", "c2", "c3",
            new AgentProtocol.LogGap(LogTestDb.micros("2026-11-23T01:10:00Z"), LogTestDb.micros("2026-11-23T01:12:00Z"), "LOCAL_ROTATED"), List.of())));
    }

    LogQueryService.SearchQuery q(Long projectId, Long serverId, String source, String text, String from, String to) {
        return new LogQueryService.SearchQuery(projectId, serverId, source, null, null, from, to, text, true, 500);
    }

    @Test void developerNeedsAProjectAndCannotReadNginxHostLogs() {
        assertThatThrownBy(() -> query.search(q(null, null, null, "x", null, null), developer))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(403));
        assertThatThrownBy(() -> query.search(q(12L, null, "NGINX_ACCESS", "x", null, null), developer))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(403));
        assertThatThrownBy(() -> query.search(q(99L, null, null, "x", null, null), developer)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> query.search(q(12L, 8L, null, "x", null, null), developer))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(404));
        verify(audit, never()).recordCurrent(eq("LOG_SEARCH"), anyString(), anyString(), anyString(), any());
    }

    @Test void developerWithoutProjectSeesOnlyTheProjectPickerNotTheServerList() {
        when(projects.findVisibleActive(developer)).thenReturn(List.of(shop));
        Map<String, Object> view = query.streams(null, null, developer);
        assertThat((List<?>) view.get("servers")).isEmpty();
        assertThat(view.get("operator")).isEqualTo(false);
        assertThat((List<?>) view.get("projects")).hasSize(1);
        verify(db.agents, never()).status(anyLong());
    }

    @SuppressWarnings("unchecked")
    @Test void projectSearchReturnsOnlyThatProjectsLinesWithKstTimesAndGaps() {
        Map<String, Object> result = query.search(q(12L, null, null, "failed", "2026-11-23T10:00", "2026-11-23T10:30"), developer);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) result.get("rows");
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.get("message")).isEqualTo("Order 42 FAILED");
            assertThat(row.get("time")).isEqualTo("2026-11-23 10:00:00.000");
            assertThat(row.get("container")).isEqualTo("shop-was");
        });
        List<Map<String, Object>> gaps = (List<Map<String, Object>>) result.get("gaps");
        assertThat(gaps).singleElement().satisfies(gap -> {
            assertThat(gap.get("from")).isEqualTo("2026-11-23 10:10:00.000");
            assertThat(gap.get("reason")).isEqualTo("LOCAL_ROTATED");
        });
        assertThat(result.get("truncated")).isEqualTo(false);
        verify(audit).recordCurrent(eq("LOG_SEARCH"), eq("LOG"), eq("12"), contains("q=failed"), eq(AuditResult.SUCCESS));
    }

    @SuppressWarnings("unchecked")
    @Test void kstBoundaryExcludesLinesOutsideTheRangeAndCaseSensitivityIsHonoured() {
        Map<String, Object> early = query.search(q(null, null, null, "", "2026-11-23T10:01", "2026-11-23T10:30"), operator);
        assertThat((List<Map<String, Object>>) early.get("rows")).extracting(r -> r.get("message")).containsExactly("ok", "Order other FAILED");
        var sensitive = new LogQueryService.SearchQuery(null, null, null, null, null, "2026-11-23T10:00", "2026-11-23T10:30", "failed", false, 500);
        assertThat((List<?>) query.search(sensitive, operator).get("rows")).isEmpty();
        var limited = new LogQueryService.SearchQuery(null, null, null, null, null, "2026-11-23T09:00", "2026-11-23T11:00", "", true, 1);
        Map<String, Object> one = query.search(limited, operator);
        assertThat((List<?>) one.get("rows")).hasSize(1);
        assertThat(one.get("truncated")).isEqualTo(true);
        assertThat(one.get("truncatedReason")).isEqualTo("ROWS");
    }

    @Test void parseKstConvertsToUtc() {
        assertThat(LogQueryService.parseKst("2026-11-23T09:00", "x")).isEqualTo(LocalDateTime.parse("2026-11-23T00:00"));
        assertThat(LogQueryService.parseKst("2026-11-23 00:30:15", "x")).isEqualTo(LocalDateTime.parse("2026-11-22T15:30:15"));
        assertThatThrownBy(() -> LogQueryService.parseKst("yesterday", "시작 시각")).hasMessageContaining("시작 시각");
    }

    @Test void secondConcurrentSearchBySameUserIsRejected() throws Exception {
        var field = LogQueryService.class.getDeclaredField("searchingUsers");
        field.setAccessible(true);
        @SuppressWarnings("unchecked") Set<Long> busy = (Set<Long>) field.get(query);
        busy.add(22L);
        assertThatThrownBy(() -> query.search(q(null, null, null, "x", null, null), operator))
            .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(429));
    }

    @SuppressWarnings("unchecked")
    @Test void tailReadsTheRingBufferForTheProjectAndContinuesBySeq() throws Exception {
        Map<String, Object> first = query.tail(12L, 7L, null, null, 0, null, 100, developer);
        assertThat(first.get("collected")).isEqualTo(true);
        assertThat((List<Map<String, Object>>) first.get("lines")).extracting(r -> r.get("message")).containsExactly("Order 42 FAILED", "ok");
        db.send("c3", "c4", List.of(entry("2026-11-23T01:29:00Z", "shop-was", "next")));
        Map<String, Object> next = query.tail(12L, 7L, null, null, (Long) first.get("lastSeq"), (String) first.get("epoch"), 100, developer);
        assertThat((List<Map<String, Object>>) next.get("lines")).extracting(r -> r.get("message")).containsExactly("next");
        verify(audit, times(1)).recordCurrent(eq("LOG_TAIL"), anyString(), anyString(), anyString(), any());
    }

    @SuppressWarnings("unchecked")
    @Test void tailAfterRestartReadsTheLatestSegmentWhenTheRingBufferIsEmpty() throws Exception {
        LogQueryService fresh = new LogQueryService(projects, db.servers, db.agents, db.segments, db.streams, db.gaps, db.store,
            new LogTailBuffer(), db.settings, audit, remote);
        fresh.setClock(db.clock);
        Map<String, Object> result = fresh.tail(12L, 7L, null, null, 0, null, 100, developer);
        assertThat((List<Map<String, Object>>) result.get("lines")).extracting(r -> r.get("message")).containsExactly("Order 42 FAILED", "ok");
    }

    @Test void tailFallsBackForOldAgentsAndJsonFileContainers() {
        when(db.agents.status(7L)).thenReturn(Map.of("registrationState", "ACTIVE", "readiness", Map.of()));
        assertThat(query.tail(12L, 7L, null, null, 0, null, 100, developer)).containsEntry("collected", false).containsEntry("reason", "AGENT_R18_REQUIRED");
        when(db.agents.status(7L)).thenReturn(Map.of("registrationState", "ACTIVE", "readiness", Map.of("capabilities", List.of("logs-v1"))));
        var jsonFile = new AgentProtocol.RuntimeContainer(12L, "shop-was", "sha256:" + "a".repeat(64), "running", 0, null, null, List.of(), "json-file");
        var snapshot = new AgentProtocol.RuntimeSnapshot(true, null, null, false, List.of(jsonFile), null, null, null, null, null, 16384L, null);
        when(db.agents.runtime(7L)).thenReturn(new AgentQueueService.RuntimeStatus(null, false, snapshot));
        assertThat(query.tail(12L, 7L, null, null, 0, null, 100, developer)).containsEntry("reason", "REDEPLOY_REQUIRED");
        when(remote.artifactTypeOf(any(), any())).thenReturn(ArtifactType.STATIC_BUNDLE);
        assertThat(query.tail(12L, 7L, null, null, 0, null, 100, developer)).containsEntry("reason", "NOT_CONTAINER");
    }

    @Test void collectionStatusReportsLagRedeployLocalRetentionAndClockSkew() {
        db.clock.set("2026-11-23T01:40:00Z");
        var jsonFile = new AgentProtocol.RuntimeContainer(12L, "legacy", "sha256:" + "a".repeat(64), "running", 0, null, null, List.of(), "json-file");
        var snapshot = new AgentProtocol.RuntimeSnapshot(true, null, null, false, List.of(jsonFile), null, null, null, null, null,
            16384L, new AgentProtocol.RuntimeJournal(512L, 3L * 86400));
        Map<String, Object> status = query.collectionStatus(7L, Map.of("readiness", Map.of("capabilities", List.of("logs-v1"),
            "agentTimeMs", 1_000_000L, "receivedAtMs", 1_090_000L)), snapshot);
        assertThat(status.get("state")).isEqualTo("LAGGING");
        assertThat((List<?>) status.get("warnings")).asString()
            .contains("재배포 필요 1개", "서버 로컬 로그 3일치(보존 설정 7일)", "시계 차이 90초");
        assertThat(query.collectionStatus(7L, Map.of("readiness", Map.of()), null).get("label")).isEqualTo("에이전트 r18 필요");
    }

    @Test void localRetentionUnderOneDayIsNotShownAsZeroDays() {
        // r18 V04: 설치 직후에는 가장 오래된 journal 항목이 하루가 안 된다. "0일"로 보이면 보존 설정이 0일인 것처럼 읽힌다.
        Map<String, Object> capable = Map.of("readiness", Map.of("capabilities", List.of("logs-v1")));
        for (long age : new long[] {0L, 3600L, 86399L}) {
            var snapshot = new AgentProtocol.RuntimeSnapshot(true, null, null, false, List.of(), null, null, null, null, null,
                16384L, new AgentProtocol.RuntimeJournal(64L, age));
            assertThat((List<?>) query.collectionStatus(7L, capable, snapshot).get("warnings")).asString().doesNotContain("로컬");
        }
        var week = new AgentProtocol.RuntimeSnapshot(true, null, null, false, List.of(), null, null, null, null, null,
            16384L, new AgentProtocol.RuntimeJournal(64L, 7L * 86400));
        assertThat((List<?>) query.collectionStatus(7L, capable, week).get("warnings")).asString().doesNotContain("로컬");
        var day = new AgentProtocol.RuntimeSnapshot(true, null, null, false, List.of(), null, null, null, null, null,
            16384L, new AgentProtocol.RuntimeJournal(64L, 86400L));
        assertThat((List<?>) query.collectionStatus(7L, capable, day).get("warnings")).asString().contains("서버 로컬 로그 1일치(보존 설정 7일)");
    }

    @Test void storeAtTheHighWatermarkIsShownAsStoreFullNotAsLag() {
        // r18 R4: 사용률이 고수위 이상이면 수집이 507 로 멈춘다. 화면은 "지연 n초"가 아니라 원인을 보여 준다.
        db.clock.set("2026-11-23T01:40:00Z");
        Map<String, Object> capable = Map.of("readiness", Map.of("capabilities", List.of("logs-v1")));
        assertThat(query.collectionStatus(7L, capable, null).get("state")).isEqualTo("LAGGING");
        assertThat(query.settingsView()).containsEntry("storeFull", false).containsEntry("storeFullMessage", null);

        db.store.overrideUsageForTest(91);
        Map<String, Object> full = query.collectionStatus(7L, capable, null);
        assertThat(full).containsEntry("state", "STORE_FULL").containsEntry("label", "저장소 가득 참");
        assertThat((String) full.get("detail")).contains("사용률 91%", "고수위 85%", "보관 기간을 줄이거나 디스크를 늘려 주세요");
        assertThat(query.settingsView()).containsEntry("storeFull", true);
        assertThat((String) query.settingsView().get("storeFullMessage")).startsWith("저장소 가득 참 — ");
        // 에이전트가 r18 이 아니거나 수집이 꺼져 있으면 그 사유가 먼저다.
        assertThat(query.collectionStatus(7L, Map.of("readiness", Map.of()), null).get("state")).isEqualTo("AGENT_R18_REQUIRED");
        db.setting(LogSettingsService.INGEST_ENABLED, "false");
        assertThat(query.collectionStatus(7L, capable, null).get("state")).isEqualTo("DISABLED");
        assertThat(query.settingsView()).containsEntry("storeFull", false);
        db.setting(LogSettingsService.INGEST_ENABLED, "true");

        db.store.overrideUsageForTest(10);
        assertThat(query.collectionStatus(7L, capable, null)).containsEntry("state", "LAGGING").containsEntry("detail", null);
    }

    @Test void aStoreThatCannotBeWrittenIsShownAsAnErrorNotAsWaitingOrLag() throws Exception {
        // r10 → r18 업그레이드 U6(d): 저장소 소유자가 맞지 않으면 앱은 정상인데 수집만 실패했다(health 는 UP).
        // 상태 보드·로그 조회("수집 상태")·연동 설정("로그 보관")·health 세부에 원인이 드러나야 한다.
        query.setIngest(db.ingest);
        Map<String, Object> capable = Map.of("readiness", Map.of("capabilities", List.of("logs-v1")));
        assertThat(query.storeProblem()).isNull();
        assertThat(query.settingsView()).containsEntry("storeWritable", true).containsEntry("storeProblemMessage", null);

        // 방금 저장에 실패했다(에이전트가 보낸 묶음을 쓰지 못함).
        org.springframework.test.util.ReflectionTestUtils.setField(db.ingest, "lastStoreFailureAt",
            java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(5));
        Map<String, Object> broken = query.collectionStatus(7L, capable, null);
        assertThat(broken).containsEntry("state", "STORE_ERROR").containsEntry("label", "저장소에 쓸 수 없음");
        assertThat((String) broken.get("detail")).contains("최근 로그를 저장소에 쓰지 못했습니다", "소유자·권한", db.store.root().toString());
        assertThat(query.settingsView()).containsEntry("storeWritable", false);
        assertThat((String) query.settingsView().get("storeProblemMessage")).contains("소유자·권한");
        // health 는 전체 상태를 바꾸지 않고 세부만 알린다(경로·사유는 싣지 않는다).
        var dataSource = org.mockito.Mockito.mock(javax.sql.DataSource.class);
        var connection = org.mockito.Mockito.mock(java.sql.Connection.class);
        org.mockito.Mockito.when(dataSource.getConnection()).thenReturn(connection);
        org.mockito.Mockito.when(connection.isValid(org.mockito.ArgumentMatchers.anyInt())).thenReturn(true);
        var health = new com.portfolio.deployops.controller.HealthController(dataSource);
        assertThat(health.health().getBody()).containsEntry("status", "UP").containsEntry("db", "UP").doesNotContainKey("logStore");
        health.setLogs(query);
        var body = health.health().getBody();
        assertThat(body).containsEntry("status", "UP").containsEntry("db", "UP").containsEntry("logStore", "DEGRADED");
        assertThat(body.toString()).doesNotContain(db.store.root().toString());

        // 수집이 꺼져 있으면 그 사유가 먼저이고, 오래된 실패는 지금의 문제로 보지 않는다. 저장에 성공하면 지운다.
        db.setting(LogSettingsService.INGEST_ENABLED, "false");
        assertThat(query.collectionStatus(7L, capable, null).get("state")).isEqualTo("DISABLED");
        assertThat(query.storeProblem()).isNull();
        db.setting(LogSettingsService.INGEST_ENABLED, "true");
        org.springframework.test.util.ReflectionTestUtils.setField(db.ingest, "lastStoreFailureAt",
            java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(LogQueryService.STORE_FAILURE_RECENT_SEC + 60));
        assertThat(query.storeProblem()).isNull();
        assertThat(query.collectionStatus(7L, capable, null).get("state")).isNotEqualTo("STORE_ERROR");
        assertThat(health.health().getBody()).containsEntry("logStore", "UP");

        // 저장소 경로가 디렉터리가 아니면(파일) 쓰기 전에 알 수 있다. 아직 없는 경로는 상위에 만들 수 있으면 문제가 아니다.
        java.nio.file.Path file = java.nio.file.Files.createTempFile("log-store-", ".bin");
        try {
            assertThat(new LogStore(file.resolve("logs").toString()).writeProblem()).contains("디렉터리가 아니거나 만들 수 없습니다");
            assertThat(new LogStore(file.getParent().resolve("not-yet-" + System.nanoTime()).toString()).writeProblem()).isNull();
        } finally { java.nio.file.Files.deleteIfExists(file); }
    }

    @Test void lastRefusalOfTheServerIsReportedWithItsKstTime() throws Exception {
        query.setIngest(db.ingest);
        Map<String, Object> capable = Map.of("readiness", Map.of("capabilities", List.of("logs-v1")));
        assertThat(query.collectionStatus(7L, capable, null)).containsEntry("lastRefusalCode", null).containsEntry("lastRefusalAt", null);
        db.store.overrideUsageForTest(95);
        String cursor = db.streams.find(7L, "journal").map(row -> row.cursor()).orElse(null);
        assertThat(db.send(cursor, "next", List.of(entry("2026-11-23T01:39:00Z", "shop-was", "x"))).status()).isEqualTo(507);
        Map<String, Object> status = query.collectionStatus(7L, capable, null);
        assertThat(status).containsEntry("state", "STORE_FULL").containsEntry("lastRefusalCode", "LOG_STORE_FULL");
        assertThat((String) status.get("lastRefusalAt")).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}.*");
    }

    @Test void downloadIsAuditedAndStreamsGzipWithKstTimes() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String[] name = new String[1];
        query.download(q(12L, null, null, "", "2026-11-23T09:00", "2026-11-23T11:00"), developer, fileName -> { name[0] = fileName; return out; });
        String text = new String(new GZIPInputStream(new ByteArrayInputStream(out.toByteArray())).readAllBytes(), StandardCharsets.UTF_8);
        assertThat(text).contains("2026-11-23 10:00:00.000\tWAS7\tshop-was\tout\tOrder 42 FAILED").doesNotContain("Order other");
        assertThat(name[0]).isEqualTo("logs-20261123-0900-20261123-1100.log.gz");
        assertThat(query.availableDownloadSlots()).isEqualTo(2);
        verify(audit).recordCurrent(eq("LOG_DOWNLOAD"), eq("LOG"), eq("12"), anyString(), eq(AuditResult.SUCCESS));
    }
}
