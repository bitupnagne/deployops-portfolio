package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/** r19 AI 판단: 엄격한 JSON 파싱과 실패(형식·시간 초과) 처리, 프롬프트 맥락. */
class LogWatchJudgeTest {
    private final LogWatchJudge judge = new LogWatchJudge(mock(AiChatService.class), JsonMapper.builder().build());

    @Test
    @DisplayName("약속한 JSON 을 꺼낸다(생각 블록·코드 블록·앞뒤 말은 무시)")
    void parsesStrictJson() {
        var plain = judge.parse("{\"verdict\":\"TRANSIENT\",\"severity\":2,\"reason\":\"외부 연동이 잠깐 끊겼다가 재시도로 성공했습니다.\",\"action\":[\"재발 여부 지켜보기\"]}");
        assertThat(plain).isPresent();
        assertThat(plain.get().verdict()).isEqualTo("TRANSIENT");
        assertThat(plain.get().severity()).isEqualTo(2);
        var wrapped = judge.parse("<think>\nlet me think {not json}\n</think>\n```json\n{\"verdict\":\"outage\",\"severity\":\"5\","
            + "\"reason\":\"첫 줄\\n둘째 줄\\n셋째 줄\",\"action\":\"- DB 확인\\n- 풀 확인\\n- 로그 확인\\n- 넷째\"}\n```\n끝");
        assertThat(wrapped).isPresent();
        assertThat(wrapped.get().verdict()).isEqualTo("OUTAGE");
        assertThat(wrapped.get().reason()).isEqualTo("첫 줄\n둘째 줄");
        assertThat(wrapped.get().actions()).containsExactly("DB 확인", "풀 확인", "로그 확인");
        assertThat(judge.parse("{\"verdict\":\"장애\",\"severity\":4,\"reason\":\"한국어 판정\",\"action\":[\"확인\"]}").orElseThrow().verdict())
            .isEqualTo("OUTAGE");
        assertThat(judge.parse("{\"verdict\":\"IGNORE\",\"severity\":1,\"reason\":\"예상된 기록입니다.\",\"action\":[]}")).isPresent();
    }

    @Test
    @DisplayName("값이 약속과 다르면(판정·심각도·한국어·조치 없음·JSON 아님) 실패로 본다")
    void rejectsInvalidAnswers() {
        assertThat(judge.parse("장애입니다")).isEmpty();
        assertThat(judge.parse("{\"verdict\":\"CRITICAL\",\"severity\":5,\"reason\":\"장애\",\"action\":[\"확인\"]}")).isEmpty();
        assertThat(judge.parse("{\"verdict\":\"ERROR\",\"severity\":9,\"reason\":\"오류\",\"action\":[\"확인\"]}")).isEmpty();
        assertThat(judge.parse("{\"verdict\":\"ERROR\",\"severity\":3,\"reason\":\"Database is down\",\"action\":[\"check\"]}")).isEmpty();
        assertThat(judge.parse("{\"verdict\":\"ERROR\",\"severity\":3,\"reason\":\"오류입니다\",\"action\":[]}")).isEmpty();
        assertThat(judge.parse("{\"verdict\":\"ERROR\",\"severity\":3,\"reason\":\"오류입니다\",\"action\":[\"check DB\"]}")).isEmpty();
        assertThat(judge.parse("{\"verdict\":\"ERROR\",\"severity\":3,\"reason\":\"오류\"")).isEmpty();
        assertThat(judge.parse(null)).isEmpty();
    }

    @Test
    @DisplayName("프롬프트에는 프로젝트·환경·서버·건수 맥락과 '지어내지 말 것'이 들어가고 발췌는 3,000자로 자른다")
    void promptCarriesContext() {
        String prompt = LogWatchJudge.prompt(new LogWatchJudge.Context("결제 API", 12L, "PROD", "컨테이너 로그", "deploy-pay-1",
            "WAS1, WAS2", 3, 17, "2026-11-23 10:00:00", "2026-11-23 10:29:00", "java.sql.SQLException", "ERROR", 3, "x".repeat(5000)));
        assertThat(prompt).contains("프로젝트: 결제 API", "환경: PROD", "서버: WAS1, WAS2", "이번 1분 주기 건수: 3 / 누적 건수: 17",
            "예외 클래스: java.sql.SQLException", "(발췌 일부 생략)");
        assertThat(prompt.length()).isLessThan(4000);
        assertThat(LogWatchJudge.SYSTEM_PROMPT).contains("지어내지 마세요", "JSON 객체 하나만");
        assertThat(LogWatchJudge.KOREAN_ONLY).contains("한국어로만");
    }

    @Test
    @DisplayName("모델 응답이 시간 초과면 연결 문제(transport)로 돌려준다 — 가짜 OpenAI 호환 서버")
    void timeoutIsTransportFailure(@TempDir Path root) throws Exception {
        try (var kit = new LogWatchTestKit(root);
             var llm = new LogWatchTestKit.FakeLlm(body -> "{\"verdict\":\"ERROR\",\"severity\":3,\"reason\":\"늦은 답\",\"action\":[\"확인\"]}")) {
            kit.enableAi(llm);
            llm.delayMs = 3000;
            var context = new LogWatchJudge.Context(null, null, null, "Nginx 오류 로그", null, "WEB8", 1, 1, "-", "-", null, "ERROR", 3, "[error] x");
            var slow = kit.judge.judge(context, 128, 1);
            assertThat(slow.ok()).isFalse();
            assertThat(slow.transport()).isTrue();
            assertThat(slow.failure()).contains("시간");
            llm.delayMs = 0;
            var fast = kit.judge.judge(context, 128, 5);
            assertThat(fast.ok()).isTrue();
            assertThat(fast.model()).isEqualTo("qwen-test-27b");
            assertThat(llm.requests.getLast()).contains("\"max_tokens\":128", "\"temperature\":0.1");
        }
    }
}
