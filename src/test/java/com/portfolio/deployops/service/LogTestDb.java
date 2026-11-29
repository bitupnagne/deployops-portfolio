package com.portfolio.deployops.service;

import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerControlMode;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.repository.LogGapRepository;
import com.portfolio.deployops.repository.LogSegmentRepository;
import com.portfolio.deployops.repository.LogStreamRepository;
import com.portfolio.deployops.repository.ServerRepository;
import com.portfolio.deployops.repository.SystemSettingRepository;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** r18 로그 수집 시험용: H2(MySQL 모드)에 V68 을 그대로 적용하고, 실제 LogStore(임시 디렉터리)를 쓴다. */
final class LogTestDb {
    final UnpooledDataSource ds;
    final JdbcTemplate jdbc;
    final LogSegmentRepository segments;
    final LogStreamRepository streams;
    final LogGapRepository gaps;
    final LogStore store;
    final LogTailBuffer tail = new LogTailBuffer();
    final SystemSettingRepository settingsRepository = mock(SystemSettingRepository.class);
    final LogSettingsService settings;
    final LogMaskingService masking = org.mockito.Mockito.spy(new LogMaskingService(new SecretMaskingService()));
    final AgentQueueService agents = mock(AgentQueueService.class);
    final ServerRepository servers = mock(ServerRepository.class);
    final ObjectMapper mapper = JsonMapper.builder().build();
    final DataSourceTransactionManager tx;
    final LogIngestService ingest;
    LogLabelResolver labels;
    final LogRetentionService retention;
    final LogStoreReconciler reconciler;
    final List<com.portfolio.deployops.domain.SystemSetting> settingRows = new ArrayList<>();
    final MutableClock clock = new MutableClock(Instant.parse("2026-11-23T01:30:00Z"));

    static final String CREDENTIAL = "C".repeat(64);
    static final String AUTH = "Bearer " + CREDENTIAL;
    static final String WEB_AUTH = "Bearer " + "W".repeat(64);

    LogTestDb(Path root) throws Exception {
        ds = new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:logs" + UUID.randomUUID().toString().replace("-", "")
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "");
        try (var c = ds.getConnection()) {
            ScriptUtils.executeSqlScript(c, new FileSystemResource("src/main/resources/db/migration/V68__central_log_store.sql"));
            try (var st = c.createStatement()) {
                // label 확인(LogLabelResolver)용 최소 표: 서버 7 은 그룹 1(프로젝트 12·13), 서버 8 은 그룹 2(프로젝트 12)
                st.execute("CREATE TABLE server(id BIGINT PRIMARY KEY, server_group_id BIGINT)");
                st.execute("CREATE TABLE project_server_groups(project_id BIGINT, server_group_id BIGINT)");
                st.execute("CREATE TABLE deploy_component(id BIGINT PRIMARY KEY, project_id BIGINT)");
                st.execute("INSERT INTO server VALUES(7,1),(8,2)");
                st.execute("INSERT INTO project_server_groups VALUES(12,1),(13,1),(12,2)");
                st.execute("INSERT INTO deploy_component VALUES(31,12)");
            }
        }
        jdbc = new JdbcTemplate(ds);
        tx = new DataSourceTransactionManager(ds);
        segments = new LogSegmentRepository(jdbc);
        streams = new LogStreamRepository(jdbc);
        gaps = new LogGapRepository(jdbc);
        store = new LogStore(root.toString());
        store.overrideUsageForTest(10); // 개발 PC 디스크 사용률과 무관하게
        when(settingsRepository.findByKeys(anyList())).thenAnswer(invocation -> List.copyOf(settingRows));
        settings = new LogSettingsService(settingsRepository);
        labels = new LogLabelResolver(jdbc);
        ingest = new LogIngestService(agents, servers, settings, masking, store, tail, segments, streams, gaps, tx, mapper, labels);
        ingest.setClock(clock);
        retention = new LogRetentionService(segments, gaps, store, settings);
        retention.setClock(clock);
        reconciler = new LogStoreReconciler(segments, store, false);
        Server was = Server.builder().id(7L).name("WAS7").serverType(ServerType.WAS).controlMode(ServerControlMode.AGENT).agentBindingId("b7").build();
        Server web = Server.builder().id(8L).name("WEB8").serverType(ServerType.WEB).controlMode(ServerControlMode.AGENT).agentBindingId("b8").build();
        when(servers.findById(7L)).thenReturn(Optional.of(was));
        when(servers.findById(8L)).thenReturn(Optional.of(web));
        when(agents.authenticateBound(AUTH)).thenReturn(registration(7L, "WAS"));
        when(agents.authenticateBound(WEB_AUTH)).thenReturn(registration(8L, "WEB"));
    }

    static AgentQueueService.Registration registration(long serverId, String role) {
        return new AgentQueueService.Registration(serverId, 2L, "ACTIVE", null, null, "hash", "machine", "host", "1.2.0", role, null, "{}");
    }

    void setting(String key, String value) {
        settingRows.removeIf(row -> row.getSettingKey().equals(key));
        settingRows.add(com.portfolio.deployops.domain.SystemSetting.builder().settingKey(key).settingValue(value).category("logs").build());
        // 캐시를 비우기 위해 새 값으로 갱신(5초 캐시)
        try {
            var field = LogSettingsService.class.getDeclaredField("cached");
            field.setAccessible(true);
            field.set(settings, null);
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }

    static long micros(String instant) {
        Instant i = Instant.parse(instant);
        return i.getEpochSecond() * 1_000_000L + i.getNano() / 1000;
    }

    static AgentProtocol.LogEntry entry(String ts, String container, String message) {
        return new AgentProtocol.LogEntry(micros(ts), container, 12L, 31L, "PROD", "WAS", "out", message, null);
    }

    byte[] gzipJson(Object value) throws Exception {
        return gzip(mapper.writeValueAsString(value).getBytes(StandardCharsets.UTF_8));
    }

    static byte[] gzip(byte[] raw) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(bytes)) { out.write(raw); }
        return bytes.toByteArray();
    }

    LogIngestService.Outcome send(String auth, String stream, String previous, String next, List<AgentProtocol.LogEntry> entries) throws Exception {
        return ingest.ingest(auth, "gzip", gzipJson(new AgentProtocol.LogBatch(1, stream, previous, next, null, entries)));
    }

    LogIngestService.Outcome send(String previous, String next, List<AgentProtocol.LogEntry> entries) throws Exception {
        return send(AUTH, AgentProtocol.STREAM_JOURNAL, previous, next, entries);
    }

    /** 세그먼트 파일(커밋 길이까지)의 줄. */
    List<LogStore.StoredLine> lines(String relPath) throws Exception {
        var row = segments.findByPath(relPath).orElseThrow();
        List<LogStore.StoredLine> out = new ArrayList<>();
        try (var reader = store.reader(relPath, row.committedLength())) {
            for (String line; (line = reader.readLine()) != null; ) out.add(LogStore.parse(line));
        }
        return out;
    }

    static final class MutableClock extends Clock {
        private Instant now;
        MutableClock(Instant now) { this.now = now; }
        void set(String instant) { now = Instant.parse(instant); }
        void advanceMillis(long ms) { now = now.plusMillis(ms); }
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
