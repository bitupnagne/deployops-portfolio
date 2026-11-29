package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.domain.LogWatchIncident;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.UserRole;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

/** r19 브리핑 조회: 보는 사람의 프로젝트 권한으로 거르기, nginx 사건은 운영자 이상, 확인·해결 감사, 대시보드 카드, 로그 조회 링크. */
class LogBriefingServiceTest {
    @TempDir Path root;
    LogWatchTestKit kit;
    ProjectService projects = mock(ProjectService.class);
    AuditLogService audit = mock(AuditLogService.class);
    LogBriefingService briefing;
    final SecurityUserDetails developer = LogWatchTestKit.user(5, UserRole.DEVELOPER);
    final SecurityUserDetails operator = LogWatchTestKit.user(6, UserRole.OPERATOR);
    long pay, member, nginx, old;

    @BeforeEach
    void setUp() throws Exception {
        kit = new LogWatchTestKit(root);
        kit.enable("2026-11-23T01:00:00");
        Project payProject = Project.builder().id(12L).name("결제 API").build();
        Project memberProject = Project.builder().id(13L).name("회원 API").build();
        when(projects.findVisibleActive(developer)).thenReturn(List.of(payProject));
        when(projects.findAllActive()).thenReturn(List.of(payProject, memberProject));
        briefing = new LogBriefingService(kit.repository, kit.watchSettings, projects, audit, kit.aiChat, kit.watch);
        briefing.setClock(kit.db.clock);
        LocalDateTime now = LocalDateTime.parse("2026-11-23T01:29:00");
        pay = insert("p", 12L, "CONTAINER", LogWatchIncident.OUTAGE, now, 7L);
        member = insert("m", 13L, "CONTAINER", LogWatchIncident.ERROR, now, 7L);
        nginx = insert("n", null, "NGINX_ERROR", LogWatchIncident.OUTAGE, now, 8L);
        old = insert("o", 12L, "CONTAINER", LogWatchIncident.ERROR, now.minusDays(3), 7L);
    }

    @AfterEach
    void tearDown() { kit.close(); }

    private long insert(String key, Long project, String source, String verdict, LocalDateTime last, Long server) {
        return kit.repository.insert(new LogWatchIncident(null, (key + "0".repeat(64)).substring(0, 64), project, "PROD", source,
            "java.lang.IllegalStateException", "ERROR " + key, String.valueOf(server), "서버" + server, null, server, last, last, 3, 1,
            "10:29:00.000  ERROR " + key, "ERROR " + key, verdict, 4, "이유 " + key, "확인 1\n확인 2", LogWatchIncident.SOURCE_RULE,
            "AI 판단 꺼짐(감시 설정)", null, last, false, LogWatchIncident.STATUS_NEW, null, null, null, null, 0, null, last, last));
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> items(Map<String, Object> page) { return (List<Map<String, Object>>) page.get("items"); }

    @Test
    @DisplayName("개발자는 조회 권한이 있는 프로젝트의 컨테이너 사건만, 운영자는 nginx 를 포함해 전부 본다")
    void viewerPermissionFilters() {
        var mine = briefing.list(new LogBriefingService.Query(null, null, null, "24h", null, 0), developer);
        assertThat(items(mine)).extracting(row -> row.get("id")).containsExactly(pay);
        assertThat(items(mine).getFirst()).containsEntry("projectName", "결제 API").containsEntry("verdictLabel", "장애");
        @SuppressWarnings("unchecked") var counts = (Map<String, Object>) mine.get("counts");
        assertThat(counts).containsEntry("OUTAGE", 1L).containsEntry("ERROR", 0L).containsEntry("ALL", 1L);
        var all = briefing.list(new LogBriefingService.Query(null, null, null, "24h", null, 0), operator);
        assertThat(items(all)).extracting(row -> row.get("id")).containsExactlyInAnyOrder(pay, member, nginx);
        // 장애가 맨 위
        assertThat(items(all).subList(0, 2)).extracting(row -> row.get("verdict")).containsOnly("OUTAGE");
        var week = briefing.list(new LogBriefingService.Query("ERROR", 12L, null, "7d", null, 0), developer);
        assertThat(items(week)).extracting(row -> row.get("id")).containsExactly(old);
        assertThatThrownBy(() -> briefing.list(new LogBriefingService.Query(null, 13L, null, "24h", null, 0), developer))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("권한");
    }

    @Test
    @DisplayName("확인·해결은 볼 수 있는 사건에만 되고 감사 로그에 한 번 남는다")
    void ackAndResolveAreAudited() {
        assertThatThrownBy(() -> briefing.ack(nginx, developer)).isInstanceOf(ResponseStatusException.class).hasMessageContaining("찾을 수 없");
        assertThatThrownBy(() -> briefing.ack(member, developer)).isInstanceOf(ResponseStatusException.class);
        var acked = briefing.ack(pay, developer);
        assertThat(acked).containsEntry("status", "ACK").containsEntry("changed", true);
        assertThat(String.valueOf(acked.get("ackedBy"))).contains("사용자5");
        assertThat(briefing.ack(pay, developer)).containsEntry("changed", false);
        verify(audit, times(1)).recordCurrentRequired(eq("LOG_INCIDENT_ACK"), eq("LOG_INCIDENT"), eq(String.valueOf(pay)), contains("판정=장애"),
            eq(AuditResult.SUCCESS));
        assertThat(briefing.resolve(nginx, operator)).containsEntry("status", "RESOLVED");
        verify(audit).recordCurrentRequired(eq("LOG_INCIDENT_RESOLVE"), anyString(), eq(String.valueOf(nginx)), anyString(), eq(AuditResult.SUCCESS));
        verify(audit, never()).recordCurrentRequired(eq("LOG_INCIDENT_ACK"), anyString(), eq(String.valueOf(member)), anyString(), eq(AuditResult.SUCCESS));
    }

    @Test
    @DisplayName("대시보드 카드: 최근 1시간 장애·오류 건수와 최신 장애(권한 안에서), 감시가 꺼져 있으면 내용 없음")
    void dashboardSummary() {
        var mine = briefing.summary(developer);
        assertThat(mine).containsEntry("enabled", true).containsEntry("outageLastHour", 1L).containsEntry("errorLastHour", 0L);
        @SuppressWarnings("unchecked") var latest = (List<Map<String, Object>>) mine.get("latestOutages");
        assertThat(latest).extracting(row -> row.get("id")).containsExactly(pay);
        var ops = briefing.summary(operator);
        assertThat(ops).containsEntry("outageLastHour", 2L).containsEntry("errorLastHour", 1L);
        kit.watchSetting(LogWatchSettingsService.ENABLED, "false");
        assertThat(briefing.summary(developer)).containsOnlyKeys("enabled").containsEntry("enabled", false);
    }

    @Test
    @DisplayName("'로그 조회에서 보기' 링크는 마지막 발생 앞뒤 시각(KST)·서버·검색어를 log* 이름으로 넘긴다")
    void logsLink() {
        String link = LogBriefingService.logsLink(kit.repository.findById(pay).orElseThrow());
        assertThat(link).startsWith("/deploy/logs?projectId=12&logServerId=7&logSource=CONTAINER&logEnvironment=PROD")
            .contains("logFrom=2026-11-23T10%3A24", "logTo=2026-11-23T10%3A30", "logQ=ERROR%20p");
        String host = LogBriefingService.logsLink(kit.repository.findById(nginx).orElseThrow());
        assertThat(host).doesNotContain("projectId").contains("logSource=NGINX_ERROR");
    }

    @Test
    @DisplayName("감시 상태 줄: 마지막 실행·지연·AI 연결 상태")
    void statusLine() throws Exception {
        assertThat(briefing.status()).containsEntry("enabled", true).containsEntry("aiState", "DISABLED").doesNotContainKey("lastRun");
        kit.watch.runCycle();
        var status = briefing.status();
        @SuppressWarnings("unchecked") var run = (Map<String, Object>) status.get("lastRun");
        assertThat(run).containsEntry("status", "OK").containsEntry("lagSec", 0L);
        kit.watchSetting(LogWatchSettingsService.AI_ENABLED, "true");
        assertThat(briefing.status()).containsEntry("aiState", "OFF");
    }
}
