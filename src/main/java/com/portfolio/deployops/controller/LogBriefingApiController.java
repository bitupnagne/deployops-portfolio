package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.repository.LogWatchRepository;
import com.portfolio.deployops.service.AuditLogService;
import com.portfolio.deployops.service.LogBriefingService;
import com.portfolio.deployops.service.LogSettingsService;
import com.portfolio.deployops.service.LogWatchService;
import com.portfolio.deployops.service.LogWatchSettingsService;
import com.portfolio.deployops.service.ProjectService;
import com.portfolio.deployops.view.KstTime;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * r19 AI 로그 브리핑 API. 조회·확인·해결은 로그인한 누구나(보는 사람의 프로젝트 권한으로 거름, {@link LogBriefingService}),
 * 감시 설정(켜기·주기·패턴·제외·K·N)과 즉시 실행은 최고 관리자만. 설정 변경·사건 확인/해결은 감사 로그에 남는다.
 */
@RestController
@RequiredArgsConstructor
public class LogBriefingApiController {
    private static final DateTimeFormatter KST_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final LogBriefingService briefing;
    private final LogWatchSettingsService settings;
    private final LogSettingsService logSettings;
    private final LogWatchService watch;
    private final LogWatchRepository repository;
    private final ProjectService projects;
    private final AuditLogService audit;

    @GetMapping("/api/v1/log-briefing/incidents")
    public ApiResponse<?> incidents(@RequestParam(required = false) String verdict, @RequestParam(required = false) Long projectId,
                                    @RequestParam(required = false) String environment, @RequestParam(required = false) String range,
                                    @RequestParam(required = false) String status, @RequestParam(defaultValue = "0") int page,
                                    @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(briefing.list(new LogBriefingService.Query(blank(verdict), projectId, blank(environment), blank(range),
            blank(status), page), user));
    }

    @GetMapping("/api/v1/log-briefing/summary")
    public ApiResponse<?> summary(@AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(briefing.summary(user));
    }

    @GetMapping("/api/v1/log-briefing/status")
    public ApiResponse<?> status() {
        return ApiResponse.ok(briefing.status());
    }

    @PostMapping("/api/v1/log-briefing/incidents/{id}/ack")
    public ApiResponse<?> ack(@PathVariable long id, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok("확인으로 표시했습니다.", briefing.ack(id, user));
    }

    @PostMapping("/api/v1/log-briefing/incidents/{id}/resolve")
    public ApiResponse<?> resolve(@PathVariable long id, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok("해결로 표시했습니다. 같은 오류가 다시 나오면 새 사건으로 다시 열립니다.", briefing.resolve(id, user));
    }

    // ------------------------------------------------------------------ 설정(최고 관리자)

    @GetMapping("/api/v1/settings/log-watch")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> getSettings() {
        return ApiResponse.ok(settingsView());
    }

    @PutMapping("/api/v1/settings/log-watch")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> updateSettings(@RequestBody LogWatchSettingsService.Form form) {
        var before = settings.current();
        var saved = settings.update(form, LocalDateTime.now(ZoneOffset.UTC));
        audit.recordCurrentRequired("LOG_WATCH_SETTINGS_UPDATE", "SYSTEM_SETTING", LogWatchSettingsService.CATEGORY,
            "감시 " + before.enabled() + "→" + saved.enabled() + ", AI 판단 " + before.aiEnabled() + "→" + saved.aiEnabled()
                + ", 주기 " + before.intervalSec() + "→" + saved.intervalSec() + "초, 따라잡기 " + before.maxCatchupMinutes() + "→"
                + saved.maxCatchupMinutes() + "분, 줄 상한 " + before.maxLinesPerCycle() + "→" + saved.maxLinesPerCycle()
                + ", AI K " + before.aiMaxPerCycle() + "→" + saved.aiMaxPerCycle() + ", 5xx N " + before.http5xxPerMinute() + "→"
                + saved.http5xxPerMinute() + ", 추가 패턴 " + before.includePatterns().size() + "→" + saved.includePatterns().size()
                + "개, 제외 패턴 " + before.excludePatterns().size() + "→" + saved.excludePatterns().size() + "개, 보관 "
                + (before.retentionDaysOverride() == null ? "로그와 같음" : before.retentionDaysOverride() + "일") + "→"
                + (saved.retentionDaysOverride() == null ? "로그와 같음" : saved.retentionDaysOverride() + "일"),
            AuditResult.SUCCESS);
        return ApiResponse.ok("AI 로그 감시 설정을 저장했습니다.", settingsView());
    }

    public record ProjectRuleForm(List<String> includePatterns, List<String> excludePatterns) { }

    @PutMapping("/api/v1/settings/log-watch/projects/{projectId}")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> updateProjectRule(@PathVariable long projectId, @RequestBody ProjectRuleForm form,
                                            @AuthenticationPrincipal SecurityUserDetails user) {
        if (projects.findAllActive().stream().noneMatch(p -> p.getId() == projectId))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "프로젝트를 찾을 수 없습니다.");
        List<String> include = LogWatchSettingsService.validatePatterns(form == null ? null : form.includePatterns(), "프로젝트 추가 후보 패턴");
        List<String> exclude = LogWatchSettingsService.validatePatterns(form == null ? null : form.excludePatterns(), "프로젝트 제외 패턴");
        var before = repository.rule(projectId).orElse(null);
        repository.saveRule(projectId, String.join("\n", include), String.join("\n", exclude),
            user == null ? null : user.getName(), LocalDateTime.now(ZoneOffset.UTC));
        audit.recordCurrentRequired("LOG_WATCH_PROJECT_RULE_UPDATE", "PROJECT", String.valueOf(projectId),
            "AI 로그 감시 프로젝트 규칙 project=" + projectId + " 추가 패턴 " + count(before == null ? null : before.includePatterns()) + "→"
                + include.size() + "개, 제외 패턴 " + count(before == null ? null : before.excludePatterns()) + "→" + exclude.size() + "개",
            AuditResult.SUCCESS);
        return ApiResponse.ok("프로젝트 감시 규칙을 저장했습니다.", settingsView());
    }

    @PostMapping("/api/v1/settings/log-watch/run-now")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> runNow() {
        if (!settings.current().enabled()) return ApiResponse.error("LOG_WATCH_DISABLED", "감시가 꺼져 있습니다. 감시를 켜고 저장한 뒤 실행하세요.");
        boolean started = watch.submit();
        audit.recordCurrent("LOG_WATCH_RUN_NOW", "SYSTEM_SETTING", LogWatchSettingsService.CATEGORY,
            started ? "AI 로그 감시 즉시 실행" : "AI 로그 감시 즉시 실행(이미 실행 중)", AuditResult.SUCCESS);
        return ApiResponse.ok(started ? "감시를 한 번 실행했습니다. 잠시 뒤 목록을 새로 고치세요." : "감시가 이미 실행 중입니다.", Map.of("started", started));
    }

    private Map<String, Object> settingsView() {
        var s = settings.current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", s.enabled());
        out.put("aiEnabled", s.aiEnabled());
        Map<String, Integer> numbers = new LinkedHashMap<>();
        numbers.put(LogWatchSettingsService.INTERVAL_SEC, s.intervalSec());
        numbers.put(LogWatchSettingsService.MAX_CATCHUP_MINUTES, s.maxCatchupMinutes());
        numbers.put(LogWatchSettingsService.MAX_LINES, s.maxLinesPerCycle());
        numbers.put(LogWatchSettingsService.AI_MAX_PER_CYCLE, s.aiMaxPerCycle());
        numbers.put(LogWatchSettingsService.AI_MAX_TOKENS, s.aiMaxTokens());
        numbers.put(LogWatchSettingsService.AI_TIMEOUT_SEC, s.aiTimeoutSec());
        numbers.put(LogWatchSettingsService.AI_RECHECK_MINUTES, s.aiRecheckMinutes());
        numbers.put(LogWatchSettingsService.HTTP_5XX_THRESHOLD, s.http5xxPerMinute());
        numbers.put(LogWatchSettingsService.CONTEXT_LINES, s.contextLines());
        numbers.put(LogWatchSettingsService.NOTIFY_MIN_SEVERITY, s.notifyMinSeverity());
        out.put("numbers", numbers);
        List<Map<String, Object>> bounds = new ArrayList<>();
        for (var bound : List.of(LogWatchSettingsService.B_INTERVAL, LogWatchSettingsService.B_CATCHUP, LogWatchSettingsService.B_LINES,
            LogWatchSettingsService.B_AI_PER_CYCLE, LogWatchSettingsService.B_AI_TOKENS, LogWatchSettingsService.B_AI_TIMEOUT,
            LogWatchSettingsService.B_AI_RECHECK, LogWatchSettingsService.B_5XX, LogWatchSettingsService.B_CONTEXT, LogWatchSettingsService.B_NOTIFY)) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("key", bound.key()); b.put("label", bound.label()); b.put("default", bound.defaultValue());
            b.put("min", bound.min()); b.put("max", bound.max());
            bounds.add(b);
        }
        out.put("bounds", bounds);
        out.put("retentionDays", s.retentionDaysOverride());
        out.put("logRetentionDays", logSettings.current().retentionDays());
        out.put("effectiveRetentionDays", settings.effectiveRetentionDays());
        out.put("includePatterns", s.includePatterns());
        out.put("excludePatterns", s.excludePatterns());
        out.put("startedAt", s.startedAt() == null ? null : s.startedAt().toString());
        // 감시 시작 기준은 UTC 로 저장한다. 화면에는 KST 로(화면 시각 규칙, r19 확인 랩 R3).
        out.put("startedAtKst", s.startedAt() == null ? null : KstTime.toKst(s.startedAt(), ZoneOffset.UTC).format(KST_SECONDS));
        List<Map<String, Object>> projectRows = new ArrayList<>();
        Map<Long, LogWatchRepository.ProjectRule> rules = new LinkedHashMap<>();
        for (var rule : repository.rules()) rules.put(rule.projectId(), rule);
        for (Project p : projects.findAllActive()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", p.getId());
            row.put("name", p.getName());
            var rule = rules.get(p.getId());
            row.put("includePatterns", lines(rule == null ? null : rule.includePatterns()));
            row.put("excludePatterns", lines(rule == null ? null : rule.excludePatterns()));
            projectRows.add(row);
        }
        out.put("projects", projectRows);
        out.put("status", briefing.status());
        return out;
    }

    private static List<String> lines(String value) {
        return value == null || value.isBlank() ? List.of() : value.lines().filter(s -> !s.isBlank()).toList();
    }

    private static int count(String value) { return lines(value).size(); }

    private static String blank(String value) { return value == null || value.isBlank() ? null : value.trim(); }
}
