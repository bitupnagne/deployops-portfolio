package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.domain.LogSegment;
import com.portfolio.deployops.domain.LogWatchIncident;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.repository.LogWatchRepository;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * r19 "AI 로그 브리핑" 화면·대시보드 카드의 조회와 확인·해결.
 *
 * <p>권한: 사건은 시스템 감시가 모든 로그에서 만들지만, 보는 사람에게는 그 사람의 프로젝트 조회 권한으로 거른다
 * (로그 조회 화면과 같은 기준). 운영자·최고 관리자는 전부 보고, 그 밖의 사용자는 볼 수 있는 프로젝트의 컨테이너 로그 사건만 본다.
 * Nginx 호스트 로그 사건과 프로젝트가 붙지 않은 사건은 운영자 이상만 본다. 확인·해결은 볼 수 있는 사건에만 할 수 있고 감사 로그에 남는다.
 */
@Service
public class LogBriefingService {
    static final int PAGE_SIZE = 50;
    private static final DateTimeFormatter INPUT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm");
    static final Map<String, String> VERDICT_LABELS = Map.of(LogWatchIncident.OUTAGE, "장애", LogWatchIncident.ERROR, "오류",
        LogWatchIncident.TRANSIENT, "일시 오류", LogWatchIncident.IGNORE, "무시");
    static final Map<String, String> STATUS_LABELS = Map.of(LogWatchIncident.STATUS_NEW, "새 사건", LogWatchIncident.STATUS_ACK, "확인함",
        LogWatchIncident.STATUS_RESOLVED, "해결됨");
    static final Map<String, Duration> RANGES = Map.of("1h", Duration.ofHours(1), "24h", Duration.ofHours(24),
        "7d", Duration.ofDays(7), "30d", Duration.ofDays(30));

    private final LogWatchRepository repository;
    private final LogWatchSettingsService settings;
    private final ProjectService projects;
    private final AuditLogService audit;
    private final AiChatService ai;
    private final LogWatchService watch;
    private Clock clock = Clock.systemUTC();

    public LogBriefingService(LogWatchRepository repository, LogWatchSettingsService settings, ProjectService projects,
                              AuditLogService audit, AiChatService ai, LogWatchService watch) {
        this.repository = repository; this.settings = settings; this.projects = projects; this.audit = audit; this.ai = ai; this.watch = watch;
    }

    void setClock(Clock clock) { this.clock = clock; }

    private LocalDateTime nowUtc() { return LocalDateTime.now(clock.withZone(ZoneOffset.UTC)); }

    // ================================================================== 권한

    /** 볼 수 있는 범위. projectNames 는 화면 표시용 이름. */
    record Visibility(boolean operator, Set<Long> projectIds, Map<Long, String> projectNames) { }

    Visibility visibility(SecurityUserDetails user) {
        boolean operator = LogQueryService.isOperator(user);
        Map<Long, String> names = new LinkedHashMap<>();
        List<Project> visible = user == null ? List.of() : operator ? projects.findAllActive() : projects.findVisibleActive(user);
        for (Project p : visible) names.put(p.getId(), p.getName());
        return new Visibility(operator, names.keySet(), names);
    }

    static boolean canSee(Visibility v, LogWatchIncident i) {
        if (v.operator()) return true;
        return LogSegment.SOURCE_CONTAINER.equals(i.source()) && i.projectId() != null && v.projectIds().contains(i.projectId());
    }

    // ================================================================== 목록

    public record Query(String verdict, Long projectId, String environment, String range, String status, int page) { }

    public Map<String, Object> list(Query q, SecurityUserDetails user) {
        Visibility v = visibility(user);
        if (q.environment() != null && !Set.of("TEST", "PROD", "DEV").contains(q.environment())) throw bad("환경을 확인하세요.");
        if (q.status() != null && !STATUS_LABELS.containsKey(q.status())) throw bad("상태를 확인하세요.");
        if (q.verdict() != null && !VERDICT_LABELS.containsKey(q.verdict())) throw bad("판정을 확인하세요.");
        if (q.projectId() != null && !v.operator() && !v.projectIds().contains(q.projectId()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "이 프로젝트를 볼 권한이 없습니다.");
        LocalDateTime now = nowUtc();
        String range = q.range() == null ? "24h" : q.range();
        LocalDateTime from = RANGES.containsKey(range) ? now.minus(RANGES.get(range)) : null;
        if (!RANGES.containsKey(range) && !"all".equals(range)) throw bad("기간을 확인하세요.");
        LogWatchRepository.Filter base = new LogWatchRepository.Filter(q.verdict() == null ? null : List.of(q.verdict()), q.projectId(),
            q.environment(), from, null, q.status(), v.operator() ? null : v.projectIds());
        int page = Math.max(0, q.page());
        List<Map<String, Object>> items = new ArrayList<>();
        for (LogWatchIncident i : repository.search(base, PAGE_SIZE, page * PAGE_SIZE)) items.add(view(i, v));
        Map<String, Long> byVerdict = repository.countByVerdict(base);
        Map<String, Object> counts = new LinkedHashMap<>();
        long all = 0;
        for (String key : List.of(LogWatchIncident.OUTAGE, LogWatchIncident.ERROR, LogWatchIncident.TRANSIENT, LogWatchIncident.IGNORE)) {
            long n = byVerdict.getOrDefault(key, 0L);
            counts.put(key, n);
            all += n;
        }
        counts.put("ALL", all);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("counts", counts);
        out.put("total", repository.count(base));
        out.put("page", page);
        out.put("pageSize", PAGE_SIZE);
        out.put("range", range);
        out.put("projects", projectOptions(v));
        out.put("operator", v.operator());
        out.put("status", status());
        return out;
    }

    private static List<Map<String, Object>> projectOptions(Visibility v) {
        List<Map<String, Object>> options = new ArrayList<>();
        v.projectNames().forEach((id, name) -> {
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("id", id);
            option.put("name", name);
            options.add(option);
        });
        return options;
    }

    Map<String, Object> view(LogWatchIncident i, Visibility v) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", i.id());
        row.put("verdict", i.verdict());
        row.put("verdictLabel", VERDICT_LABELS.getOrDefault(i.verdict(), i.verdict()));
        row.put("severity", i.severity());
        row.put("status", i.status());
        row.put("statusLabel", STATUS_LABELS.getOrDefault(i.status(), i.status()));
        row.put("projectId", i.projectId());
        row.put("projectName", i.projectId() == null ? null : v.projectNames().getOrDefault(i.projectId(), "프로젝트 #" + i.projectId()));
        row.put("environment", i.environment());
        row.put("source", i.source());
        row.put("sourceLabel", LogWatchService.sourceLabel(i.source()));
        row.put("servers", i.serverNames());
        row.put("containers", i.containerNames());
        row.put("exceptionClass", i.exceptionClass());
        row.put("firstSeen", LogWatchService.kst(i.firstSeenAt()));
        row.put("lastSeen", LogWatchService.kst(i.lastSeenAt()));
        row.put("count", i.occurrenceCount());
        row.put("lastCycleCount", i.lastCycleCount());
        row.put("excerpt", i.excerpt());
        row.put("reason", i.reason());
        row.put("actions", i.actionItems() == null ? List.of() : i.actionItems().lines().filter(s -> !s.isBlank()).toList());
        row.put("judgeSource", i.judgeSource());
        boolean byAi = LogWatchIncident.SOURCE_AI.equals(i.judgeSource());
        row.put("judgeLabel", byAi ? "AI 판단" : i.aiPending() ? "규칙 판정 · AI 판단 대기" : "규칙 판정 · AI 판단 없음");
        row.put("judgeNote", i.judgeNote());
        row.put("aiPending", i.aiPending());
        row.put("model", byAi ? i.modelName() : null);
        row.put("judgedAt", i.judgedAt() == null ? null : LogWatchService.kst(i.judgedAt()));
        row.put("ackedBy", i.ackedBy());
        row.put("ackedAt", i.ackedAt() == null ? null : LogWatchService.kst(i.ackedAt()));
        row.put("resolvedBy", i.resolvedBy());
        row.put("resolvedAt", i.resolvedAt() == null ? null : LogWatchService.kst(i.resolvedAt()));
        row.put("reopenedCount", i.reopenedCount());
        row.put("logsLink", logsLink(i));
        return row;
    }

    /**
     * "로그 조회에서 보기": 마지막 발생 5분 전부터 1분 뒤까지, 마지막 서버, 검색어. 화면 주소의 from·to 는 다른 화면에서 날짜(yyyy-MM-dd)로
     * 쓰므로 로그 조회 화면용 값은 log* 이름으로 넘긴다.
     */
    static String logsLink(LogWatchIncident i) {
        Map<String, String> params = new LinkedHashMap<>();
        boolean container = LogSegment.SOURCE_CONTAINER.equals(i.source());
        if (container && i.projectId() != null) params.put("projectId", String.valueOf(i.projectId()));
        if (i.lastServerId() != null) params.put("logServerId", String.valueOf(i.lastServerId()));
        params.put("logSource", i.source());
        if (i.environment() != null && Set.of("TEST", "PROD").contains(i.environment()) && container) params.put("logEnvironment", i.environment());
        params.put("logFrom", input(i.lastSeenAt().minusMinutes(5)));
        params.put("logTo", input(i.lastSeenAt().plusMinutes(1)));
        if (i.searchHint() != null && !i.searchHint().isBlank()) params.put("logQ", i.searchHint());
        StringBuilder url = new StringBuilder("/deploy/logs");
        char sep = '?';
        for (var e : params.entrySet()) {
            url.append(sep).append(e.getKey()).append('=').append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8).replace("+", "%20"));
            sep = '&';
        }
        return url.toString();
    }

    private static String input(LocalDateTime utc) {
        return INPUT.format(utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(LogQueryService.KST));
    }

    // ================================================================== 대시보드 카드

    public Map<String, Object> summary(SecurityUserDetails user) {
        LogWatchSettingsService.Settings s = settings.current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", s.enabled());
        if (!s.enabled()) return out;
        Visibility v = visibility(user);
        LocalDateTime now = nowUtc();
        LogWatchRepository.Filter hour = new LogWatchRepository.Filter(null, null, null, now.minusHours(1), null, null,
            v.operator() ? null : v.projectIds());
        Map<String, Long> counts = repository.countByVerdict(hour);
        out.put("outageLastHour", counts.getOrDefault(LogWatchIncident.OUTAGE, 0L));
        out.put("errorLastHour", counts.getOrDefault(LogWatchIncident.ERROR, 0L));
        LogWatchRepository.Filter outages = new LogWatchRepository.Filter(List.of(LogWatchIncident.OUTAGE), null, null, now.minusHours(24),
            null, null, v.operator() ? null : v.projectIds());
        List<Map<String, Object>> latest = new ArrayList<>();
        for (LogWatchIncident i : repository.search(outages, 10, 0)) {
            if (LogWatchIncident.STATUS_RESOLVED.equals(i.status())) continue;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", i.id());
            row.put("projectName", i.projectId() == null ? LogWatchService.sourceLabel(i.source())
                : v.projectNames().getOrDefault(i.projectId(), "프로젝트 #" + i.projectId()));
            row.put("environment", i.environment());
            row.put("servers", i.serverNames());
            row.put("lastSeen", LogWatchService.kst(i.lastSeenAt()));
            row.put("severity", i.severity());
            String reason = i.reason() == null ? "" : i.reason().lines().findFirst().orElse("");
            row.put("reason", reason);
            row.put("statusLabel", STATUS_LABELS.getOrDefault(i.status(), i.status()));
            latest.add(row);
            if (latest.size() >= 3) break;
        }
        out.put("latestOutages", latest);
        out.put("status", status());
        return out;
    }

    // ================================================================== 감시 상태 줄

    public Map<String, Object> status() {
        LogWatchSettingsService.Settings s = settings.current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", s.enabled());
        out.put("aiSetting", s.aiEnabled());
        out.put("aiGlobal", ai.isEnabled());
        out.put("intervalSec", s.intervalSec());
        out.put("running", watch.isRunning());
        LogWatchRepository.Run last = repository.latestRun().orElse(null);
        if (last != null) {
            Map<String, Object> run = new LinkedHashMap<>();
            run.put("startedAt", LogWatchService.kst(last.startedAt()));
            run.put("finishedAt", last.finishedAt() == null ? null : LogWatchService.kst(last.finishedAt()));
            run.put("status", last.status());
            run.put("lagSec", last.lagSec());
            run.put("lines", last.linesRead());
            run.put("candidates", last.candidates());
            run.put("incidentsNew", last.incidentsNew());
            run.put("aiCalls", last.aiCalls());
            run.put("aiFailures", last.aiFailures());
            run.put("message", last.message());
            long age = Duration.between(last.startedAt(), nowUtc()).toSeconds();
            run.put("ageSec", age);
            run.put("stale", s.enabled() && age > Math.max(180, s.intervalSec() * 3L));
            out.put("lastRun", run);
        }
        String state, label;
        if (!s.aiEnabled()) { state = "DISABLED"; label = "AI 판단 꺼짐(규칙 판정만)"; }
        else if (!ai.isEnabled()) { state = "OFF"; label = "AI 사용 꺼짐 — AI 설정에서 켜면 AI 가 판단합니다(지금은 규칙 판정만)"; }
        else {
            LogWatchRepository.Run aiRun = repository.latestAiRun().orElse(null);
            if (aiRun == null) { state = "UNKNOWN"; label = "AI 연결 확인 전(아직 판단할 사건이 없었음)"; }
            else if (aiRun.aiFailures() >= aiRun.aiCalls()) {
                state = "FAIL";
                label = "AI 연결 실패(" + LogWatchService.kst(aiRun.startedAt()).substring(11, 16) + " KST)"
                    + (aiRun.aiMessage() == null ? "" : " — " + aiRun.aiMessage());
            } else {
                state = "OK";
                label = "AI 연결 정상(마지막 판단 " + LogWatchService.kst(aiRun.startedAt()).substring(11, 16) + " KST)";
            }
        }
        out.put("aiState", state);
        out.put("aiLabel", label);
        return out;
    }

    // ================================================================== 확인·해결

    public Map<String, Object> ack(long id, SecurityUserDetails user) { return change(id, user, true); }

    public Map<String, Object> resolve(long id, SecurityUserDetails user) { return change(id, user, false); }

    private Map<String, Object> change(long id, SecurityUserDetails user, boolean ack) {
        Visibility v = visibility(user);
        LogWatchIncident incident = repository.findById(id).orElse(null);
        if (incident == null || !canSee(v, incident)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "사건을 찾을 수 없습니다.");
        String by = user == null ? "(unknown)" : user.getName() + "(" + user.getUsername() + ")";
        LocalDateTime now = nowUtc();
        int changed = ack ? repository.ack(id, by, now) : repository.resolve(id, by, now);
        if (changed == 1) {
            audit.recordCurrentRequired(ack ? "LOG_INCIDENT_ACK" : "LOG_INCIDENT_RESOLVE", "LOG_INCIDENT", String.valueOf(id),
                (ack ? "로그 사건 확인 " : "로그 사건 해결 ") + "#" + id + " 판정=" + VERDICT_LABELS.getOrDefault(incident.verdict(), incident.verdict())
                    + " 심각도=" + incident.severity() + (incident.projectId() == null ? "" : " project=" + incident.projectId())
                    + " env=" + incident.environment() + " 서버=" + incident.serverNames(), AuditResult.SUCCESS);
        }
        LogWatchIncident after = repository.findById(id).orElse(incident);
        Map<String, Object> out = view(after, v);
        out.put("changed", changed == 1);
        return out;
    }

    private static ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
}
