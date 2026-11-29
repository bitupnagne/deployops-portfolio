package com.portfolio.deployops.service;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * r18 수집 시점 마스킹. 중앙 저장소에 쓰기 전에 행마다 적용하며 원문은 남지 않는다.
 *
 * <ol>
 *   <li>{@link SecretMaskingService#mask} — 개인키, enc:v2, password/token key=value, Authorization 헤더, URL 자격증명</li>
 *   <li>개인정보(기본 켜짐, 설정에서 끌 수 있음) — 주민등록번호, 카드번호, 전화번호</li>
 *   <li>관리자 추가 정규식(최대 20개). 패턴마다 문자 접근 예산을 두어 역추적 폭주가 수집을 멈추지 않게 한다.</li>
 * </ol>
 *
 * <p>오탐을 줄이는 규칙: 숫자 덩어리의 앞뒤가 영숫자이면(해시·UUID·식별자 일부) 건드리지 않는다.
 * 주민번호는 생년월일·성별 자리를 확인하고, 하이픈이 없으면 검증 숫자까지 맞아야 가린다.
 * 카드번호는 Luhn 검사를 통과해야 하고, 구분자 없는 경우 15~16자리이며 3·4·5·6·9로 시작해야 한다.
 * 그래서 epoch µs(16자리, 1로 시작) 같은 시각 값은 가리지 않는다.
 */
@Service
public class LogMaskingService {
    static final String RRN_MASK = "******-*******";
    private static final String B = "(?<![0-9A-Za-z_])";
    private static final String E = "(?![0-9A-Za-z_])";
    private static final Pattern RRN = Pattern.compile(B + "(\\d{2})(\\d{2})(\\d{2})(-?)([1-8])(\\d{6})" + E);
    private static final Pattern CARD_SEPARATED = Pattern.compile(B + "(\\d{4})([- ])(\\d{4})\\2(\\d{4})\\2(\\d{1,7})" + E);
    private static final Pattern CARD_PLAIN = Pattern.compile(B + "([3-69]\\d{14,15})" + E);
    private static final Pattern MOBILE = Pattern.compile(B + "(01[016789])([-. ]?)(\\d{3,4})\\2(\\d{4})" + E);
    private static final Pattern LANDLINE = Pattern.compile(B + "(02|0[3-6][1-5]|070)-(\\d{3,4})-(\\d{4})" + E);
    private static final Pattern INTERNATIONAL = Pattern.compile("(?<![0-9A-Za-z_+])(\\+82[- ]?)(10|2|[3-6][1-5]|70)([- ]?)(\\d{3,4})\\3(\\d{4})" + E);
    /** 한 행의 모든 마스킹(내장 비밀·개인정보·관리자 정규식)이 함께 쓰는 문자 접근 수. 넘으면 행 전체를 자리표시로 바꾼다. */
    static final long LINE_BUDGET = 8_000_000;
    /** 관리자 패턴 표본 검사 예산. */
    static final long PATTERN_BUDGET = 2_000_000;
    public static final String TIMEOUT_MASK = "[가림 처리 시간 초과로 생략]";

    private final SecretMaskingService secrets;

    public LogMaskingService(SecretMaskingService secrets) { this.secrets = secrets; }

    /**
     * 한 행을 가린다. 예산(LINE_BUDGET)을 넘으면 원문 대신 {@link #TIMEOUT_MASK} 를 돌려준다 — 가리지 못한 원문은 저장하지 않는다.
     */
    public String mask(String line, boolean pii, List<Pattern> extra) {
        return mask(line, pii, extra, LINE_BUDGET);
    }

    String mask(String line, boolean pii, List<Pattern> extra, long budget) {
        if (line == null || line.isEmpty()) return line;
        long[] remaining = {budget};
        try {
            String value = secrets.mask(line, remaining);
            if (pii) value = maskPii(value, remaining);
            for (Pattern pattern : extra) value = pattern.matcher(new BudgetedSequence(value, remaining)).replaceAll("***");
            return value;
        } catch (BudgetExceeded | SecretMaskingService.BudgetExceededException exceeded) {
            return TIMEOUT_MASK;
        }
    }

    static String maskPii(String value) { return maskPii(value, new long[] {Long.MAX_VALUE}); }

    static String maskPii(String value, long[] remaining) {
        // 가장 짧은 대상(지역번호 02-123-4567)도 숫자 9개가 있다. 숫자가 그보다 적은 행은 정규식을 돌리지 않는다.
        int digitCount = 0;
        for (int i = 0; i < value.length() && digitCount < 9; i++) { char c = value.charAt(i); if (c >= '0' && c <= '9') digitCount++; }
        if (digitCount < 9) return value;
        String masked = replace(value, RRN, m -> validRrn(m) ? RRN_MASK : m.group(), remaining);
        masked = replace(masked, CARD_SEPARATED, m -> {
            String digits = m.group(1) + m.group(3) + m.group(4) + m.group(5);
            if (digits.length() < 13 || digits.length() > 19 || !luhn(digits)) return m.group();
            String sep = m.group(2);
            return "****" + sep + "****" + sep + "****" + sep + "*".repeat(Math.max(0, m.group(5).length() - 4))
                + m.group(5).substring(Math.max(0, m.group(5).length() - 4));
        }, remaining);
        masked = replace(masked, CARD_PLAIN, m -> luhn(m.group(1))
            ? "*".repeat(m.group(1).length() - 4) + m.group(1).substring(m.group(1).length() - 4) : m.group(), remaining);
        masked = replace(masked, MOBILE, m -> m.group(1) + m.group(2) + "****" + m.group(2) + m.group(4), remaining);
        masked = replace(masked, LANDLINE, m -> m.group(1) + "-****-" + m.group(3), remaining);
        masked = replace(masked, INTERNATIONAL, m -> m.group(1) + m.group(2) + m.group(3) + "****" + m.group(3) + m.group(5), remaining);
        return masked;
    }

    static boolean validRrn(Matcher m) {
        int month = Integer.parseInt(m.group(2)), day = Integer.parseInt(m.group(3));
        if (month < 1 || month > 12 || day < 1 || day > 31) return false;
        if (!m.group(4).isEmpty()) return true;
        // 하이픈 없는 13자리는 다른 숫자 식별자와 구분하기 위해 검증 숫자까지 확인한다.
        String digits = m.group(1) + m.group(2) + m.group(3) + m.group(5) + m.group(6);
        int[] weights = {2, 3, 4, 5, 6, 7, 8, 9, 2, 3, 4, 5};
        int sum = 0;
        for (int i = 0; i < 12; i++) sum += (digits.charAt(i) - '0') * weights[i];
        return (11 - sum % 11) % 10 == digits.charAt(12) - '0';
    }

    static boolean luhn(String digits) {
        int sum = 0;
        boolean twice = false;
        for (int i = digits.length() - 1; i >= 0; i--) {
            int d = digits.charAt(i) - '0';
            if (twice) { d *= 2; if (d > 9) d -= 9; }
            sum += d;
            twice = !twice;
        }
        return sum % 10 == 0;
    }

    /** 저장 전 표본 검증: 전형적인 행 몇 개에서 예산 안에 끝나는지. */
    static boolean sampleCheck(Pattern pattern) {
        String[] samples = {
            "2026-11-23 10:00:00.123 INFO [main] c.e.App - Started Application in 4.2 seconds (JVM running for 5.0)",
            "a".repeat(2000), "x=" + "1".repeat(500) + "!", "{\"user\":\"" + "ab".repeat(400) + "\"}"
        };
        try {
            for (String sample : samples) pattern.matcher(new BudgetedSequence(sample, PATTERN_BUDGET)).replaceAll("***");
            return true;
        } catch (BudgetExceeded exceeded) {
            return false;
        }
    }

    private interface Replacer { String apply(Matcher m); }

    private static String replace(String value, Pattern pattern, Replacer replacer, long[] remaining) {
        Matcher matcher = pattern.matcher(remaining[0] == Long.MAX_VALUE ? value : new BudgetedSequence(value, remaining));
        if (!matcher.find()) return value;
        StringBuilder out = new StringBuilder(value.length());
        int last = 0;
        do {
            out.append(value, last, matcher.start()).append(replacer.apply(matcher));
            last = matcher.end();
        } while (matcher.find());
        return out.append(value, last, value.length()).toString();
    }

    static final class BudgetExceeded extends RuntimeException {
        BudgetExceeded() { super(null, null, false, false); }
    }

    /** 정규식 엔진의 charAt 호출 수를 세어 예산을 넘으면 중단시킨다. */
    static final class BudgetedSequence implements CharSequence {
        private final CharSequence inner;
        private final long[] remaining;
        BudgetedSequence(CharSequence inner, long budget) { this(inner, new long[] {budget}); }
        BudgetedSequence(CharSequence inner, long[] remaining) { this.inner = inner; this.remaining = remaining; }
        @Override public int length() { return inner.length(); }
        @Override public char charAt(int index) {
            if (--remaining[0] < 0) throw new BudgetExceeded();
            return inner.charAt(index);
        }
        @Override public CharSequence subSequence(int start, int end) { return new BudgetedSequence(inner.subSequence(start, end), remaining); }
        @Override public String toString() { return inner.toString(); }
    }
}
