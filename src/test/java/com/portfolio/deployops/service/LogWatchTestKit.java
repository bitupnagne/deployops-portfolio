package com.portfolio.deployops.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.SystemSetting;
import com.portfolio.deployops.domain.User;
import com.portfolio.deployops.domain.UserRole;
import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.repository.LogWatchRepository;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

/**
 * r19 로그 감시 시험 도구: {@link LogTestDb}(H2 + V68 + 실제 LogStore)에 V70 을 더하고, 감시 서비스·설정·가짜 OpenAI 호환 서버를 묶는다.
 * 로그는 실제 수집 경로(LogIngestService)로 넣는다 — 세그먼트·커서·gzip member 경계가 운영과 같다.
 */
final class LogWatchTestKit implements AutoCloseable {
    final LogTestDb db;
    final LogWatchRepository repository;
    final LogWatchSettingsService watchSettings;
    final SystemSettingService systemSettings = mock(SystemSettingService.class);
    final Map<String, String> ai = new HashMap<>();
    final AiChatService aiChat;
    final LogWatchJudge judge;
    final List<IncidentNotifier.Notice> notices = new CopyOnWriteArrayList<>();
    final LogWatchService watch;
    FakeLlm llm;
    private int cursorSeq;

    LogWatchTestKit(Path root) throws Exception {
        db = new LogTestDb(root);
        try (var c = db.ds.getConnection()) {
            ScriptUtils.executeSqlScript(c, new FileSystemResource("src/main/resources/db/migration/V70__ai_log_watch.sql"));
            try (var st = c.createStatement()) {
                st.execute("CREATE TABLE project(id BIGINT PRIMARY KEY, name VARCHAR(255))");
                st.execute("INSERT INTO project VALUES(12,'결제 API'),(13,'회원 API')");
            }
        }
        doAnswer(invocation -> {
            SystemSetting row = invocation.getArgument(0);
            db.settingRows.removeIf(existing -> existing.getSettingKey().equals(row.getSettingKey()));
            db.settingRows.add(row);
            return row;
        }).when(db.settingsRepository).save(any());
        repository = new LogWatchRepository(db.jdbc);
        watchSettings = new LogWatchSettingsService(db.settingsRepository, db.settings);
        when(systemSettings.get(anyString(), any())).thenAnswer(inv -> ai.getOrDefault(inv.getArgument(0), inv.getArgument(1)));
        when(systemSettings.getCategory("ai")).thenAnswer(inv -> new HashMap<>(ai));
        aiChat = new AiChatService(systemSettings, db.mapper);
        judge = new LogWatchJudge(aiChat, db.mapper);
        watch = newWatch();
    }

    LogWatchService newWatch() {
        LogWatchService service = new LogWatchService(watchSettings, db.settings, repository, db.store, db.masking, db.servers, aiChat,
            judge, List.of(notices::add), db.tx);
        service.setClock(db.clock);
        return service;
    }

    /** 감시 설정 한 줄(category=logwatch). 캐시를 비운다. */
    void watchSetting(String key, String value) {
        db.settingRows.removeIf(row -> row.getSettingKey().equals(key));
        db.settingRows.add(SystemSetting.builder().settingKey(key).settingValue(value).category(LogWatchSettingsService.CATEGORY).build());
        resetCache();
    }

    void resetCache() {
        try {
            var field = LogWatchSettingsService.class.getDeclaredField("cached");
            field.setAccessible(true);
            field.set(watchSettings, null);
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }

    /** 감시를 켜고 시작 기준 시각을 정한다(UTC ISO). AI 판단은 기본으로 끈다. */
    void enable(String startedAtUtc) {
        watchSetting(LogWatchSettingsService.ENABLED, "true");
        watchSetting(LogWatchSettingsService.AI_ENABLED, "false");
        watchSetting(LogWatchSettingsService.STARTED_AT, startedAtUtc);
    }

    /** WAS7 의 journal 로그 한 묶음. 커서는 자동으로 이어 붙인다. */
    LogIngestService.Outcome sendWas(List<AgentProtocol.LogEntry> entries) throws Exception {
        String previous = cursorSeq == 0 ? null : "w" + cursorSeq;
        String next = "w" + (++cursorSeq);
        return db.send(previous, next, entries);
    }

    private int webSeq;

    LogIngestService.Outcome sendWebAccess(List<AgentProtocol.LogEntry> entries) throws Exception {
        String previous = webSeq == 0 ? null : "a" + webSeq;
        String next = "a" + (++webSeq);
        return db.send(LogTestDb.WEB_AUTH, AgentProtocol.STREAM_NGINX_ACCESS, previous, next, entries);
    }

    static AgentProtocol.LogEntry line(String ts, String message) {
        return new AgentProtocol.LogEntry(LogTestDb.micros(ts), "deploy-pay-1", 12L, 31L, "PROD", "WAS", "out", message, null);
    }

    static AgentProtocol.LogEntry nginx(String ts, String message) {
        return new AgentProtocol.LogEntry(LogTestDb.micros(ts), null, null, null, null, null, null, message, null);
    }

    /** 자바 스택트레이스 한 덩어리(같은 시각). */
    static List<AgentProtocol.LogEntry> stack(String ts, String orderId) {
        List<AgentProtocol.LogEntry> rows = new ArrayList<>();
        rows.add(line(ts, "2026-11-23 10:30:00.100 ERROR 1 --- [nio-8080-exec-" + orderId.length() + "] c.i.pay.OrderController : 주문 " + orderId + " 처리 실패 password=hunter2"));
        rows.add(line(ts, "java.lang.IllegalStateException: order " + orderId + " not found"));
        rows.add(line(ts, "\tat com.portfolio.pay.OrderService.find(OrderService.java:42)"));
        rows.add(line(ts, "\tat com.portfolio.pay.OrderController.get(OrderController.java:17)"));
        rows.add(line(ts, "Caused by: java.sql.SQLException: Connection refused"));
        rows.add(line(ts, "\t... 12 more"));
        return rows;
    }

    /** AI 설정 켜기(가짜 서버 주소). */
    void enableAi(FakeLlm server) {
        this.llm = server;
        ai.put("ai.enabled", "true");
        ai.put("ai.provider", "vllm");
        ai.put("ai.base-url", "http://127.0.0.1:" + server.port() + "/v1");
        ai.put("ai.model", "qwen-test-27b");
        watchSetting(LogWatchSettingsService.AI_ENABLED, "true");
    }

    static SecurityUserDetails user(long id, UserRole role) {
        return new SecurityUserDetails(User.builder().id(id).loginId("u" + id).name("사용자" + id).role(role).build());
    }

    @Override public void close() {
        if (llm != null) llm.close();
    }

    /** 가짜 OpenAI 호환 서버. 요청 본문(JSON 문자열)을 받아 모델 답 본문(content)을 정한다. null 을 돌려주면 응답하지 않고 잠시 기다린다. */
    static final class FakeLlm implements AutoCloseable {
        final HttpServer server;
        final List<String> requests = new CopyOnWriteArrayList<>();
        volatile Function<String, String> reply;
        volatile long delayMs;

        FakeLlm(Function<String, String> reply) throws IOException {
            this.reply = reply;
            server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            server.createContext("/v1/chat/completions", exchange -> {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                requests.add(body);
                if (delayMs > 0) { try { Thread.sleep(delayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }
                String content = this.reply.apply(body);
                String json = "{\"id\":\"x\",\"object\":\"chat.completion\",\"model\":\"qwen-test-27b\",\"choices\":[{\"index\":0,"
                    + "\"message\":{\"role\":\"assistant\",\"content\":" + quote(content) + "},\"finish_reason\":\"stop\"}]}";
                byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
                exchange.close();
            });
            server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
            server.start();
        }

        int port() { return server.getAddress().getPort(); }

        static String quote(String value) {
            StringBuilder out = new StringBuilder("\"");
            for (char c : value.toCharArray()) {
                switch (c) {
                    case '"' -> out.append("\\\"");
                    case '\\' -> out.append("\\\\");
                    case '\n' -> out.append("\\n");
                    case '\r' -> out.append("\\r");
                    case '\t' -> out.append("\\t");
                    default -> { if (c < 0x20) out.append(String.format("\\u%04x", (int) c)); else out.append(c); }
                }
            }
            return out.append('"').toString();
        }

        private boolean closed;
        @Override public synchronized void close() { if (!closed) { closed = true; server.stop(0); } }
    }
}
