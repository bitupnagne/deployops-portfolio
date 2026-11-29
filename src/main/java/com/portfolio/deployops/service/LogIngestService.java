package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.LogSegment;
import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.repository.LogGapRepository;
import com.portfolio.deployops.repository.LogSegmentRepository;
import com.portfolio.deployops.repository.LogStreamRepository;
import com.portfolio.deployops.repository.ServerRepository;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * r18 중앙 로그 수집(docs/33-central-log-shipping-contract.md).
 *
 * <p>순서: 인증 → 수집 on/off → 크기 → 제한된 gzip 해제 → 형식 검증 → 스트림 잠금 → 커서 CAS 확인(409)
 * → 고수위(507) → 속도 제한(503) → 마스킹 → 세그먼트 파일 append+fsync → DB 트랜잭션 하나로 커서 CAS·세그먼트 통계·공백
 * → 링버퍼. DB 가 실패하면 파일 꼬리는 committed_length 밖에 남고 다음 append 가 잘라낸다.
 *
 * <p>에이전트 task 큐와 server_agent 행 잠금을 쓰지 않는다(배포 task·유지보수 유휴 판정과 무관).
 * 단일 인스턴스 전제: 스트림·세그먼트 잠금과 속도 제한 버킷은 JVM 메모리에 있다.
 */
@Slf4j
@Service
public class LogIngestService {
    private static final long MIN_TS_MICROS = 946_684_800_000_000L; // 2000-01-01T00:00:00Z
    private static final long FUTURE_CLAMP_MICROS = 10L * 60 * 1_000_000;
    private static final Pattern CURSOR = Pattern.compile("[\\x21-\\x7E]{1," + AgentProtocol.LOG_MAX_CURSOR_CHARS + "}");
    private static final Set<String> RUNTIME_ROLES = Set.of("WAS", "WEB");
    static final long RATE_BYTES_PER_SEC = 8L * 1024 * 1024;
    static final long RATE_BURST_BYTES = 16L * 1024 * 1024;

    /** 에이전트에게 돌려줄 응답(상태 코드 + JSON 본문). */
    public record Outcome(int status, Map<String, Object> body) { }

    private final AgentQueueService agents;
    private final ServerRepository servers;
    private final LogSettingsService settings;
    private final LogMaskingService masking;
    private final LogStore store;
    private final LogTailBuffer tail;
    private final LogSegmentRepository segments;
    private final LogStreamRepository streams;
    private final LogGapRepository gaps;
    private final TransactionTemplate transactions;
    private final ObjectMapper mapper;
    private final LogLabelResolver labels;
    private Clock clock = Clock.systemUTC();
    private final Map<String, ReentrantLock> streamLocks = new ConcurrentHashMap<>();
    private final Map<Long, long[]> buckets = new ConcurrentHashMap<>();

    public LogIngestService(AgentQueueService agents, ServerRepository servers, LogSettingsService settings, LogMaskingService masking,
                            LogStore store, LogTailBuffer tail, LogSegmentRepository segments, LogStreamRepository streams,
                            LogGapRepository gaps, PlatformTransactionManager transactionManager, ObjectMapper mapper,
                            LogLabelResolver labels) {
        this.agents = agents; this.servers = servers; this.settings = settings; this.masking = masking; this.store = store;
        this.tail = tail; this.segments = segments; this.streams = streams; this.gaps = gaps;
        this.transactions = new TransactionTemplate(transactionManager);
        this.mapper = mapper;
        this.labels = labels;
    }

    /** 스트림 잠금을 기다리는 최대 시간. 넘으면 503(재시도) — Tomcat 스레드가 잠금 앞에 쌓이지 않게 한다. */
    static final long LOCK_WAIT_MS = 2_000;
    /** 한 배치의 마스킹 전체 시간 예산. 넘으면 남은 행은 자리표시로 저장한다(원문은 저장하지 않음). */
    static final long BATCH_MASK_BUDGET_NANOS = 5_000_000_000L;
    private final Map<Long, java.util.concurrent.atomic.AtomicLong> unlabelled = new ConcurrentHashMap<>();
    private final Map<Long, java.util.concurrent.atomic.AtomicLong> maskTimeouts = new ConcurrentHashMap<>();

    /** label 이 서버의 실제 배포 대상과 맞지 않아 label 없이 저장한 행 수(기동 이후). */
    public long unlabelledCount(long serverId) { var c = unlabelled.get(serverId); return c == null ? 0 : c.get(); }
    /** 가림 처리 시간 초과로 자리표시로 저장한 행 수(기동 이후). */
    public long maskTimeoutCount(long serverId) { var c = maskTimeouts.get(serverId); return c == null ? 0 : c.get(); }

    /** 서버별 마지막 수집 거부(기동 이후, 메모리). 다음 배치가 저장되면 지운다(r18 R4). */
    public record Refusal(String code, LocalDateTime at) { }
    private final Map<Long, Refusal> refusals = new ConcurrentHashMap<>();
    public Refusal lastRefusal(long serverId) { return refusals.get(serverId); }

    /** 마지막으로 저장소에 쓰지 못한 시각(UTC). 그 뒤 저장에 성공하면 지운다. 조용히 실패하지 않고 상태 화면에 드러내는 데 쓴다. */
    private volatile LocalDateTime lastStoreFailureAt;
    public LocalDateTime lastStoreFailureAt() { return lastStoreFailureAt; }

    private Outcome refuse(long serverId, int status, String code, long seconds) {
        refusals.put(serverId, new Refusal(code, LocalDateTime.now(clock.withZone(ZoneOffset.UTC)).truncatedTo(ChronoUnit.SECONDS)));
        return retry(status, code, seconds);
    }

    void setClock(Clock clock) { this.clock = clock; }

    // ------------------------------------------------------------------ heartbeat 설정

    /** heartbeat 응답의 logShipping(docs/33 §6.2). */
    public AgentProtocol.LogShippingConfig shippingConfig(long serverId, String registrationState) {
        Server server = servers.findById(serverId).orElse(null);
        boolean role = server != null && (server.getServerType() == ServerType.WAS || server.getServerType() == ServerType.WEB);
        boolean enabled = role && "ACTIVE".equals(registrationState) && settings.current().ingestEnabled();
        List<String> allowed = server != null && server.getServerType() == ServerType.WEB
            ? List.of(AgentProtocol.STREAM_JOURNAL, AgentProtocol.STREAM_NGINX_ACCESS, AgentProtocol.STREAM_NGINX_ERROR)
            : role ? List.of(AgentProtocol.STREAM_JOURNAL) : List.of();
        return new AgentProtocol.LogShippingConfig(enabled, 3, AgentProtocol.LOG_MAX_ENTRIES, AgentProtocol.LOG_MAX_COMPRESSED_BYTES, allowed);
    }

    // ------------------------------------------------------------------ 수집

    public Outcome ingest(String authorization, String contentEncoding, byte[] body) {
        AgentQueueService.Registration identity;
        try {
            identity = agents.authenticateBound(authorization);
        } catch (RuntimeException denied) {
            // 서버 없음(404)·역할 불일치(409) 등 어떤 거부도 401 로 돌려준다. 404 는 에이전트가 "예전 Deploy" 로 보고 10분간 전송을 끈다.
            return error(401, "UNAUTHORIZED", "에이전트 등록·인증 상태를 확인해 주세요.");
        }
        if (!RUNTIME_ROLES.contains(identity.role()))
            return error(400, "LOG_STREAM_NOT_ALLOWED", "WEB·WAS 에이전트만 로그를 보낼 수 있습니다.");
        if (!settings.current().ingestEnabled()) return retry(503, "LOG_INGEST_DISABLED", 300);
        if (body.length > AgentProtocol.LOG_MAX_COMPRESSED_BYTES) return error(413, "LOG_BATCH_TOO_LARGE", "로그 배치가 1MiB를 넘습니다.");
        byte[] json;
        String encoding = contentEncoding == null ? "" : contentEncoding.trim().toLowerCase(Locale.ROOT);
        if (encoding.equals("gzip")) {
            try { json = inflate(body); }
            catch (TooLarge e) { return error(413, "LOG_BATCH_TOO_LARGE", "압축을 푼 로그 배치가 8MiB를 넘습니다."); }
            catch (IOException e) { return error(400, "LOG_BATCH_INVALID", "gzip 본문을 풀 수 없습니다."); }
        } else if (encoding.isEmpty() || encoding.equals("identity")) {
            if (body.length > AgentProtocol.LOG_MAX_INFLATED_BYTES) return error(413, "LOG_BATCH_TOO_LARGE", "로그 배치가 너무 큽니다.");
            json = body;
        } else {
            return error(415, "LOG_BATCH_INVALID", "지원하지 않는 Content-Encoding 입니다.");
        }
        AgentProtocol.LogBatch batch;
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(json)).toString();
            batch = mapper.readValue(text, AgentProtocol.LogBatch.class);
        } catch (Exception invalid) {
            return error(400, "LOG_BATCH_INVALID", "로그 배치 형식이 올바르지 않습니다.");
        }
        if (batch == null) return error(400, "LOG_BATCH_INVALID", "로그 배치가 비어 있습니다.");
        if (batch.entries() != null && batch.entries().size() > AgentProtocol.LOG_MAX_ENTRIES)
            return error(413, "LOG_BATCH_TOO_LARGE", "로그 배치는 5,000건 이하여야 합니다.");
        Outcome invalid = validate(batch, identity.role());
        if (invalid != null) return invalid;
        Server server = servers.findById(identity.serverId()).orElse(null);
        if (server == null) return error(401, "UNAUTHORIZED", "에이전트 등록·인증 상태를 확인해 주세요.");

        // 잠금 없이 먼저 커서를 본다: 어긋난 배치에 마스킹 비용을 쓰지 않는다(잠금 안에서 한 번 더 확인).
        String early = streams.find(identity.serverId(), batch.stream()).map(LogStreamRepository.StreamRow::cursor).orElse(null);
        if (!Objects.equals(early, batch.previousCursor())) return conflict(early);
        LogSettingsService.Settings config = settings.current();
        if (store.usagePercent() >= config.highWatermarkPercent()) return refuse(identity.serverId(), 507, "LOG_STORE_FULL", 300);
        // 속도 제한은 마스킹 전에(원문 바이트 기준) — 마스킹이 서버 CPU 를 쓰기 전에 거른다(r18 review B1).
        long wait = takeTokens(identity.serverId(), rawBytes(batch));
        if (wait > 0) return refuse(identity.serverId(), 503, "LOG_RATE_LIMITED", wait);
        // 마스킹은 스트림 잠금 밖에서.
        List<Normalized> rows = normalize(server, batch, config);

        ReentrantLock lock = streamLocks.computeIfAbsent(identity.serverId() + "|" + batch.stream(), k -> new ReentrantLock());
        boolean locked;
        try { locked = lock.tryLock(LOCK_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); locked = false; }
        if (!locked) return retry(503, "LOG_STREAM_BUSY", 5);
        try {
            String current = streams.find(identity.serverId(), batch.stream()).map(LogStreamRepository.StreamRow::cursor).orElse(null);
            if (!Objects.equals(current, batch.previousCursor())) return conflict(current);
            return write(server, batch, rows);
        } finally {
            lock.unlock();
        }
    }

    private static Outcome conflict(String cursor) {
        Map<String, Object> conflict = new LinkedHashMap<>();
        conflict.put("code", "LOG_CURSOR_MISMATCH");
        conflict.put("cursor", cursor);
        return new Outcome(409, conflict);
    }

    /** 원문(자르기 전 상한 16KiB 기준) UTF-8 바이트 합. 마스킹 전에 속도 제한에 쓴다. */
    private static long rawBytes(AgentProtocol.LogBatch batch) {
        long total = 0;
        for (AgentProtocol.LogEntry e : batch.entries()) {
            if (e.m() == null) continue;
            total += Math.min(e.m().getBytes(StandardCharsets.UTF_8).length, AgentProtocol.LOG_MAX_LINE_BYTES);
        }
        return total;
    }

    private Outcome validate(AgentProtocol.LogBatch batch, String role) {
        if (batch.v() == null || batch.v() != AgentProtocol.LOG_PROTOCOL_VERSION) return error(400, "LOG_BATCH_INVALID", "지원하지 않는 로그 배치 버전입니다.");
        String stream = batch.stream();
        if (!List.of(AgentProtocol.STREAM_JOURNAL, AgentProtocol.STREAM_NGINX_ACCESS, AgentProtocol.STREAM_NGINX_ERROR).contains(stream))
            return error(400, "LOG_STREAM_NOT_ALLOWED", "지원하지 않는 로그 스트림입니다.");
        if (!"WEB".equals(role) && !AgentProtocol.STREAM_JOURNAL.equals(stream))
            return error(400, "LOG_STREAM_NOT_ALLOWED", "WAS 에이전트는 nginx 로그를 보낼 수 없습니다.");
        if (batch.previousCursor() != null && !CURSOR.matcher(batch.previousCursor()).matches()
            || batch.nextCursor() == null || !CURSOR.matcher(batch.nextCursor()).matches())
            return error(400, "LOG_BATCH_INVALID", "커서 형식이 올바르지 않습니다.");
        if (batch.entries() == null) return error(400, "LOG_BATCH_INVALID", "entries 가 없습니다.");
        AgentProtocol.LogGap gap = batch.gap();
        if (gap != null && (gap.fromTs() == null || gap.toTs() == null || gap.fromTs() < MIN_TS_MICROS || gap.fromTs() > gap.toTs()
            || !AgentProtocol.GAP_REASONS.contains(gap.reason())))
            return error(400, "LOG_BATCH_INVALID", "수집 공백(gap) 정보가 올바르지 않습니다.");
        boolean journal = AgentProtocol.STREAM_JOURNAL.equals(stream);
        for (int i = 0; i < batch.entries().size(); i++) {
            AgentProtocol.LogEntry e = batch.entries().get(i);
            boolean ok = e != null && e.ts() != null && e.ts() >= MIN_TS_MICROS
                && (!journal || e.c() != null && LogStore.CONTAINER_NAME.matcher(e.c()).matches())
                && (!journal || "out".equals(e.s()) || "err".equals(e.s()))
                && (journal || e.s() == null || "out".equals(e.s()) || "err".equals(e.s()))
                && (e.p() == null || e.p() >= 1) && (e.k() == null || e.k() >= 1)
                && (e.e() == null || "TEST".equals(e.e()) || "PROD".equals(e.e()))
                && (e.r() == null || "WAS".equals(e.r()) || "WEB".equals(e.r()));
            if (!ok) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("code", "LOG_ENTRY_INVALID");
                body.put("message", "로그 항목 형식이 올바르지 않습니다.");
                body.put("index", i);
                return new Outcome(400, body);
            }
        }
        return null;
    }

    private record Normalized(String source, String container, Long projectId, Long componentId, String environment,
                              LogStore.StoredLine line, long rawBytes) { }

    private List<Normalized> normalize(Server server, AgentProtocol.LogBatch batch, LogSettingsService.Settings config) {
        long nowMicros = clock.millis() * 1000L;
        long deadline = System.nanoTime() + BATCH_MASK_BUDGET_NANOS;
        LogLabelResolver.Mapping mapping = labels == null ? null : labels.forServer(server.getId());
        String serverEnvironment = server.getEnvironment() == null ? null : server.getEnvironment().name();
        long mismatched = 0, timedOut = 0;
        boolean journal = AgentProtocol.STREAM_JOURNAL.equals(batch.stream());
        String source = journal ? LogSegment.SOURCE_CONTAINER
            : AgentProtocol.STREAM_NGINX_ACCESS.equals(batch.stream()) ? LogSegment.SOURCE_NGINX_ACCESS : LogSegment.SOURCE_NGINX_ERROR;
        String nginxStream = LogSegment.SOURCE_NGINX_ERROR.equals(source) ? "err" : "out";
        List<Pattern> extra = settings.extraPatterns();
        List<Normalized> rows = new ArrayList<>(batch.entries().size());
        for (AgentProtocol.LogEntry e : batch.entries()) {
            long ts = e.ts() > nowMicros + FUTURE_CLAMP_MICROS ? nowMicros : e.ts();
            String message = e.m() == null ? "" : e.m().replace('\u0000', '�');
            boolean truncated = Boolean.TRUE.equals(e.t());
            String clipped = clipUtf8(message, AgentProtocol.LOG_MAX_LINE_BYTES);
            if (clipped.length() != message.length()) truncated = true;
            long raw = clipped.getBytes(StandardCharsets.UTF_8).length;
            String masked = System.nanoTime() > deadline ? LogMaskingService.TIMEOUT_MASK
                : masking.mask(clipped, config.piiMasking(), extra);
            if (LogMaskingService.TIMEOUT_MASK.equals(masked)) timedOut++;
            else if (truncated) masked = masked + " …[잘림]";
            String stream = journal ? e.s() : nginxStream;
            // r18 review 3: label 은 서버의 실제 배포 대상 관계로 확인한다. 맞지 않으면 label 없이(운영자만 조회) 저장한다.
            Long project = journal ? e.p() : null, component = journal ? e.k() : null;
            String environment = journal ? e.e() : null;
            if (project != null && mapping != null && !mapping.project(project)) { project = null; component = null; mismatched++; }
            if (component != null && (mapping == null || !mapping.component(project, component))) component = null;
            if (environment != null && serverEnvironment != null && !environment.equals(serverEnvironment)) environment = null;
            rows.add(new Normalized(source, journal ? e.c() : null, project, component, environment,
                new LogStore.StoredLine(ts, stream, masked), raw));
        }
        if (mismatched > 0) unlabelled.computeIfAbsent(server.getId(), k -> new java.util.concurrent.atomic.AtomicLong()).addAndGet(mismatched);
        if (timedOut > 0) {
            maskTimeouts.computeIfAbsent(server.getId(), k -> new java.util.concurrent.atomic.AtomicLong()).addAndGet(timedOut);
            log.warn("log masking budget exceeded server={} lines={} (stored as placeholder)", server.getId(), timedOut);
        }
        return rows;
    }

    /** 세그먼트 하나에 쓸 묶음. */
    private static final class Group {
        final String source; final String container; final LocalDateTime hourStart;
        final Long projectId; final Long componentId; final String environment;
        final List<LogStore.StoredLine> lines = new ArrayList<>();
        long rawBytes; long minTs = Long.MAX_VALUE; long maxTs = Long.MIN_VALUE;
        LogSegment existing; String relPath; int seq; long newLength;
        Group(Normalized first, LocalDateTime hourStart) {
            this.source = first.source(); this.container = first.container(); this.hourStart = hourStart;
            this.projectId = first.projectId(); this.componentId = first.componentId(); this.environment = first.environment();
        }
    }

    private Outcome write(Server server, AgentProtocol.LogBatch batch, List<Normalized> rows) {
        long serverId = server.getId();
        Map<String, Group> groups = new TreeMap<>();
        for (Normalized row : rows) {
            LocalDateTime hour = LogStore.toUtc(row.line().tsMicros()).truncatedTo(ChronoUnit.HOURS);
            // 같은 시간대에 같은 컨테이너 이름을 다른 프로젝트가 다시 써도 예전 프로젝트 세그먼트에 섞이지 않게 label 도 키에 넣는다.
            String key = row.source() + "|" + (row.container() == null ? "-" : row.container()) + "|" + hour
                + "|" + row.projectId() + "|" + row.componentId() + "|" + row.environment();
            Group group = groups.computeIfAbsent(key, k -> new Group(row, hour));
            group.lines.add(row.line());
            group.rawBytes += row.rawBytes();
            group.minTs = Math.min(group.minTs, row.line().tsMicros());
            group.maxTs = Math.max(group.maxTs, row.line().tsMicros());
        }
        List<ReentrantLock> held = new ArrayList<>();
        Map<String, Integer> assignedSeq = new HashMap<>();
        try {
            for (Group group : groups.values()) {
                String probe = LogStore.relPath(group.hourStart, serverId, group.source, group.container, 1);
                ReentrantLock segmentLock = store.lockFor(probe);
                segmentLock.lock();
                held.add(segmentLock);
                LogSegment reusable = segments.findOpenMatching(serverId, group.source, group.container, group.hourStart,
                    group.projectId, group.componentId, group.environment).orElse(null);
                String base = probe.substring(0, probe.lastIndexOf('-'));
                boolean reuse = reusable != null;
                group.existing = reusable;
                if (reuse) {
                    group.seq = reusable.seq();
                } else {
                    int dbMax = segments.findLatest(serverId, group.source, group.container, group.hourStart).map(LogSegment::seq).orElse(0);
                    group.seq = Math.max(dbMax, assignedSeq.getOrDefault(base, 0)) + 1;
                    assignedSeq.put(base, group.seq);
                }
                LogSegment latest = reusable;
                group.relPath = reuse ? reusable.relPath() : LogStore.relPath(group.hourStart, serverId, group.source, group.container, group.seq);
                long committed = reuse ? latest.committedLength() : 0;
                try {
                    group.newLength = store.append(group.relPath, committed, LogStore.encodeMember(group.lines));
                } catch (IOException failure) {
                    if (reuse && failure.getMessage() != null && failure.getMessage().contains("손상")) {
                        segments.setState(latest.id(), LogSegment.STATE_DAMAGED);
                    }
                    log.warn("log segment append failed server={} path={}: {}", serverId, group.relPath, failure.getMessage());
                    lastStoreFailureAt = LocalDateTime.now(clock.withZone(ZoneOffset.UTC)).truncatedTo(ChronoUnit.SECONDS);
                    return error(500, "LOG_STORE_ERROR", "로그 저장소에 쓰지 못했습니다.");
                }
            }
            LocalDateTime now = LocalDateTime.now(clock.withZone(ZoneOffset.UTC)).truncatedTo(ChronoUnit.MILLIS);
            LocalDateTime lastEntry = rows.isEmpty() ? null
                : LogStore.toUtc(rows.stream().mapToLong(r -> r.line().tsMicros()).max().getAsLong());
            Boolean committed;
            try {
                committed = transactions.execute(status -> {
                    if (!streams.compareAndSet(serverId, batch.stream(), batch.previousCursor(), batch.nextCursor(), lastEntry, now)) {
                        status.setRollbackOnly();
                        return false;
                    }
                    for (Group g : groups.values()) {
                        LocalDateTime first = LogStore.toUtc(g.minTs), last = LogStore.toUtc(g.maxTs);
                        if (g.existing != null) {
                            if (segments.updateAfterAppend(g.existing.id(), g.existing.committedLength(), g.newLength, first, last,
                                g.lines.size(), g.rawBytes) != 1) throw new IllegalStateException("세그먼트가 동시에 바뀌었습니다: " + g.relPath);
                        } else {
                            segments.insert(new LogSegment(null, serverId, server.getName(), g.source, g.projectId, g.componentId,
                                g.environment, g.container, g.hourStart, g.seq, g.relPath, first, last, g.lines.size(), g.rawBytes,
                                g.newLength, false, null, null, LogSegment.STATE_OK, now, null));
                        }
                    }
                    if (batch.gap() != null) {
                        gaps.insert(serverId, batch.stream(), LogStore.toUtc(batch.gap().fromTs()),
                            LogStore.toUtc(Math.min(batch.gap().toTs(), clock.millis() * 1000L + FUTURE_CLAMP_MICROS)), batch.gap().reason(), now);
                    }
                    return true;
                });
            } catch (RuntimeException failure) {
                log.warn("log batch commit failed server={} stream={}: {}", serverId, batch.stream(), failure.toString());
                return error(500, "LOG_STORE_ERROR", "로그 인덱스를 저장하지 못했습니다.");
            }
            if (!Boolean.TRUE.equals(committed)) {
                Map<String, Object> conflict = new LinkedHashMap<>();
                conflict.put("code", "LOG_CURSOR_MISMATCH");
                conflict.put("cursor", streams.find(serverId, batch.stream()).map(LogStreamRepository.StreamRow::cursor).orElse(null));
                return new Outcome(409, conflict);
            }
            for (Group g : groups.values()) tail.add(serverId, g.source, g.container, g.projectId, g.lines);
            refusals.remove(serverId);
            lastStoreFailureAt = null;
            Map<String, Object> ok = new LinkedHashMap<>();
            ok.put("accepted", rows.size());
            ok.put("cursor", batch.nextCursor());
            return new Outcome(200, ok);
        } finally {
            for (int i = held.size() - 1; i >= 0; i--) held.get(i).unlock();
        }
    }

    // ------------------------------------------------------------------ 보조

    private long takeTokens(long serverId, long bytes) {
        long[] bucket = buckets.computeIfAbsent(serverId, k -> new long[] {RATE_BURST_BYTES, clock.millis()});
        synchronized (bucket) {
            long now = clock.millis();
            long refill = (now - bucket[1]) * RATE_BYTES_PER_SEC / 1000;
            if (refill > 0) { bucket[0] = Math.min(RATE_BURST_BYTES, bucket[0] + refill); bucket[1] = now; }
            if (bucket[0] >= bytes) { bucket[0] -= bytes; return 0; }
            long deficit = bytes - bucket[0];
            return Math.max(1, (deficit + RATE_BYTES_PER_SEC - 1) / RATE_BYTES_PER_SEC);
        }
    }

    private static final class TooLarge extends IOException { }

    static byte[] inflate(byte[] gzip) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip), 8192)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(AgentProtocol.LOG_MAX_INFLATED_BYTES, gzip.length * 8 + 1024));
            byte[] buffer = new byte[65536];
            long total = 0;
            for (int n; (n = in.read(buffer)) >= 0; ) {
                total += n;
                if (total > AgentProtocol.LOG_MAX_INFLATED_BYTES) throw new TooLarge();
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } catch (ZipException | java.io.EOFException broken) {
            throw new IOException("gzip", broken);
        }
    }

    /** UTF-8 바이트 기준으로 자르되 문자(서로게이트 쌍) 경계를 지킨다. */
    static String clipUtf8(String value, int maxBytes) {
        if (value.length() * 3L <= maxBytes) return value;
        int bytes = 0;
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            int len = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
            if (bytes + len > maxBytes) return value.substring(0, i);
            bytes += len;
            i += Character.charCount(cp);
        }
        return value;
    }

    private static Outcome error(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        return new Outcome(status, body);
    }

    private static Outcome retry(int status, String code, long seconds) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("retryAfterSec", seconds);
        return new Outcome(status, body);
    }

    /** 컨트롤러가 Outcome 을 만들지 못한 경우(읽기 실패)에 쓰는 공용 오류. */
    public static Outcome tooLarge() { return error(413, "LOG_BATCH_TOO_LARGE", "로그 배치가 1MiB를 넘습니다."); }

}
