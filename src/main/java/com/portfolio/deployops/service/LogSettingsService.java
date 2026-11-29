package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.SystemSetting;
import com.portfolio.deployops.repository.SystemSettingRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * r18 중앙 로그 보관 설정(시스템 설정 "로그 보관" 카드). 값은 system_setting(category=logs)에 있고,
 * 없으면 코드 기본값을 쓴다. 수집 경로에서 매 배치 읽으므로 5초 동안 캐시한다(단일 인스턴스 전제).
 */
@Service
public class LogSettingsService {
    public static final String CATEGORY = "logs";
    public static final String RETENTION_DAYS = "logs.retention-days";
    public static final String INGEST_ENABLED = "logs.ingest.enabled";
    public static final String HIGH_WATERMARK = "logs.store.high-watermark-percent";
    public static final String EXTRA_PATTERNS = "logs.mask.extra-patterns";
    public static final String PII_ENABLED = "logs.mask.pii";
    static final List<String> KEYS = List.of(RETENTION_DAYS, INGEST_ENABLED, HIGH_WATERMARK, EXTRA_PATTERNS, PII_ENABLED);
    public static final int DEFAULT_RETENTION_DAYS = 90;
    public static final int MIN_RETENTION_DAYS = 7;
    public static final int MAX_RETENTION_DAYS = 3650;
    public static final int DEFAULT_HIGH_WATERMARK = 85;
    public static final int MAX_EXTRA_PATTERNS = 20;
    public static final int MAX_PATTERN_CHARS = 200;

    public record Settings(int retentionDays, boolean ingestEnabled, int highWatermarkPercent,
                           List<String> extraPatterns, boolean piiMasking) {
        public List<Pattern> compiledPatterns() {
            return extraPatterns.stream().map(Pattern::compile).toList();
        }
    }

    private final SystemSettingRepository repository;
    private volatile Settings cached;
    private volatile List<Pattern> cachedPatterns = List.of();
    private volatile long cachedAt;

    public LogSettingsService(SystemSettingRepository repository) { this.repository = repository; }

    public Settings current() {
        Settings value = cached;
        if (value != null && System.currentTimeMillis() - cachedAt < 5_000) return value;
        Map<String, String> raw = repository.findByKeys(KEYS).stream()
            .collect(Collectors.toMap(SystemSetting::getSettingKey, s -> s.getSettingValue() == null ? "" : s.getSettingValue(), (a, b) -> a));
        int retention = clamp(parseInt(raw.get(RETENTION_DAYS), DEFAULT_RETENTION_DAYS), MIN_RETENTION_DAYS, MAX_RETENTION_DAYS);
        boolean ingest = !"false".equalsIgnoreCase(raw.getOrDefault(INGEST_ENABLED, "true").trim());
        int watermark = clamp(parseInt(raw.get(HIGH_WATERMARK), DEFAULT_HIGH_WATERMARK), 50, 99);
        boolean pii = !"false".equalsIgnoreCase(raw.getOrDefault(PII_ENABLED, "true").trim());
        List<String> patterns = new ArrayList<>();
        List<Pattern> compiled = new ArrayList<>();
        for (String line : splitPatterns(raw.get(EXTRA_PATTERNS))) {
            // 저장할 때 검증했지만 DB를 직접 고친 경우를 대비해 컴파일 실패 항목은 건너뛴다.
            try { compiled.add(Pattern.compile(line)); patterns.add(line); } catch (PatternSyntaxException ignored) { }
            if (patterns.size() >= MAX_EXTRA_PATTERNS) break;
        }
        value = new Settings(retention, ingest, watermark, List.copyOf(patterns), pii);
        cachedPatterns = List.copyOf(compiled);
        cached = value;
        cachedAt = System.currentTimeMillis();
        return value;
    }

    /** current() 와 같은 시점의 컴파일된 추가 패턴. */
    public List<Pattern> extraPatterns() {
        current();
        return cachedPatterns;
    }

    public Settings update(Integer retentionDays, Boolean ingestEnabled, Integer highWatermarkPercent,
                           List<String> extraPatterns, Boolean piiMasking) {
        if (retentionDays == null || retentionDays < MIN_RETENTION_DAYS || retentionDays > MAX_RETENTION_DAYS)
            throw bad("보존 일수는 7~3650일로 입력하세요.");
        if (highWatermarkPercent == null || highWatermarkPercent < 50 || highWatermarkPercent > 99)
            throw bad("고수위 비율은 50~99%로 입력하세요.");
        if (ingestEnabled == null || piiMasking == null) throw bad("수집 사용 여부와 개인정보 마스킹 여부를 선택하세요.");
        List<String> patterns = new ArrayList<>();
        for (String raw : extraPatterns == null ? List.<String>of() : extraPatterns) {
            if (raw == null || raw.isBlank()) continue;
            String pattern = raw.strip();
            if (pattern.length() > MAX_PATTERN_CHARS) throw bad("추가 마스킹 정규식은 한 줄에 200자 이하로 입력하세요.");
            if (pattern.chars().anyMatch(c -> c < 32)) throw bad("추가 마스킹 정규식에 제어 문자를 넣을 수 없습니다.");
            Pattern compiled;
            try { compiled = Pattern.compile(pattern); }
            catch (PatternSyntaxException invalid) { throw bad("정규식을 해석할 수 없습니다: " + truncate(pattern)); }
            // 표본 검증: 빈 문자열에 맞는 패턴은 모든 행을 가리므로 거부하고, 짧은 표본에서 실행 시간을 확인한다.
            if (compiled.matcher("").matches()) throw bad("빈 문자열과 일치하는 정규식은 쓸 수 없습니다: " + truncate(pattern));
            if (!LogMaskingService.sampleCheck(compiled)) throw bad("표본 검사에서 너무 오래 걸리는 정규식입니다: " + truncate(pattern));
            patterns.add(pattern);
        }
        if (patterns.size() > MAX_EXTRA_PATTERNS) throw bad("추가 마스킹 정규식은 20개까지 등록할 수 있습니다.");
        save(RETENTION_DAYS, String.valueOf(retentionDays));
        save(INGEST_ENABLED, String.valueOf(ingestEnabled));
        save(HIGH_WATERMARK, String.valueOf(highWatermarkPercent));
        save(EXTRA_PATTERNS, String.join("\n", patterns));
        save(PII_ENABLED, String.valueOf(piiMasking));
        cached = null;
        return current();
    }

    private void save(String key, String value) {
        repository.save(SystemSetting.builder().settingKey(key).settingValue(value).category(CATEGORY).build());
    }

    static List<String> splitPatterns(String value) {
        if (value == null || value.isBlank()) return List.of();
        return value.lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }
    private static String truncate(String value) { return value.length() > 40 ? value.substring(0, 40) + "…" : value; }
    private static int parseInt(String value, int fallback) {
        try { return value == null || value.isBlank() ? fallback : Integer.parseInt(value.trim()); }
        catch (NumberFormatException e) { return fallback; }
    }
    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
    private static ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
}
