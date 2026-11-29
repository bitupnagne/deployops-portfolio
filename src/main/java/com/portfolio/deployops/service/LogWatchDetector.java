package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.LogSegment;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * r19 로그 감시 후보 고르기(규칙). 세그먼트 한 구간(커서부터 커밋 길이까지)의 줄을 차례로 받아 오류 후보를 낸다.
 *
 * <ul>
 *   <li>컨테이너 로그: {@code Exception}·{@code ERROR}·{@code FATAL}·{@code Caused by:}·{@code OutOfMemoryError}·스택 줄
 *       ({@code ^\s+at })과 관리자 추가 패턴. 스택트레이스(at·Caused by·... n more·예외 클래스 줄, 2초 안에 이어지는 들여쓴 줄)는
 *       한 덩어리로 묶고 앞뒤 문맥 줄을 붙인다. 열린 덩어리 바로 뒤 빈 줄 하나 다음에 예외 클래스 줄·스택 줄이 오면 같은 덩어리로
 *       잇는다(Spring Boot 기본 콘솔 형식). 빈 줄이 둘 이상이거나 일반 줄이 오면 닫는다.</li>
 *   <li>Nginx error.log: {@code [error]}·{@code [crit]}·{@code [alert]}·{@code [emerg]} 와 추가 패턴.</li>
 *   <li>Nginx access.log: 서버별 1분 5xx 건수가 기준 이상이면 "5xx 급증" 후보 하나(그 분의 뒤 5xx 는 건수만 더함).
 *       분별 건수는 주기를 넘어 {@link Http5xxCounter} 가 이어 센다.</li>
 * </ul>
 *
 * <p>구간 첫머리의 스택 줄(머리 줄 없이 시작)은 앞 구간에서 이미 보고한 덩어리의 꼬리로 보고 건너뛴다.
 * 제외 패턴은 덩어리 전체 글에 적용한다. 메모리 상한: 덩어리당 60줄·줄당 500자만 담고 나머지는 센다.
 * 관리자 패턴은 줄마다 문자 접근 예산 안에서만 돈다(역추적 폭주가 감시를 멈추지 않게).
 */
final class LogWatchDetector {
    static final Pattern BUILTIN_TRIGGER = Pattern.compile(
        "Exception\\b|\\bERROR\\b|\\bFATAL\\b|Caused by:|OutOfMemoryError|^\\s+at\\s");
    static final Pattern NGINX_ERROR_TRIGGER = Pattern.compile("\\[(error|crit|alert|emerg)\\]");
    static final Pattern NGINX_SEVERE = Pattern.compile("\\[(crit|alert|emerg)\\]");
    static final Pattern CONTINUATION = Pattern.compile("^\\s+at\\s|^\\s+\\.\\.\\.\\s*\\d+\\s+(?:more|common frames omitted)|^\\s*Caused by:"
        + "|^\\s*Suppressed:|^(?:[a-zA-Z_$][\\w$]*\\.)+[A-Z][\\w$]*(?:Exception|Error|Throwable)(?::.*)?$");
    static final Pattern STACK_ONLY = Pattern.compile("^\\s+at\\s|^\\s+\\.\\.\\.\\s*\\d+|^\\s*Caused by:|^\\s*Suppressed:");
    static final Pattern INDENTED = Pattern.compile("^\\s+\\S");
    /** 열린 덩어리 뒤 빈 줄 하나 다음에 오면 같은 덩어리로 잇는 줄: 예외 클래스 줄 또는 스택 줄. */
    static final Pattern AFTER_BLANK = Pattern.compile("^[\\w.$]+(?:Exception|Error|Throwable)(?::|$)"
        + "|^\\s+at\\s|^\\s+\\.\\.\\.\\s*\\d+|^\\s*Caused by:|^\\s*Suppressed:");
    static final Pattern OOM = Pattern.compile("OutOfMemoryError|Cannot allocate memory|oom-kill|Out of memory");
    static final Pattern CONNECTION = Pattern.compile("Connection refused|ConnectException|connect\\(\\) failed|Communications link failure"
        + "|Could not open JDBC Connection|Unable to acquire JDBC Connection|no live upstreams|Connection reset by peer|upstream timed out");
    private static final Pattern STATUS_QUOTED = Pattern.compile("\"\\s+([1-5]\\d{2})\\s");
    private static final Pattern STATUS_JSON = Pattern.compile("\"status\"\\s*:\\s*\"?([1-5]\\d{2})");
    static final int MAX_BLOCK_LINES = 60;
    static final int MAX_LINE_CHARS = 500;
    static final long BLOCK_GAP_MICROS = 2_000_000L;
    static final long INDENT_GAP_MICROS = 1_000_000L;
    static final long PATTERN_LINE_BUDGET = 200_000;
    static final int HTTP_SAMPLE_LINES = 5;

    /** 한 후보. excerpt 가 null 이면 이미 보고한 5xx 급증 분에 건수만 더하는 것이다. */
    record Candidate(String source, long serverId, String serverName, String container, Long projectId, String environment,
                     long firstTsMicros, long lastTsMicros, String head, List<String> block, List<String> excerpt, int count,
                     boolean oom, boolean connection, boolean nginxSevere, boolean http5xx, String httpStatus) { }

    record Config(int contextLines, List<Pattern> include, List<Pattern> exclude, int http5xxPerMinute) { }

    /** 서버·분별 5xx 건수. 주기를 넘어 같은 분을 이어 센다. 오래된 분은 지운다. */
    static final class Http5xxCounter {
        static final class Minute { int count; boolean emitted; final List<String> samples = new ArrayList<>(); final Map<String, Integer> statuses = new HashMap<>(); long first = Long.MAX_VALUE, last; }
        private final Map<String, Minute> minutes = new LinkedHashMap<>();

        Minute minute(long serverId, long tsMicros) {
            long minute = Math.floorDiv(tsMicros, 60_000_000L);
            return minutes.computeIfAbsent(serverId + "|" + minute, k -> new Minute());
        }

        /** 기준 시각보다 앞선 분을 지운다. */
        void prune(long beforeMicros) {
            long minute = Math.floorDiv(beforeMicros, 60_000_000L);
            for (Iterator<Map.Entry<String, Minute>> it = minutes.entrySet().iterator(); it.hasNext(); ) {
                String key = it.next().getKey();
                if (Long.parseLong(key.substring(key.indexOf('|') + 1)) < minute) it.remove();
            }
        }

        int size() { return minutes.size(); }
    }

    /** 세그먼트 한 구간을 읽는 동안의 상태. */
    static final class Session {
        private final LogSegment segment;
        private final String environment;
        private final Config config;
        private final Http5xxCounter http;
        private final Consumer<Candidate> sink;
        private final ArrayDeque<String> before = new ArrayDeque<>();
        private Block block;
        private LogStore.StoredLine pendingBlank;
        private boolean seenHead;
        long skippedOrphans, excluded, patternTimeouts;

        Session(LogSegment segment, String environment, Config config, Http5xxCounter http, Consumer<Candidate> sink) {
            this.segment = segment; this.environment = environment; this.config = config; this.http = http; this.sink = sink;
        }

        private final class Block {
            final List<String> excerpt = new ArrayList<>();
            final List<String> messages = new ArrayList<>();
            final String head;
            final long first;
            long last;
            int after = -1;   // -1: 덩어리가 아직 열려 있음, 0 이상: 닫힌 뒤 더 받을 문맥 줄 수
            int omitted;
            Block(String head, long ts) { this.head = head; this.first = ts; this.last = ts; }
        }

        void accept(LogStore.StoredLine line) {
            String message = line.message() == null ? "" : line.message();
            switch (segment.source()) {
                case LogSegment.SOURCE_NGINX_ACCESS -> access(line, message);
                default -> container(line, message);
            }
        }

        /**
         * 열린 덩어리 바로 뒤의 빈 줄 하나는 잠시 쥔다(Spring Boot 기본 콘솔은 ERROR 머리 줄과 예외 사이에 빈 줄을 찍는다).
         * 다음 줄이 예외 클래스 줄·스택 줄이면 같은 덩어리로 잇고, 아니면(일반 줄·두 번째 빈 줄) 빈 줄부터 보통 줄로 처리해 닫는다.
         */
        private void container(LogStore.StoredLine line, String message) {
            boolean nginx = LogSegment.SOURCE_NGINX_ERROR.equals(segment.source());
            if (pendingBlank != null) {
                LogStore.StoredLine blank = pendingBlank;
                pendingBlank = null;
                if (block != null && block.after < 0 && AFTER_BLANK.matcher(message).find()
                    && line.tsMicros() - block.last <= BLOCK_GAP_MICROS) {
                    addToBlock(line, message);
                    return;
                }
                text(blank, blank.message() == null ? "" : blank.message());
            }
            if (!nginx && block != null && block.after < 0 && message.isBlank()) {
                pendingBlank = line;
                return;
            }
            text(line, message);
        }

        private void text(LogStore.StoredLine line, String message) {
            boolean nginx = LogSegment.SOURCE_NGINX_ERROR.equals(segment.source());
            if (block != null && block.after < 0) {
                boolean continuation = !nginx && (CONTINUATION.matcher(message).find()
                    || INDENTED.matcher(message).find() && line.tsMicros() - block.last <= INDENT_GAP_MICROS);
                if (continuation && line.tsMicros() - block.last <= BLOCK_GAP_MICROS) {
                    addToBlock(line, message);
                    return;
                }
                block.after = config.contextLines();
            }
            boolean trigger = nginx ? NGINX_ERROR_TRIGGER.matcher(message).find() || matchesAny(config.include(), message)
                : BUILTIN_TRIGGER.matcher(message).find() || matchesAny(config.include(), message);
            if (trigger && !nginx && !seenHead && block == null && STACK_ONLY.matcher(message).find()) {
                skippedOrphans++;   // 앞 구간 덩어리의 꼬리
                return;
            }
            if (!STACK_ONLY.matcher(message).find()) seenHead = true;
            if (trigger) {
                if (block != null) emit();
                block = new Block(clip(message), line.tsMicros());
                for (String context : before) block.excerpt.add(context);
                before.clear();
                addToBlock(line, message);
                return;
            }
            String formatted = format(line, message);
            if (block != null) {
                if (block.after > 0) { block.excerpt.add(formatted); block.after--; }
                if (block.after <= 0) emit();
            }
            if (config.contextLines() > 0) {
                before.addLast(formatted);
                while (before.size() > config.contextLines()) before.removeFirst();
            }
        }

        private void addToBlock(LogStore.StoredLine line, String message) {
            block.last = Math.max(block.last, line.tsMicros());
            if (block.messages.size() < MAX_BLOCK_LINES) {
                block.messages.add(clip(message));
                block.excerpt.add(format(line, message));
            } else {
                block.omitted++;
            }
        }

        private void access(LogStore.StoredLine line, String message) {
            String status = status(message);
            if (status == null || status.charAt(0) != '5') return;
            Http5xxCounter.Minute minute = http.minute(segment.serverId(), line.tsMicros());
            minute.count++;
            minute.statuses.merge(status, 1, Integer::sum);
            minute.first = Math.min(minute.first, line.tsMicros());
            minute.last = Math.max(minute.last, line.tsMicros());
            if (minute.samples.size() < HTTP_SAMPLE_LINES) minute.samples.add(format(line, message));
            if (minute.emitted) {
                sink.accept(new Candidate(segment.source(), segment.serverId(), segment.serverName(), null, null, environment,
                    line.tsMicros(), line.tsMicros(), surgeHead(topStatus(minute)), List.of(), null, 1, false, false, false, true, topStatus(minute)));
                return;
            }
            if (minute.count >= config.http5xxPerMinute()) {
                minute.emitted = true;
                String top = topStatus(minute);
                String head = surgeHead(top);
                List<String> excerpt = new ArrayList<>();
                excerpt.add("[" + LogQueryService.kstMicros(minute.first).substring(11, 16) + " KST 1분 동안 5xx " + minute.count
                    + "건 · " + statusSummary(minute) + " · 서버 " + segment.serverName() + "]");
                excerpt.addAll(minute.samples);
                sink.accept(new Candidate(segment.source(), segment.serverId(), segment.serverName(), null, null, environment,
                    minute.first, minute.last, head, List.of(head), excerpt, minute.count, false, false, false, true, top));
            }
        }

        /** 구간 끝: 열린 덩어리를 낸다. */
        void finish() {
            pendingBlank = null;
            if (block != null) emit();
        }

        private void emit() {
            Block done = block;
            block = null;
            if (done == null) return;
            if (done.omitted > 0) done.excerpt.add("… 같은 덩어리 " + done.omitted + "줄 생략");
            String text = String.join("\n", done.messages);
            if (matchesAny(config.exclude(), text)) { excluded++; return; }
            boolean nginx = LogSegment.SOURCE_NGINX_ERROR.equals(segment.source());
            sink.accept(new Candidate(segment.source(), segment.serverId(), segment.serverName(), segment.containerName(),
                segment.projectId(), environment, done.first, done.last, done.head, List.copyOf(done.messages),
                List.copyOf(done.excerpt), 1, OOM.matcher(text).find(), CONNECTION.matcher(text).find(),
                nginx && NGINX_SEVERE.matcher(text).find(), false, null));
        }

        private boolean matchesAny(List<Pattern> patterns, String text) {
            if (patterns == null || patterns.isEmpty()) return false;
            for (Pattern pattern : patterns) {
                try {
                    if (pattern.matcher(new LogMaskingService.BudgetedSequence(text, PATTERN_LINE_BUDGET)).find()) return true;
                } catch (LogMaskingService.BudgetExceeded exceeded) {
                    patternTimeouts++;
                }
            }
            return false;
        }
    }

    /** 5xx 급증 후보의 머리 줄. 숫자는 시그니처 정규화에서 지워지므로 상태 코드가 바뀌어도 같은 사건이다. */
    static String surgeHead(String status) { return "Nginx 5xx 급증 HTTP " + status; }

    static String status(String message) {
        Matcher quoted = STATUS_QUOTED.matcher(message);
        if (quoted.find()) return quoted.group(1);
        Matcher json = STATUS_JSON.matcher(message);
        return json.find() ? json.group(1) : null;
    }

    private static String topStatus(Http5xxCounter.Minute minute) {
        return minute.statuses.entrySet().stream().max(Map.Entry.<String, Integer>comparingByValue().thenComparing(Map.Entry.comparingByKey()))
            .map(Map.Entry::getKey).orElse("5xx");
    }

    private static String statusSummary(Http5xxCounter.Minute minute) {
        return String.join(", ", minute.statuses.entrySet().stream().sorted(Map.Entry.comparingByKey())
            .map(e -> e.getKey() + " " + e.getValue() + "건").toList());
    }

    static String format(LogStore.StoredLine line, String message) {
        return LogQueryService.kstMicros(line.tsMicros()).substring(11) + "  " + clip(message);
    }

    static String clip(String message) {
        return message.length() > MAX_LINE_CHARS ? message.substring(0, MAX_LINE_CHARS) + "…" : message;
    }
}
