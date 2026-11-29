package com.portfolio.deployops.service;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

@Service
public class SecretMaskingService {

    private static final String MASK = "***";

    private static final Pattern PRIVATE_KEY_BLOCK = Pattern.compile(
        "-----BEGIN [^-]*PRIVATE KEY-----[\\s\\S]*?-----END [^-]*PRIVATE KEY-----",
        Pattern.CASE_INSENSITIVE
    );
    private static final Pattern ENCRYPTED_SECRET = Pattern.compile(
        "enc:v2:[A-Za-z0-9_-]++:[A-Za-z0-9+/=_-]++"
    );
    /**
     * password/token/secret 등이 들어 있는 key=value 의 key 안 키워드만 찾는다.
     *
     * <p>예전 정규식 {@code \b([A-Za-z0-9_.-]*(?:password|…)[A-Za-z0-9_.-]*\s*[=:]\s*)(값)} 은
     * {@code a.a.a…} 같은 긴 점·하이픈 덩어리에서 시작 위치마다 끝까지 되짚어 O(n²) 이었다(16KiB 한 줄에 수 초, r18 review B1).
     * 키워드를 선형으로 찾은 뒤 그 키워드가 든 key 문자 덩어리의 끝에서 {@code \s*[=:]\s*값} 을 직접 확인한다.
     * key 부분(group 1)은 그대로 두고 값만 바꾸므로 결과는 예전 정규식과 같다.
     */
    private static final Pattern SENSITIVE_KEYWORD = Pattern.compile(
        "(?i)password|passwd|pwd|token|secret|private[_-]?+key|gitlab\\.token|nexus\\.pass|DEPLOYOPS_DB_PASS"
    );
    private static final Pattern SENSITIVE_OPTION = Pattern.compile(
        "(?i)(--(?:password|token|secret|private-key|registry-password|gitlab-token|nexus-pass)\\s++)(\"[^\"]*+\"|'[^']*+'|[^\\s;&|]++)"
    );
    private static final Pattern SENSITIVE_HEADER = Pattern.compile(
        "(?i)\\b((?:PRIVATE-TOKEN|JOB-TOKEN|Authorization)\\s*+[:=]\\s*+)(Bearer\\s++)?([^\\s,;]++)"
    );
    private static final Pattern BEARER_TOKEN = Pattern.compile(
        "(?i)\\b(Bearer\\s++)([A-Za-z0-9._~+/=-]{8,}+)"
    );
    private static final Pattern SSH_IDENTITY_FILE = Pattern.compile(
        "(?i)(^|\\s)(-i\\s++)(\"[^\"]*+\"|'[^']*+'|[^\\s]++)"
    );
    private static final Pattern URL_CREDENTIAL = Pattern.compile(
        "(https?://)([^\\s/@:]++):([^\\s/@]++)@",
        Pattern.CASE_INSENSITIVE
    );

    public String mask(String value) {
        return mask(value, Long.MAX_VALUE);
    }

    /**
     * 문자 접근 예산을 둔 마스킹(r18 로그 수집). 정규식 엔진과 key=value 탐색이 읽는 문자 수가 예산을 넘으면
     * {@link BudgetExceededException} 을 던진다. 호출자는 원문을 저장하지 말고 자리표시로 바꿔야 한다.
     */
    public String mask(String value, long budget) {
        return mask(value, new long[] {budget});
    }

    /** 여러 단계가 한 예산을 나눠 쓸 때(r18 LogMaskingService). remaining[0] 은 남은 문자 접근 수. */
    public String mask(String value, long[] remaining) {
        if (value == null || value.isBlank()) {
            return value;
        }
        // 각 단계 앞의 포함 검사는 그 정규식이 맞으려면 반드시 있어야 하는 글자다(결과는 같고, 없는 행은 정규식을 돌리지 않는다).
        String masked = containsAscii(value, "PRIVATE KEY-----", remaining) ? replacePrivateKeyBlocks(value, remaining) : value;
        if (masked.contains("enc:v2:")) masked = ENCRYPTED_SECRET.matcher(budgeted(masked, remaining)).replaceAll("enc:v2:" + MASK);
        if (containsAny(masked, remaining, "pass", "pwd", "token", "secret", "key")) masked = replaceKeyValues(masked, remaining);
        if (masked.contains("--")) masked = replaceGroup(masked, SENSITIVE_OPTION, 1, MASK, remaining);
        if (containsAny(masked, remaining, "token", "authorization")) masked = replaceHeader(masked, remaining);
        if (containsAscii(masked, "bearer", remaining)) masked = replaceGroup(masked, BEARER_TOKEN, 1, MASK, remaining);
        if (containsAscii(masked, "-i", remaining)) masked = replaceSshIdentityFile(masked, remaining);
        if (masked.contains("://") && masked.indexOf('@') >= 0)
            masked = URL_CREDENTIAL.matcher(budgeted(masked, remaining)).replaceAll("$1$2:" + MASK + "@");
        return masked;
    }

    /** 예산 초과. 스택을 만들지 않는다(수집 경로에서 자주 날 수 있음). */
    public static final class BudgetExceededException extends RuntimeException {
        public BudgetExceededException() { super("masking budget exceeded", null, false, false); }
    }

    private static CharSequence budgeted(String value, long[] remaining) {
        if (remaining[0] == Long.MAX_VALUE) return value;
        charge(remaining, value.length());
        return new Budgeted(value, remaining);
    }

    private static void charge(long[] remaining, long amount) {
        if (remaining[0] == Long.MAX_VALUE) return;
        remaining[0] -= amount;
        if (remaining[0] < 0) throw new BudgetExceededException();
    }

    /** ASCII 만 대소문자를 무시하는 포함 검사(정규식 (?i) 기본과 같은 비교). */
    private static boolean containsAscii(String value, String needle, long[] remaining) {
        return indexOfAscii(value, needle, 0, remaining) >= 0;
    }

    private static boolean containsAny(String value, long[] remaining, String... needles) {
        for (String needle : needles) if (containsAscii(value, needle, remaining)) return true;
        return false;
    }

    private static char lowerAscii(char c) { return c >= 'A' && c <= 'Z' ? (char) (c + 32) : c; }

    private static int indexOfAscii(String value, String needle, int from, long[] remaining) {
        int n = value.length(), m = needle.length();
        char first = lowerAscii(needle.charAt(0));
        charge(remaining, Math.max(0, n - from));
        outer:
        for (int i = Math.max(0, from); i + m <= n; i++) {
            if (lowerAscii(value.charAt(i)) != first) continue;
            for (int j = 1; j < m; j++) if (lowerAscii(value.charAt(i + j)) != lowerAscii(needle.charAt(j))) continue outer;
            return i;
        }
        return -1;
    }

    /**
     * {@code -----BEGIN [^-]*PRIVATE KEY-----[\s\S]*?-----END [^-]*PRIVATE KEY-----}(대소문자 무시)를 선형으로.
     * 예전 정규식은 END 없는 BEGIN 이 많으면 BEGIN 마다 끝까지 읽어 O(n²) 이었다. 앞의 BEGIN 이 END 를 못 찾으면
     * 뒤의 BEGIN 도 못 찾으므로 그때 멈춘다.
     */
    private static String replacePrivateKeyBlocks(String value, long[] remaining) {
        StringBuilder out = null;
        int copied = 0, from = 0;
        while (true) {
            int begin = indexOfAscii(value, "-----BEGIN ", from, remaining);
            if (begin < 0) break;
            int afterHeader = keyLabelEnd(value, begin + 11, remaining);
            if (afterHeader < 0) { from = begin + 1; continue; }
            int end = -1, search = afterHeader;
            while (true) {
                int candidate = indexOfAscii(value, "-----END ", search, remaining);
                if (candidate < 0) break;
                int close = keyLabelEnd(value, candidate + 9, remaining);
                if (close >= 0) { end = close; break; }
                search = candidate + 1;
            }
            if (end < 0) break;
            if (out == null) out = new StringBuilder(value.length());
            out.append(value, copied, begin).append(MASK);
            copied = end;
            from = end;
        }
        if (out == null) return value;
        return out.append(value, copied, value.length()).toString();
    }

    /** p 에서 {@code [^-]*PRIVATE KEY-----} 가 맞으면 그 끝, 아니면 -1. */
    private static int keyLabelEnd(String value, int p, long[] remaining) {
        int dash = value.indexOf('-', p);
        charge(remaining, (dash < 0 ? value.length() : dash) - p);
        if (dash < 0) return -1;
        String label = "PRIVATE KEY";
        int start = dash - label.length();
        if (start < p) return -1;
        for (int j = 0; j < label.length(); j++) if (lowerAscii(value.charAt(start + j)) != lowerAscii(label.charAt(j))) return -1;
        return value.startsWith("-----", dash) ? dash + 5 : -1;
    }

    private static boolean keyChar(char c) {
        return c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_' || c == '.' || c == '-';
    }

    /** Java 기본 {@code \s}: 공백, \t, \n, \x0B, \f, \r. */
    private static boolean space(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r';
    }

    private static String replaceKeyValues(String value, long[] remaining) {
        Matcher keyword = SENSITIVE_KEYWORD.matcher(budgeted(value, remaining));
        StringBuilder out = null;
        int copied = 0, from = 0, n = value.length();
        while (from < n && keyword.find(from)) {
            // 키워드가 든 key 문자 덩어리의 끝
            int end = keyword.end();
            while (end < n && keyChar(value.charAt(end))) end++;
            charge(remaining, end - keyword.end());
            int p = end;
            while (p < n && space(value.charAt(p))) p++;
            if (p >= n || value.charAt(p) != '=' && value.charAt(p) != ':') { from = Math.max(end, keyword.start() + 1); continue; }
            p++;
            while (p < n && space(value.charAt(p))) p++;
            charge(remaining, p - end);
            int valueEnd = valueEnd(value, p, remaining);
            if (valueEnd < 0) { from = Math.max(end, keyword.start() + 1); continue; }
            if (out == null) out = new StringBuilder(n);
            out.append(value, copied, p).append(MASK);
            copied = valueEnd;
            from = valueEnd;
        }
        if (out == null) return value;
        return out.append(value, copied, n).toString();
    }

    /** {@code "[^"]*"|'[^']*'|[^\s;&|]+} 를 p 에서. 맞지 않으면 -1. */
    private static int valueEnd(String value, int p, long[] remaining) {
        int n = value.length();
        if (p >= n) return -1;
        char c = value.charAt(p);
        if (c == '"' || c == '\'') {
            int close = value.indexOf(c, p + 1);
            charge(remaining, (close < 0 ? n : close) - p);
            if (close >= 0) return close + 1;
        }
        int q = p;
        while (q < n) {
            char d = value.charAt(q);
            if (space(d) || d == ';' || d == '&' || d == '|') break;
            q++;
        }
        charge(remaining, q - p);
        return q > p ? q : -1;
    }

    private String replaceHeader(String value, long[] remaining) {
        Matcher matcher = SENSITIVE_HEADER.matcher(budgeted(value, remaining));
        StringBuilder buffer = new StringBuilder();
        while (matcher.find()) {
            String bearer = matcher.group(2) == null ? "" : matcher.group(2);
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(matcher.group(1) + bearer + MASK));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    private String replaceSshIdentityFile(String value, long[] remaining) {
        Matcher matcher = SSH_IDENTITY_FILE.matcher(budgeted(value, remaining));
        StringBuilder buffer = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(matcher.group(1) + matcher.group(2) + MASK));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    private String replaceGroup(String value, Pattern pattern, int clearGroup, String replacement, long[] remaining) {
        Matcher matcher = pattern.matcher(budgeted(value, remaining));
        StringBuilder buffer = new StringBuilder();
        while (matcher.find()) {
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(matcher.group(clearGroup) + replacement));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    /** 정규식 엔진의 charAt 호출을 세어 예산을 넘으면 중단시킨다. */
    private static final class Budgeted implements CharSequence {
        private final CharSequence inner;
        private final long[] remaining;
        Budgeted(CharSequence inner, long[] remaining) { this.inner = inner; this.remaining = remaining; }
        @Override public int length() { return inner.length(); }
        @Override public char charAt(int index) {
            if (--remaining[0] < 0) throw new BudgetExceededException();
            return inner.charAt(index);
        }
        @Override public CharSequence subSequence(int start, int end) { return new Budgeted(inner.subSequence(start, end), remaining); }
        @Override public String toString() { return inner.toString(); }
    }
}
