package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.LogWatchIncident;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * r19 AI 판단. 사건 하나의 맥락(프로젝트·환경·서버·건수)과 가린 발췌를 OpenAI 호환 모델(사내 Ollama·vLLM 권장)에 보내고
 * 엄격한 JSON 답 하나만 받는다. 답이 형식에 맞지 않거나(JSON 아님·값 범위 밖·한국어 아님) 시간이 넘으면 실패로 돌려주고,
 * 호출하는 쪽이 규칙 판정으로 대체한다.
 */
@Component
public class LogWatchJudge {
    static final int MAX_EXCERPT_CHARS = 3_000;
    static final String KOREAN_ONLY =
        "\n\n[언어 규칙] reason 과 action 은 반드시 한국어로만 작성하세요. 중국어·영어 등 다른 언어를 섞지 마세요."
            + " JSON 키 이름과 verdict 값만 위에 적은 영문 그대로 씁니다.";
    static final String SYSTEM_PROMPT = """
        당신은 사내 배포 시스템의 로그 감시 도우미입니다. 운영 서버 로그에서 규칙으로 뽑은 오류 발췌 하나를 보고,
        서비스 장애인지, 곧 회복될 일시 오류인지, 무시해도 되는지 판단합니다.

        규칙:
        1. 아래에 주어진 맥락과 로그 발췌에 있는 사실만 근거로 씁니다. 로그 밖의 사실(원인 추측, 배포 이력, 사용자 수, 영향 범위 등)을
           지어내지 마세요. 로그만으로 알 수 없으면 "로그만으로는 알 수 없음"이라고 씁니다.
        2. verdict 는 다음 넷 중 하나입니다.
           - OUTAGE: 서비스 장애. 요청이 계속 실패하거나 핵심 기능·프로세스가 멈춘 것으로 보임(메모리 부족, 연결 거부 반복, 5xx 급증 등).
           - ERROR: 조치가 필요한 오류지만 서비스 전체 장애로 보이지는 않음.
           - TRANSIENT: 재시도·일시적 네트워크 끊김 등 곧 회복될 것으로 보이는 오류.
           - IGNORE: 정상 동작 중 남은 무해한 기록(예상된 예외, 디버그용 출력 등).
        3. severity 는 1(가장 가벼움)부터 5(가장 심각)까지의 정수입니다.
        4. reason 은 판단 근거를 한국어 2줄 이내로, action 은 담당자가 확인할 것 1~3개를 짧은 한국어 문장 배열로 씁니다.
        5. 출력은 JSON 객체 하나만 씁니다. 설명, 마크다운, 코드 블록, 생각 과정을 쓰지 마세요. 형식:
        {"verdict":"OUTAGE|ERROR|TRANSIENT|IGNORE","severity":3,"reason":"근거 한두 줄","action":["확인할 것"]}
        """;
    private static final Pattern THINK = Pattern.compile("(?is)<think>.*?</think>");
    private static final Pattern FENCE = Pattern.compile("(?s)```(?:json)?");
    private static final Pattern HANGUL = Pattern.compile("[\\uAC00-\\uD7A3]");
    private static final Map<String, String> KOREAN_VERDICTS = Map.of("장애", LogWatchIncident.OUTAGE, "오류", LogWatchIncident.ERROR,
        "일시", LogWatchIncident.TRANSIENT, "일시 오류", LogWatchIncident.TRANSIENT, "무시", LogWatchIncident.IGNORE);

    private final AiChatService ai;
    private final ObjectMapper mapper;

    public LogWatchJudge(AiChatService ai, ObjectMapper mapper) { this.ai = ai; this.mapper = mapper; }

    /** 판단에 넘길 맥락. 발췌는 이미 가린 값이어야 한다. */
    public record Context(String projectName, Long projectId, String environment, String sourceLabel, String containers,
                          String servers, long cycleCount, long totalCount, String firstSeenKst, String lastSeenKst,
                          String exceptionClass, String ruleVerdict, int ruleSeverity, String excerpt) { }

    public record Parsed(String verdict, int severity, String reason, List<String> actions) { }

    /** 결과. ok 가 false 이면 failure 에 사유(화면 "AI 판단 없음" 옆에 보임), transport 이면 연결·시간 초과 문제. */
    public record Outcome(boolean ok, Parsed parsed, String model, String failure, boolean transport) { }

    public Outcome judge(Context context, int maxTokens, int timeoutSec) {
        String model;
        try { model = ai.modelName(); } catch (RuntimeException e) { model = null; }
        AiChatService.AiAnswer answer;
        try {
            answer = ai.answerBounded(SYSTEM_PROMPT + KOREAN_ONLY, prompt(context), maxTokens, timeoutSec, 0.1);
        } catch (AiChatService.AiException e) {
            return new Outcome(false, null, model, shorten(e.getMessage()), true);
        } catch (RuntimeException e) {
            return new Outcome(false, null, model, "AI 호출 실패(" + e.getClass().getSimpleName() + ")", true);
        }
        Optional<Parsed> parsed = parse(answer.text());
        if (parsed.isEmpty())
            return new Outcome(false, null, model, answer.truncated() ? "AI 답이 토큰 상한에서 끊겨 형식이 맞지 않음" : "AI 답이 약속한 JSON 형식이 아님", false);
        return new Outcome(true, parsed.get(), model, null, false);
    }

    static String prompt(Context c) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("[맥락]\n");
        sb.append("프로젝트: ").append(c.projectName() == null ? (c.projectId() == null ? "없음(서버 공용 로그)" : "프로젝트 #" + c.projectId()) : c.projectName()).append('\n');
        sb.append("환경: ").append(c.environment() == null ? "알 수 없음" : c.environment()).append('\n');
        sb.append("로그 종류: ").append(c.sourceLabel()).append(c.containers() == null || c.containers().isBlank() ? "" : " (컨테이너 " + c.containers() + ")").append('\n');
        sb.append("서버: ").append(c.servers() == null ? "-" : c.servers()).append('\n');
        sb.append("이번 1분 주기 건수: ").append(c.cycleCount()).append(" / 누적 건수: ").append(c.totalCount()).append('\n');
        sb.append("처음 기록: ").append(c.firstSeenKst()).append(" KST / 마지막 기록: ").append(c.lastSeenKst()).append(" KST\n");
        if (c.exceptionClass() != null) sb.append("예외 클래스: ").append(c.exceptionClass()).append('\n');
        sb.append("규칙 판정(참고용): ").append(c.ruleVerdict()).append(", 심각도 ").append(c.ruleSeverity()).append('\n');
        String excerpt = c.excerpt() == null ? "" : c.excerpt();
        if (excerpt.length() > MAX_EXCERPT_CHARS) excerpt = excerpt.substring(0, MAX_EXCERPT_CHARS) + "\n…(발췌 일부 생략)";
        sb.append("\n[로그 발췌 — 비밀값은 *** 로 가림, 시각은 KST]\n").append(excerpt).append('\n');
        sb.append("\n위 내용만 근거로 판단해 JSON 객체 하나만 답하세요.");
        return sb.toString();
    }

    /** 모델 답에서 약속한 JSON 을 꺼내 검증한다. 맞지 않으면 빈 값. */
    Optional<Parsed> parse(String text) {
        if (text == null) return Optional.empty();
        String body = THINK.matcher(text).replaceAll("");
        int closeThink = body.lastIndexOf("</think>");
        if (closeThink >= 0) body = body.substring(closeThink + "</think>".length());
        body = FENCE.matcher(body).replaceAll("").strip();
        int start = body.indexOf('{'), end = body.lastIndexOf('}');
        if (start < 0 || end <= start) return Optional.empty();
        JsonNode root;
        try { root = mapper.readTree(body.substring(start, end + 1)); }
        catch (RuntimeException invalid) { return Optional.empty(); }
        if (root == null || !root.isObject()) return Optional.empty();
        String verdict = verdict(root.path("verdict").asText(""));
        if (verdict == null) return Optional.empty();
        JsonNode severityNode = root.path("severity");
        int severity;
        if (severityNode.isIntegralNumber()) severity = severityNode.asInt();
        else if (severityNode.isTextual() && severityNode.asText().strip().matches("[1-5]")) severity = Integer.parseInt(severityNode.asText().strip());
        else return Optional.empty();
        if (severity < 1 || severity > 5) return Optional.empty();
        String reason = root.path("reason").asText("").strip();
        if (reason.isEmpty() || !HANGUL.matcher(reason).find()) return Optional.empty();
        List<String> lines = reason.lines().map(String::strip).filter(s -> !s.isEmpty()).limit(2).toList();
        reason = shorten(String.join("\n", lines), 300);
        List<String> actions = new ArrayList<>();
        JsonNode action = root.has("action") ? root.path("action") : root.path("actions");
        if (action.isArray()) {
            for (JsonNode item : action) if (item.isTextual() && !item.asText().isBlank()) actions.add(shorten(item.asText().strip(), 120));
        } else if (action.isTextual()) {
            action.asText().lines().map(s -> s.replaceFirst("^\\s*(?:[-*·•]|\\d+[.)])\\s*", "").strip())
                .filter(s -> !s.isEmpty()).forEach(s -> actions.add(shorten(s, 120)));
        }
        List<String> kept = actions.stream().limit(3).toList();
        if (kept.isEmpty() && !LogWatchIncident.IGNORE.equals(verdict)) return Optional.empty();
        if (kept.stream().anyMatch(item -> !HANGUL.matcher(item).find())) return Optional.empty();
        return Optional.of(new Parsed(verdict, severity, reason, kept));
    }

    private static String verdict(String raw) {
        String value = raw.strip();
        String upper = value.toUpperCase(Locale.ROOT);
        if (List.of(LogWatchIncident.OUTAGE, LogWatchIncident.ERROR, LogWatchIncident.TRANSIENT, LogWatchIncident.IGNORE).contains(upper)) return upper;
        return KOREAN_VERDICTS.get(value);
    }

    private static String shorten(String value) { return shorten(value, 200); }
    private static String shorten(String value, int max) {
        if (value == null) return null;
        return value.length() > max ? value.substring(0, max) + "…" : value;
    }
}
