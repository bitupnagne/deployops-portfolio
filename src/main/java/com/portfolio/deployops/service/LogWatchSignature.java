package com.portfolio.deployops.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * r19 로그 감시 시그니처. 같은 문제를 한 사건으로 묶기 위해 줄마다 달라지는 값(로그 머리의 스레드 이름·시각·숫자·ID·UUID·IP·16진수)을 지운
 * 정규화 문장 + 예외 클래스 + 프로젝트·환경·소스로 SHA-256 을 만든다.
 */
public final class LogWatchSignature {
    private LogWatchSignature() { }

    static final int MAX_NORMALIZED = 300;
    private static final List<Pattern> TIMES = List.of(
        // 2026-11-26T10:00:00.123+09:00, 2026-11-26 10:00:00,123
        Pattern.compile("\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})?"),
        // nginx error.log 2026/11/26 10:00:00
        Pattern.compile("\\d{4}/\\d{2}/\\d{2} \\d{2}:\\d{2}:\\d{2}"),
        // nginx access.log [26/Nov/2026:10:00:00 +0900]
        Pattern.compile("\\d{2}/[A-Za-z]{3}/\\d{4}:\\d{2}:\\d{2}:\\d{2}(?: [+-]\\d{4})?"),
        Pattern.compile("\\b\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?\\b"));
    private static final Pattern UUID = Pattern.compile("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b");
    private static final Pattern IPV4 = Pattern.compile("\\b(?:\\d{1,3}\\.){3}\\d{1,3}(?::\\d{1,5})?\\b");
    private static final Pattern HEX = Pattern.compile("\\b0x[0-9a-fA-F]+\\b|\\b(?=[0-9a-fA-F]*\\d)(?=[0-9a-fA-F]*[a-fA-F])[0-9a-fA-F]{8,}\\b");
    private static final Pattern EMAIL = Pattern.compile("\\b[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+\\b");
    /** 영문자에 붙은 숫자도 지운다(exec-12, user123 → exec-<n>, user<n>). */
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Pattern MASKED = Pattern.compile("\\*{3,}[\\w*-]*");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    /**
     * 로그 머리의 스레드 이름. Spring Boot 기본은 "--- [앱] [스레드] [추적]" 처럼 --- 뒤에 대괄호가 이어지고 스레드 이름을 15자로
     * 잘라("[io-8080-exec-10]" / "[nio-8080-exec-2]") 숫자를 지워도 갈리므로 대괄호째 지운다.
     */
    private static final Pattern SPRING_THREAD = Pattern.compile("---(?:\\s*\\[[^\\]\\n]{0,120}\\])+");
    private static final String LEVELS = "(?:TRACE|DEBUG|INFO|WARN|WARNING|ERROR|FATAL)";
    /** Logback 기본 "시각 [스레드] LEVEL 로거 - 메시지". 줄 앞 60자 안의 머리만 본다(메시지 안 대괄호는 남김). */
    private static final Pattern THREAD_BEFORE_LEVEL = Pattern.compile("^(.{0,60}?)\\[[^\\]\\n]{1,80}\\]\\s+(" + LEVELS + "\\b)");
    /** log4j 흔한 형식 "시각 LEVEL [스레드] 로거 - 메시지". */
    private static final Pattern THREAD_AFTER_LEVEL = Pattern.compile("^(.{0,60}?\\b" + LEVELS + ")\\s+\\[[^\\]\\n]{1,80}\\]");
    /** 이름 끝이 Exception·Error·Throwable 인 완전한 클래스 이름. */
    static final Pattern EXCEPTION_CLASS = Pattern.compile("\\b((?:[a-zA-Z_$][\\w$]*\\.)+[A-Z][\\w$]*(?:Exception|Error|Throwable))\\b");
    private static final Pattern CAUSED = Pattern.compile("^\\s*Caused by:\\s*((?:[a-zA-Z_$][\\w$]*\\.)+[A-Z][\\w$]*)");

    /** 시각·숫자·ID 를 지운 한 줄(최대 300자). */
    public static String normalize(String line) {
        if (line == null) return "";
        String value = SPRING_THREAD.matcher(line).replaceFirst("---");
        value = THREAD_BEFORE_LEVEL.matcher(value).replaceFirst("$1$2");
        value = THREAD_AFTER_LEVEL.matcher(value).replaceFirst("$1");
        for (Pattern time : TIMES) value = time.matcher(value).replaceAll("<t>");
        value = UUID.matcher(value).replaceAll("<uuid>");
        value = IPV4.matcher(value).replaceAll("<ip>");
        value = EMAIL.matcher(value).replaceAll("<email>");
        value = HEX.matcher(value).replaceAll("<hex>");
        value = MASKED.matcher(value).replaceAll("<masked>");
        value = NUMBER.matcher(value).replaceAll("<n>");
        value = SPACES.matcher(value).replaceAll(" ").strip();
        return value.length() > MAX_NORMALIZED ? value.substring(0, MAX_NORMALIZED) : value;
    }

    /**
     * 덩어리에서 대표 예외 클래스. "Caused by:" 가 있으면 가장 안쪽(마지막) 원인, 없으면 처음 나온 예외 클래스.
     * 없으면 null.
     */
    public static String exceptionClass(List<String> lines) {
        String first = null, root = null;
        for (String line : lines) {
            Matcher caused = CAUSED.matcher(line);
            if (caused.find()) { root = caused.group(1); continue; }
            if (first == null && !line.stripLeading().startsWith("at ")) {
                Matcher m = EXCEPTION_CLASS.matcher(line);
                if (m.find()) first = m.group(1);
            }
        }
        String chosen = root != null ? root : first;
        return chosen == null ? null : (chosen.length() > 255 ? chosen.substring(0, 255) : chosen);
    }

    /** 시그니처 = sha256(프로젝트|환경|소스|예외 클래스|정규화 문장). */
    public static String hash(Long projectId, String environment, String source, String exceptionClass, String normalized) {
        String key = (projectId == null ? "-" : projectId) + "|" + (environment == null ? "-" : environment) + "|" + source + "|"
            + (exceptionClass == null ? "-" : exceptionClass) + "|" + normalized;
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * "로그 조회에서 보기" 검색어. 실제 줄에 그대로 있는 부분 문자열이어야 한다.
     * 예외 클래스가 있으면 그 이름, 없으면 첫 줄에서 숫자가 없는 가장 긴 구간(8~60자).
     */
    public static String searchHint(String exceptionClass, String head) {
        if (exceptionClass != null) return exceptionClass;
        if (head == null) return null;
        String best = "";
        for (String part : head.split("[0-9\\[\\]]+")) {
            String candidate = part.strip();
            if (candidate.length() > best.length()) best = candidate;
        }
        if (best.length() > 60) best = best.substring(0, 60).strip();
        return best.length() >= 8 ? best : null;
    }

    static String lower(String value) { return value == null ? "" : value.toLowerCase(Locale.ROOT); }
}
