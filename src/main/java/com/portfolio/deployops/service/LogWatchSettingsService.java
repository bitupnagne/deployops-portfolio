package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.SystemSetting;
import com.portfolio.deployops.repository.SystemSettingRepository;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * r19 AI 로그 감시 설정(system_setting category=logwatch). 없으면 코드 기본값을 쓴다.
 *
 * <p>감시 켜기와 AI 판단 켜기는 따로다. 감시는 AI 가 꺼져 있어도 규칙만으로 돈다. AI 판단은 이 설정과
 * AI 설정 화면의 "AI 사용"(ai.enabled)이 모두 켜져 있어야 한다. 값은 저장할 때 검증하고, 읽을 때도 범위로 자른다
 * (DB 를 직접 고친 경우 대비). 5초 캐시(단일 인스턴스 전제, 감시 실행은 DB 임대로 한 곳에서만 돈다).
 */
@Service
public class LogWatchSettingsService {
    public static final String CATEGORY = "logwatch";
    public static final String ENABLED = "logwatch.enabled";
    public static final String AI_ENABLED = "logwatch.ai.enabled";
    public static final String INTERVAL_SEC = "logwatch.interval-sec";
    public static final String MAX_CATCHUP_MINUTES = "logwatch.max-catchup-minutes";
    public static final String MAX_LINES = "logwatch.max-lines-per-cycle";
    public static final String AI_MAX_PER_CYCLE = "logwatch.ai.max-per-cycle";
    public static final String AI_MAX_TOKENS = "logwatch.ai.max-tokens";
    public static final String AI_TIMEOUT_SEC = "logwatch.ai.timeout-sec";
    public static final String AI_RECHECK_MINUTES = "logwatch.ai.recheck-minutes";
    public static final String HTTP_5XX_THRESHOLD = "logwatch.http5xx-per-minute";
    public static final String CONTEXT_LINES = "logwatch.context-lines";
    public static final String NOTIFY_MIN_SEVERITY = "logwatch.notify-min-severity";
    public static final String RETENTION_DAYS = "logwatch.retention-days";
    public static final String INCLUDE_PATTERNS = "logwatch.include-patterns";
    public static final String EXCLUDE_PATTERNS = "logwatch.exclude-patterns";
    public static final String STARTED_AT = "logwatch.started-at";
    static final List<String> KEYS = List.of(ENABLED, AI_ENABLED, INTERVAL_SEC, MAX_CATCHUP_MINUTES, MAX_LINES, AI_MAX_PER_CYCLE,
        AI_MAX_TOKENS, AI_TIMEOUT_SEC, AI_RECHECK_MINUTES, HTTP_5XX_THRESHOLD, CONTEXT_LINES, NOTIFY_MIN_SEVERITY, RETENTION_DAYS,
        INCLUDE_PATTERNS, EXCLUDE_PATTERNS, STARTED_AT);
    public static final int MAX_PATTERNS = 20;
    public static final int MAX_PATTERN_CHARS = 200;

    /** 숫자 설정 하나의 기본값과 허용 범위. */
    public record Bound(String key, String label, int defaultValue, int min, int max) { }

    public static final Bound B_INTERVAL = new Bound(INTERVAL_SEC, "감시 주기(초)", 60, 30, 600);
    public static final Bound B_CATCHUP = new Bound(MAX_CATCHUP_MINUTES, "한 번에 따라잡을 최대 시간(분)", 30, 1, 1440);
    public static final Bound B_LINES = new Bound(MAX_LINES, "한 주기 최대 줄 수", 200_000, 1_000, 2_000_000);
    public static final Bound B_AI_PER_CYCLE = new Bound(AI_MAX_PER_CYCLE, "한 주기 AI 판단 최대 건수", 5, 0, 30);
    public static final Bound B_AI_TOKENS = new Bound(AI_MAX_TOKENS, "AI 요청당 최대 출력 토큰", 400, 128, 2048);
    public static final Bound B_AI_TIMEOUT = new Bound(AI_TIMEOUT_SEC, "AI 요청 시간 초과(초)", 30, 5, 120);
    public static final Bound B_AI_RECHECK = new Bound(AI_RECHECK_MINUTES, "재발 시 다시 판단하는 간격(분)", 60, 5, 1440);
    public static final Bound B_5XX = new Bound(HTTP_5XX_THRESHOLD, "Nginx 5xx 급증 기준(1분 건수)", 20, 1, 100_000);
    public static final Bound B_CONTEXT = new Bound(CONTEXT_LINES, "앞뒤 문맥 줄 수", 3, 0, 10);
    public static final Bound B_NOTIFY = new Bound(NOTIFY_MIN_SEVERITY, "알림 연결 지점 호출 기준 심각도", 4, 1, 5);
    static final List<Bound> BOUNDS = List.of(B_INTERVAL, B_CATCHUP, B_LINES, B_AI_PER_CYCLE, B_AI_TOKENS, B_AI_TIMEOUT,
        B_AI_RECHECK, B_5XX, B_CONTEXT, B_NOTIFY);

    public record Settings(boolean enabled, boolean aiEnabled, int intervalSec, int maxCatchupMinutes, int maxLinesPerCycle,
                           int aiMaxPerCycle, int aiMaxTokens, int aiTimeoutSec, int aiRecheckMinutes, int http5xxPerMinute,
                           int contextLines, int notifyMinSeverity, Integer retentionDaysOverride,
                           List<String> includePatterns, List<String> excludePatterns, LocalDateTime startedAt) { }

    private final SystemSettingRepository repository;
    private final LogSettingsService logSettings;
    private volatile Settings cached;
    private volatile List<Pattern> cachedInclude = List.of();
    private volatile List<Pattern> cachedExclude = List.of();
    private volatile long cachedAt;

    public LogWatchSettingsService(SystemSettingRepository repository, LogSettingsService logSettings) {
        this.repository = repository;
        this.logSettings = logSettings;
    }

    public Settings current() {
        Settings value = cached;
        if (value != null && System.currentTimeMillis() - cachedAt < 5_000) return value;
        Map<String, String> raw = repository.findByKeys(KEYS).stream()
            .collect(Collectors.toMap(SystemSetting::getSettingKey, s -> s.getSettingValue() == null ? "" : s.getSettingValue(), (a, b) -> a));
        List<String> include = new ArrayList<>(), exclude = new ArrayList<>();
        List<Pattern> includeCompiled = new ArrayList<>(), excludeCompiled = new ArrayList<>();
        readPatterns(raw.get(INCLUDE_PATTERNS), include, includeCompiled);
        readPatterns(raw.get(EXCLUDE_PATTERNS), exclude, excludeCompiled);
        Integer retention = null;
        String retentionRaw = raw.get(RETENTION_DAYS);
        if (retentionRaw != null && !retentionRaw.isBlank()) {
            try { retention = clamp(Integer.parseInt(retentionRaw.trim()), LogSettingsService.MIN_RETENTION_DAYS, LogSettingsService.MAX_RETENTION_DAYS); }
            catch (NumberFormatException ignored) { retention = null; }
        }
        LocalDateTime started = null;
        String startedRaw = raw.get(STARTED_AT);
        if (startedRaw != null && !startedRaw.isBlank()) {
            try { started = LocalDateTime.parse(startedRaw.trim()); } catch (DateTimeParseException ignored) { started = null; }
        }
        value = new Settings(
            "true".equalsIgnoreCase(raw.getOrDefault(ENABLED, "false").trim()),
            !"false".equalsIgnoreCase(raw.getOrDefault(AI_ENABLED, "true").trim()),
            number(raw, B_INTERVAL), number(raw, B_CATCHUP), number(raw, B_LINES), number(raw, B_AI_PER_CYCLE),
            number(raw, B_AI_TOKENS), number(raw, B_AI_TIMEOUT), number(raw, B_AI_RECHECK), number(raw, B_5XX),
            number(raw, B_CONTEXT), number(raw, B_NOTIFY), retention, List.copyOf(include), List.copyOf(exclude), started);
        cachedInclude = List.copyOf(includeCompiled);
        cachedExclude = List.copyOf(excludeCompiled);
        cached = value;
        cachedAt = System.currentTimeMillis();
        return value;
    }

    /** current() 와 같은 시점의 컴파일된 전체 추가 패턴. */
    public List<Pattern> includePatterns() { current(); return cachedInclude; }
    /** current() 와 같은 시점의 컴파일된 전체 제외 패턴. */
    public List<Pattern> excludePatterns() { current(); return cachedExclude; }

    /** 사건 보관 일수. 따로 정하지 않으면 중앙 로그 보관 일수(기본 90일)를 따른다. */
    public int effectiveRetentionDays() {
        Integer override = current().retentionDaysOverride();
        return override != null ? override : logSettings.current().retentionDays();
    }

    /** 화면 입력. null 인 숫자는 기본값으로 저장한다. */
    public record Form(Boolean enabled, Boolean aiEnabled, Map<String, Integer> numbers, String retentionDays,
                       List<String> includePatterns, List<String> excludePatterns) { }

    /** 검증 후 저장. 감시를 새로 켜면 시작 기준 시각(직전 한 주기 전)을 남긴다 — 그 앞의 로그는 감시 범위가 아니다. */
    public Settings update(Form form, LocalDateTime nowUtc) {
        if (form == null || form.enabled() == null || form.aiEnabled() == null) throw bad("감시 사용 여부와 AI 판단 사용 여부를 선택하세요.");
        Map<String, String> values = new LinkedHashMap<>();
        for (Bound bound : BOUNDS) {
            Integer value = form.numbers() == null ? null : form.numbers().get(bound.key());
            int v = value == null ? bound.defaultValue() : value;
            if (v < bound.min() || v > bound.max())
                throw bad(bound.label() + "은(는) " + bound.min() + "~" + bound.max() + " 사이로 입력하세요.");
            values.put(bound.key(), String.valueOf(v));
        }
        String retention = form.retentionDays() == null ? "" : form.retentionDays().trim();
        if (!retention.isEmpty()) {
            int days;
            try { days = Integer.parseInt(retention); } catch (NumberFormatException e) { throw bad("사건 보관 일수는 숫자로 입력하세요(비우면 로그 보관 일수를 따릅니다)."); }
            if (days < LogSettingsService.MIN_RETENTION_DAYS || days > LogSettingsService.MAX_RETENTION_DAYS)
                throw bad("사건 보관 일수는 7~3650일로 입력하세요(비우면 로그 보관 일수를 따릅니다).");
            retention = String.valueOf(days);
        }
        List<String> include = validatePatterns(form.includePatterns(), "추가 후보 패턴");
        List<String> exclude = validatePatterns(form.excludePatterns(), "제외 패턴");
        Settings before = current();
        values.put(ENABLED, String.valueOf(form.enabled()));
        values.put(AI_ENABLED, String.valueOf(form.aiEnabled()));
        values.put(RETENTION_DAYS, retention);
        values.put(INCLUDE_PATTERNS, String.join("\n", include));
        values.put(EXCLUDE_PATTERNS, String.join("\n", exclude));
        if (form.enabled() && (!before.enabled() || before.startedAt() == null)) {
            int interval = Integer.parseInt(values.get(INTERVAL_SEC));
            values.put(STARTED_AT, nowUtc.minusSeconds(interval).withNano(0).toString());
        }
        values.forEach(this::save);
        cached = null;
        return current();
    }

    /** 시작 기준 시각이 없을 때(다른 경로로 켠 경우) 첫 실행에서 한 번 남긴다. */
    public void ensureStartedAt(LocalDateTime startedAtUtc) {
        if (current().startedAt() != null) return;
        save(STARTED_AT, startedAtUtc.withNano(0).toString());
        cached = null;
    }

    /** 패턴 목록 검증: 줄당 200자, 20개, 컴파일, 빈 문자열 일치 금지, 표본 실행 시간. */
    public static List<String> validatePatterns(List<String> raw, String label) {
        List<String> patterns = new ArrayList<>();
        for (String line : raw == null ? List.<String>of() : raw) {
            if (line == null || line.isBlank()) continue;
            String pattern = line.strip();
            if (pattern.length() > MAX_PATTERN_CHARS) throw bad(label + "은 한 줄에 200자 이하로 입력하세요.");
            if (pattern.chars().anyMatch(c -> c < 32)) throw bad(label + "에 제어 문자를 넣을 수 없습니다.");
            Pattern compiled;
            try { compiled = Pattern.compile(pattern); }
            catch (PatternSyntaxException invalid) { throw bad(label + " 정규식을 해석할 수 없습니다: " + shorten(pattern)); }
            if (compiled.matcher("").matches()) throw bad("빈 문자열과 일치하는 정규식은 쓸 수 없습니다: " + shorten(pattern));
            if (!LogMaskingService.sampleCheck(compiled)) throw bad("표본 검사에서 너무 오래 걸리는 정규식입니다: " + shorten(pattern));
            patterns.add(pattern);
        }
        if (patterns.size() > MAX_PATTERNS) throw bad(label + "은 20개까지 등록할 수 있습니다.");
        return patterns;
    }

    /** 저장된 패턴 문자열(줄 단위)을 컴파일한다. 깨진 줄은 건너뛴다. */
    public static List<Pattern> compileLines(String value) {
        List<Pattern> out = new ArrayList<>();
        readPatterns(value, new ArrayList<>(), out);
        return out;
    }

    private static void readPatterns(String value, List<String> text, List<Pattern> compiled) {
        if (value == null || value.isBlank()) return;
        for (String line : value.lines().map(String::strip).filter(s -> !s.isEmpty()).toList()) {
            try { compiled.add(Pattern.compile(line)); text.add(line); } catch (PatternSyntaxException ignored) { }
            if (text.size() >= MAX_PATTERNS) break;
        }
    }

    private void save(String key, String value) {
        repository.save(SystemSetting.builder().settingKey(key).settingValue(value).category(CATEGORY).build());
    }

    private static int number(Map<String, String> raw, Bound bound) {
        String value = raw.get(bound.key());
        int parsed;
        try { parsed = value == null || value.isBlank() ? bound.defaultValue() : Integer.parseInt(value.trim()); }
        catch (NumberFormatException e) { parsed = bound.defaultValue(); }
        return clamp(parsed, bound.min(), bound.max());
    }

    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
    private static String shorten(String value) { return value.length() > 40 ? value.substring(0, 40) + "…" : value; }
    private static ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
}
