package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.deployops.domain.LogSegment;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** r19 후보 고르기(스택 묶기·문맥·고아 스택·제외·Nginx 수준·5xx 급증)와 시그니처 정규화. */
class LogWatchDetectorTest {
    private static final long T0 = LogTestDb.micros("2026-11-23T01:29:00Z");

    private static LogSegment segment(String source) {
        return new LogSegment(1L, 7, "WAS7", source, LogSegment.SOURCE_CONTAINER.equals(source) ? 12L : null, null, "PROD",
            LogSegment.SOURCE_CONTAINER.equals(source) ? "deploy-pay-1" : null, null, 1, "x", null, null, 0, 0, 0, false, null, null, "OK", null, null);
    }

    private static List<LogWatchDetector.Candidate> run(String source, LogWatchDetector.Config config, LogWatchDetector.Http5xxCounter http,
                                                        String... lines) {
        List<LogWatchDetector.Candidate> out = new ArrayList<>();
        LogWatchDetector.Session session = new LogWatchDetector.Session(segment(source), "PROD", config, http, out::add);
        long ts = T0;
        for (String line : lines) {
            long at = ts;
            if (line.startsWith("+")) { at = ts + Long.parseLong(line.substring(1, line.indexOf(' '))) * 1000; line = line.substring(line.indexOf(' ') + 1); }
            session.accept(new LogStore.StoredLine(at, "out", line));
            ts = at;
        }
        session.finish();
        return out;
    }

    private static LogWatchDetector.Config config(int context) {
        return new LogWatchDetector.Config(context, List.of(), List.of(), 20);
    }

    @Test
    @DisplayName("스택트레이스(예외 줄·at·Caused by·... n more)는 한 덩어리, 앞뒤 문맥 줄이 붙는다")
    void stackTraceIsOneBlockWithContext() {
        var found = run(LogSegment.SOURCE_CONTAINER, config(2), new LogWatchDetector.Http5xxCounter(),
            "INFO a", "INFO b", "INFO c",
            "ERROR 요청 실패",
            "java.lang.NullPointerException: x",
            "\tat com.x.A.run(A.java:1)",
            "Caused by: java.io.IOException: boom",
            "\t... 3 more",
            "+3000 INFO d", "INFO e", "INFO f");
        assertThat(found).hasSize(1);
        var c = found.getFirst();
        assertThat(c.head()).isEqualTo("ERROR 요청 실패");
        assertThat(c.block()).hasSize(5);
        assertThat(String.join("\n", c.excerpt())).contains("INFO b", "INFO c", "... 3 more", "INFO d", "INFO e").doesNotContain("INFO a", "INFO f");
        assertThat(LogWatchSignature.exceptionClass(c.block())).isEqualTo("java.io.IOException");
    }

    @Test
    @DisplayName("R2: 머리 줄 바로 뒤 빈 줄 하나는 흡수하고 예외 클래스·스택 줄이 오면 같은 덩어리로 잇는다")
    void blankLineAfterHeadIsAbsorbedBeforeException() {
        var found = run(LogSegment.SOURCE_CONTAINER, config(1), new LogWatchDetector.Http5xxCounter(),
            "INFO 앞",
            "2026-11-26T05:13:50.866Z ERROR 1 --- [app] [io-8080-exec-10] com.x.App : 주문 조회 실패 order=101",
            "",
            "java.lang.IllegalStateException: order service failed",
            "\tat com.x.App.boom(App.java:34)",
            "",
            "INFO 뒤", "INFO 더 뒤");
        assertThat(found).hasSize(1);
        var c = found.getFirst();
        assertThat(c.head()).contains("주문 조회 실패");
        assertThat(c.block()).hasSize(3);
        assertThat(LogWatchSignature.exceptionClass(c.block())).isEqualTo("java.lang.IllegalStateException");
        assertThat(String.join("\n", c.excerpt())).contains("INFO 앞", "App.boom").doesNotContain("INFO 뒤");

        var bare = run(LogSegment.SOURCE_CONTAINER, config(0), new LogWatchDetector.Http5xxCounter(),
            "ERROR 머리", "", "Caused by: java.io.IOException: x", "\t... 3 more");
        assertThat(bare).hasSize(1);
        assertThat(bare.getFirst().block()).hasSize(3);
    }

    @Test
    @DisplayName("R2: 빈 줄 뒤 일반 로그는 덩어리에 안 붙고, 빈 줄이 둘 이상이면 덩어리를 닫는다")
    void blankLineThenPlainLineOrTwoBlanksCloses() {
        var plain = run(LogSegment.SOURCE_CONTAINER, config(0), new LogWatchDetector.Http5xxCounter(),
            "ERROR 첫 오류", "", "INFO 정상 처리", "\tat com.x.A.run(A.java:1)");
        assertThat(plain).hasSize(2);
        assertThat(plain.getFirst().block()).containsExactly("ERROR 첫 오류");

        var context = run(LogSegment.SOURCE_CONTAINER, config(2), new LogWatchDetector.Http5xxCounter(),
            "ERROR 첫 오류", "", "INFO 정상 처리", "INFO 그다음");
        assertThat(context).hasSize(1);
        assertThat(context.getFirst().block()).containsExactly("ERROR 첫 오류");
        assertThat(String.join("\n", context.getFirst().excerpt())).contains("INFO 정상 처리").doesNotContain("INFO 그다음");

        var twoBlanks = run(LogSegment.SOURCE_CONTAINER, config(0), new LogWatchDetector.Http5xxCounter(),
            "ERROR 첫 오류", "", "", "java.lang.IllegalStateException: 따로");
        assertThat(twoBlanks).hasSize(2);
        assertThat(twoBlanks.getFirst().block()).containsExactly("ERROR 첫 오류");
        assertThat(twoBlanks.get(1).head()).contains("IllegalStateException");
    }

    @Test
    @DisplayName("R2: 시그니처 정규화는 로그 머리의 스레드 이름 대괄호를 지우고 로거 이름·메시지는 남긴다")
    void signatureDropsThreadName() {
        String a = LogWatchSignature.normalize("2026-11-26T05:13:50.866Z ERROR 1 --- [r7-fresh-service] [io-8080-exec-10] com.portfolio.qa.Application : 주문 조회 실패 order=101");
        String b = LogWatchSignature.normalize("2026-11-26T05:13:51.883Z ERROR 1 --- [r7-fresh-service] [nio-8080-exec-2] com.portfolio.qa.Application : 주문 조회 실패 order=102");
        assertThat(a).isEqualTo(b).contains("com.portfolio.qa.Application", "주문 조회 실패").doesNotContain("exec", "r7-fresh");
        String c = LogWatchSignature.normalize("2026-11-26 05:13:50.866 ERROR 1 --- [           main] o.s.b.SpringApplication : 시작 실패");
        assertThat(c).contains("o.s.b.SpringApplication", "시작 실패").doesNotContain("main");
        String d = LogWatchSignature.normalize("10:00:00.123 [http-nio-8080-exec-1] ERROR c.e.PayService - 승인 실패 [code=ABC]");
        String e = LogWatchSignature.normalize("10:00:01.456 [pool-3-thread-12] ERROR c.e.PayService - 승인 실패 [code=ABC]");
        assertThat(d).isEqualTo(e).contains("ERROR c.e.PayService - 승인 실패 [code=ABC]").doesNotContain("thread", "http-nio");
        String f = LogWatchSignature.normalize("2026-11-26 10:00:00,123 ERROR [worker-7] com.x.Job - 실패");
        assertThat(f).contains("ERROR", "com.x.Job - 실패").doesNotContain("worker");
    }

    @Test
    @DisplayName("구간 첫머리의 스택 줄은 앞 구간 덩어리의 꼬리로 보고 건너뛴다. 중간의 머리 없는 스택은 후보가 된다")
    void orphanStackAtChunkStartIsSkipped() {
        var found = run(LogSegment.SOURCE_CONTAINER, config(0), new LogWatchDetector.Http5xxCounter(),
            "\tat com.x.A.run(A.java:1)", "\t... 2 more", "INFO 정상", "+5000 \tat com.y.B.go(B.java:9)");
        assertThat(found).hasSize(1);
        assertThat(found.getFirst().head()).contains("com.y.B.go");
    }

    @Test
    @DisplayName("2초 넘게 떨어진 들여쓴 줄은 같은 덩어리가 아니다")
    void distantIndentedLineIsNotPartOfBlock() {
        var found = run(LogSegment.SOURCE_CONTAINER, config(0), new LogWatchDetector.Http5xxCounter(),
            "ERROR 첫 오류", "+5000   payload dump", "ERROR 둘째 오류");
        assertThat(found).extracting(LogWatchDetector.Candidate::head).containsExactly("ERROR 첫 오류", "ERROR 둘째 오류");
        assertThat(found.getFirst().block()).hasSize(1);
    }

    @Test
    @DisplayName("Exception 으로 끝나는 단어만 후보다(ExceptionHandler 같은 이름은 아님). 추가·제외 패턴을 지킨다")
    void triggersAndPatterns() {
        var cfg = new LogWatchDetector.Config(0, List.of(Pattern.compile("결제 승인 거절")), List.of(Pattern.compile("TimeoutException")), 20);
        var found = run(LogSegment.SOURCE_CONTAINER, cfg, new LogWatchDetector.Http5xxCounter(),
            "INFO ExceptionHandler registered",
            "+3000 WARN java.util.concurrent.TimeoutException: 느림",
            "+3000 INFO 결제 승인 거절 코드 51",
            "+3000 WARN 재시도 java.net.SocketException: reset");
        assertThat(found).extracting(LogWatchDetector.Candidate::head)
            .containsExactly("INFO 결제 승인 거절 코드 51", "WARN 재시도 java.net.SocketException: reset");
    }

    @Test
    @DisplayName("Nginx 오류 로그는 [error]·[crit]·[alert]·[emerg] 만 후보이고 crit 이상은 장애 신호다")
    void nginxErrorLevels() {
        var found = run(LogSegment.SOURCE_NGINX_ERROR, config(0), new LogWatchDetector.Http5xxCounter(),
            "2026/11/23 10:29:00 [warn] 1#1: 느린 응답",
            "2026/11/23 10:29:01 [error] 1#1: *5 connect() failed (111: Connection refused) while connecting to upstream",
            "2026/11/23 10:29:02 [crit] 1#1: SSL_do_handshake() failed");
        assertThat(found).hasSize(2);
        assertThat(found.get(0).connection()).isTrue();
        assertThat(found.get(0).nginxSevere()).isFalse();
        assertThat(found.get(1).nginxSevere()).isTrue();
    }

    @Test
    @DisplayName("5xx 는 서버·분별로 세고 기준에 닿을 때 한 번 내며, 주기를 넘어 같은 분을 이어 센다")
    void http5xxSurgeAcrossChunks() {
        var http = new LogWatchDetector.Http5xxCounter();
        var cfg = new LogWatchDetector.Config(0, List.of(), List.of(), 5);
        String[] first = new String[4], second = new String[3];
        for (int i = 0; i < 4; i++) first[i] = "1.2.3.4 - - [x] \"GET /a HTTP/1.1\" 503 1 \"-\" \"ua\"";
        for (int i = 0; i < 3; i++) second[i] = "1.2.3.4 - - [x] \"GET /a HTTP/1.1\" 502 1 \"-\" \"ua\"";
        assertThat(run(LogSegment.SOURCE_NGINX_ACCESS, cfg, http, first)).isEmpty();
        var found = run(LogSegment.SOURCE_NGINX_ACCESS, cfg, http, second);
        assertThat(found).hasSize(3);
        assertThat(found.get(0).excerpt()).isNotNull();
        assertThat(found.get(0).count()).isEqualTo(5);
        assertThat(found.get(1).excerpt()).isNull();
        assertThat(found.get(1).count()).isEqualTo(1);
        assertThat(found.get(2).excerpt()).isNull();
        assertThat(String.join("\n", found.get(0).excerpt())).contains("5xx 5건", "502 1건", "503 4건");
        assertThat(LogWatchDetector.status("{\"status\":504,\"uri\":\"/x\"}")).isEqualTo("504");
        http.prune(T0 + 120_000_000L);
        assertThat(http.size()).isZero();
    }

    @Test
    @DisplayName("관리자 패턴이 역추적 폭주를 일으켜도 감시는 멈추지 않는다(예산 초과는 불일치로 본다)")
    void catastrophicPatternIsBudgeted() {
        var cfg = new LogWatchDetector.Config(0, List.of(Pattern.compile("(a+)+b")), List.of(), 20);
        List<LogWatchDetector.Candidate> out = new ArrayList<>();
        var session = new LogWatchDetector.Session(segment(LogSegment.SOURCE_CONTAINER), "PROD", cfg, new LogWatchDetector.Http5xxCounter(), out::add);
        session.accept(new LogStore.StoredLine(T0, "out", "a".repeat(5000) + "!"));
        session.finish();
        assertThat(out).isEmpty();
        assertThat(session.patternTimeouts).isEqualTo(1);
    }

    @Test
    @DisplayName("시그니처 정규화는 시각·숫자·UUID·IP·16진수를 지워 같은 오류를 같은 값으로 만든다")
    void signatureNormalization() {
        String a = LogWatchSignature.normalize("2026-11-23 10:30:00.123 ERROR 4412 --- [nio-8080-exec-3] 주문 ORD-20261123-0001 실패 user=7c9e6679-7425-40de-944b-e07fc1f90ae7 from 10.1.2.3:55210 trace=af83c0d1e2b3");
        String b = LogWatchSignature.normalize("2026-11-24T08:01:59Z ERROR 17 --- [nio-8080-exec-11] 주문 ORD-20261124-0932 실패 user=1b4e28ba-2fa1-11d2-883f-0016d3cca427 from 172.16.0.9:1024 trace=0d1e2b3af83c");
        assertThat(a).isEqualTo(b).doesNotContainPattern("\\d");
        assertThat(LogWatchSignature.hash(12L, "PROD", "CONTAINER", "java.lang.X", a))
            .isEqualTo(LogWatchSignature.hash(12L, "PROD", "CONTAINER", "java.lang.X", b))
            .isNotEqualTo(LogWatchSignature.hash(13L, "PROD", "CONTAINER", "java.lang.X", a))
            .isNotEqualTo(LogWatchSignature.hash(12L, "TEST", "CONTAINER", "java.lang.X", a))
            .hasSize(64);
        assertThat(LogWatchSignature.normalize("x".repeat(400))).hasSize(LogWatchSignature.MAX_NORMALIZED);
        assertThat(LogWatchSignature.exceptionClass(List.of("ERROR boom", "org.springframework.web.client.ResourceAccessException: I/O error",
            "\tat org.x.Y.z(Y.java:1)"))).isEqualTo("org.springframework.web.client.ResourceAccessException");
        assertThat(LogWatchSignature.exceptionClass(List.of("ERROR 단순 메시지"))).isNull();
        assertThat(LogWatchSignature.searchHint(null, "2026-11-23 ERROR 결제 모듈 초기화 실패 code=12")).isEqualTo("ERROR 결제 모듈 초기화 실패 code=");
    }

    @Test
    @DisplayName("규칙 판정: 메모리 부족·5xx 급증·연결 실패 반복은 장애, 한 번의 연결 실패와 그 밖은 오류")
    void ruleVerdicts() {
        assertThat(LogWatchRules.judge(new LogWatchRules.Signals(true, false, false, false, null, 1, "CONTAINER", null)).verdict()).isEqualTo("OUTAGE");
        assertThat(LogWatchRules.judge(new LogWatchRules.Signals(false, false, false, true, "502", 30, "NGINX_ACCESS", null)).reason()).contains("502");
        assertThat(LogWatchRules.judge(new LogWatchRules.Signals(false, true, false, false, null, 3, "CONTAINER", null)).verdict()).isEqualTo("OUTAGE");
        assertThat(LogWatchRules.judge(new LogWatchRules.Signals(false, true, false, false, null, 1, "CONTAINER", null)).verdict()).isEqualTo("ERROR");
        var plain = LogWatchRules.judge(new LogWatchRules.Signals(false, false, false, false, null, 1, "CONTAINER", "java.lang.NullPointerException"));
        assertThat(plain.verdict()).isEqualTo("ERROR");
        assertThat(plain.reason()).contains("NullPointerException", "규칙으로만");
        var worse = LogWatchRules.worse(plain, LogWatchRules.judge(new LogWatchRules.Signals(true, false, false, false, null, 1, "CONTAINER", null)));
        assertThat(worse.verdict()).isEqualTo("OUTAGE");
    }
}
