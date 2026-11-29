package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.LogSegment;
import com.portfolio.deployops.domain.LogWatchIncident;
import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.repository.LogWatchRepository;
import com.portfolio.deployops.repository.ServerRepository;
import jakarta.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * r19 AI 로그 감시(docs/39-ai-log-briefing.md).
 *
 * <p>감시가 켜져 있으면 주기(기본 60초)마다 모든 프로젝트·서버의 중앙 로그에서 새로 들어온 구간만 읽는다.
 * 사용자 권한이 아니라 시스템 감시 전용(읽기)으로 돈다 — 로그인하지 않고 저장소와 인덱스를 직접 읽으며, 화면에서 볼 때
 * {@link LogBriefingService} 가 보는 사람의 프로젝트 권한으로 거른다.
 *
 * <ol>
 *   <li>수집 범위: 세그먼트마다 커서(처리한 gzip member 경계 + 그 뒤 처리한 줄 수)를 DB 에 둔다. 앱을 다시 띄우거나 늦어져도
 *       커서부터 이어 읽어 빠짐·중복이 없다. 늦게 도착한 로그(봉인 전 세그먼트에 덧붙은 것)도 커서 뒤에 있으므로 읽힌다.
 *       한 번에 최대 N분(설정)까지 따라잡고, 그보다 오래된 줄은 건너뛰고 "감시 지연"으로 기록한다.</li>
 *   <li>후보 고르기({@link LogWatchDetector}) → 시그니처로 묶기({@link LogWatchSignature}) → 사건 추가·갱신과 커서 저장을
 *       한 트랜잭션으로(중간에 죽으면 둘 다 없던 일이 되어 다음 주기가 같은 구간을 다시 읽는다).</li>
 *   <li>AI 판단({@link LogWatchJudge}): 새 사건과 일정 시간 지난 재발만, 한 주기 최대 K건. 실패·시간 초과·AI 꺼짐이면 규칙 판정.</li>
 *   <li>장애·기준 심각도 이상이면 {@link IncidentNotifier} 를 부른다(기본은 로그 한 줄).</li>
 * </ol>
 *
 * <p>겹침 방지: 이 JVM 안에서는 실행 중 표식, 여러 인스턴스 사이에서는 DB 실행 표식(log_watch_lease, 5분 임대)을 쓴다.
 * 감시는 전용 스레드 하나에서 돈다(스케줄러 스레드를 막지 않는다).
 */
@Slf4j
@Service
public class LogWatchService {
    static final int MAX_SEGMENTS_PER_CYCLE = 2_000;
    static final int MAX_SIGNATURES_PER_CYCLE = 500;
    static final int MAX_EXCERPT_CHARS = 4_000;
    static final int MAX_LIST_ITEMS = 20;
    static final Duration LEASE = Duration.ofMinutes(5);
    static final int RUN_KEEP_DAYS = 14;
    static final String AI_WAITING = "AI 판단 대기";

    private final LogWatchSettingsService settings;
    private final LogSettingsService logSettings;
    private final LogWatchRepository repository;
    private final LogStore store;
    private final LogMaskingService masking;
    private final ServerRepository servers;
    private final AiChatService ai;
    private final LogWatchJudge judge;
    private final List<IncidentNotifier> notifiers;
    private final TransactionTemplate transactions;
    private final String instanceId;
    private final AtomicBoolean running = new AtomicBoolean();
    private final LogWatchDetector.Http5xxCounter http = new LogWatchDetector.Http5xxCounter();
    private volatile ExecutorService executor;
    private volatile LocalDateTime lastStartedAt;
    private Clock clock = Clock.systemUTC();

    public LogWatchService(LogWatchSettingsService settings, LogSettingsService logSettings, LogWatchRepository repository,
                           LogStore store, LogMaskingService masking, ServerRepository servers, AiChatService ai,
                           LogWatchJudge judge, List<IncidentNotifier> notifiers, PlatformTransactionManager transactionManager) {
        this.settings = settings; this.logSettings = logSettings; this.repository = repository; this.store = store;
        this.masking = masking; this.servers = servers; this.ai = ai; this.judge = judge;
        this.notifiers = notifiers == null ? List.of() : List.copyOf(notifiers);
        this.transactions = new TransactionTemplate(transactionManager);
        String pid = java.lang.management.ManagementFactory.getRuntimeMXBean().getName();
        String id = pid + "-" + UUID.randomUUID().toString().substring(0, 8);
        this.instanceId = id.length() > 64 ? id.substring(id.length() - 64) : id;
    }

    void setClock(Clock clock) { this.clock = clock; }
    String instanceId() { return instanceId; }
    public boolean isRunning() { return running.get(); }

    private LocalDateTime nowUtc() { return LocalDateTime.now(clock.withZone(ZoneOffset.UTC)).truncatedTo(ChronoUnit.MILLIS); }

    // ================================================================== 예약 실행

    /** 10초마다 깨어 주기가 됐는지만 본다. 실제 작업은 전용 스레드에서. */
    @Scheduled(fixedDelayString = "${deployops.logwatch.tick-ms:10000}", initialDelayString = "${deployops.logwatch.initial-delay-ms:60000}")
    public void tick() {
        try {
            LogWatchSettingsService.Settings current = settings.current();
            if (!current.enabled()) return;
            LocalDateTime last = lastStartedAt;
            if (last != null && nowUtc().isBefore(last.plusSeconds(current.intervalSec()).minusSeconds(2))) return;
            submit();
        } catch (RuntimeException e) {
            log.warn("log watch tick failed: {}", e.toString());
        }
    }

    /** 감시 한 주기를 전용 스레드에 넣는다. 이미 돌고 있으면 false. */
    public boolean submit() {
        if (!running.compareAndSet(false, true)) return false;
        try {
            executor().submit(() -> {
                try { runCycle(); }
                catch (RuntimeException e) { log.warn("log watch cycle failed: {}", e.toString()); }
                finally { running.set(false); }
            });
            return true;
        } catch (RuntimeException rejected) {
            running.set(false);
            throw rejected;
        }
    }

    private ExecutorService executor() {
        ExecutorService current = executor;
        if (current != null) return current;
        synchronized (this) {
            if (executor == null) executor = Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "log-watch");
                thread.setDaemon(true);
                return thread;
            });
            return executor;
        }
    }

    @PreDestroy
    public void shutdown() {
        ExecutorService current = executor;
        if (current != null) current.shutdownNow();
        try { repository.releaseLease(instanceId); } catch (RuntimeException ignored) { }
    }

    /** 사건 보관 기간·실행 기록(14일)·감시 범위 밖 커서 정리. 기본 매일 03:50. */
    @Scheduled(cron = "${deployops.logwatch.retention-cron:0 50 3 * * *}")
    public void scheduledPurge() {
        try {
            Purge result = purge();
            if (result.incidents() > 0 || result.runs() > 0 || result.cursors() > 0)
                log.info("log watch retention removed incidents={} runs={} cursors={}", result.incidents(), result.runs(), result.cursors());
        } catch (RuntimeException e) {
            log.warn("log watch retention failed: {}", e.toString());
        }
    }

    public record Purge(int incidents, int runs, int cursors) { }

    public Purge purge() {
        LocalDateTime now = nowUtc();
        int days = settings.effectiveRetentionDays();
        int incidents = repository.deleteIncidentsBefore(now.minusDays(days));
        int runs = repository.deleteRunsBefore(now.minusDays(RUN_KEEP_DAYS));
        // 감시 시작 기준 이후 세그먼트의 커서는 세그먼트가 남아 있는 동안 둔다(지우면 처음 보는 세그먼트로 다시 고른다, R4).
        int cursors = repository.deleteStaleCursors(settings.current().startedAt());
        return new Purge(incidents, runs, cursors);
    }

    // ================================================================== 한 주기

    public record CycleResult(String status, int segments, long lines, int candidates, int incidentsNew, int incidentsUpdated,
                              int aiCalls, int aiFailures, String aiStatus, long lagSec, long skippedLines, boolean lineCapHit,
                              String message) { }

    /** 사건 하나로 묶을 이번 주기의 후보들. */
    static final class Aggregate {
        final String signature, source, environment, exceptionClass, normalized;
        final Long projectId;
        String head;
        String excerpt;
        final Set<Long> serverIds = new LinkedHashSet<>();
        final Set<String> serverNames = new LinkedHashSet<>();
        final Set<String> containers = new LinkedHashSet<>();
        long count, first = Long.MAX_VALUE, last = Long.MIN_VALUE, lastServerId;
        boolean oom, connection, nginxSevere, http5xx;
        String httpStatus;
        Aggregate(String signature, String source, Long projectId, String environment, String exceptionClass, String normalized) {
            this.signature = signature; this.source = source; this.projectId = projectId; this.environment = environment;
            this.exceptionClass = exceptionClass; this.normalized = normalized;
        }
    }

    private record CursorUpdate(long segmentId, long processedLength, long skipLines) { }

    /** 시험·즉시 실행용 동기 실행. 다른 인스턴스가 실행 표식을 쥐고 있으면 SKIPPED. */
    public CycleResult runCycle() {
        LocalDateTime started = nowUtc();
        if (!repository.tryLease(instanceId, started, started.plus(LEASE))) {
            log.debug("log watch skipped: another instance holds the lease");
            return new CycleResult("SKIPPED", 0, 0, 0, 0, 0, 0, 0, null, 0, 0, false, "다른 Deploy 인스턴스가 감시 중입니다.");
        }
        lastStartedAt = started;
        aiMessage = null;
        long runId = repository.startRun(instanceId, started);
        CycleResult result;
        try {
            result = cycle(started);
        } catch (RuntimeException failure) {
            log.warn("log watch cycle error: {}", failure.toString());
            result = new CycleResult("ERROR", 0, 0, 0, 0, 0, 0, 0, null, 0, 0, false, "감시 실행 오류: " + failure.getClass().getSimpleName()
                + (failure.getMessage() == null ? "" : " " + failure.getMessage()));
        }
        repository.finishRun(new LogWatchRepository.Run(runId, instanceId, started, nowUtc(), result.status(), result.segments(),
            result.lines(), result.candidates(), result.incidentsNew(), result.incidentsUpdated(), result.aiCalls(), result.aiFailures(),
            result.aiStatus(), aiMessage, result.lagSec(), result.skippedLines(), result.lineCapHit(), result.message()));
        return result;
    }

    private String aiMessage;

    private CycleResult cycle(LocalDateTime now) {
        settings.ensureStartedAt(now.minusSeconds(settings.current().intervalSec()));
        final LogWatchSettingsService.Settings s = settings.current();
        LocalDateTime horizon = now.minusMinutes(s.maxCatchupMinutes());
        LocalDateTime startedAt = s.startedAt() == null ? now.minusSeconds(s.intervalSec()) : s.startedAt();
        long startMicros = LogStore.toMicros(startedAt), horizonMicros = LogStore.toMicros(horizon);
        http.prune(LogStore.toMicros(now.minusMinutes(10)));

        // R4: horizon 이 아니라 감시 시작 기준으로 고른다. 마지막 줄이 horizon 보다 오래된(앱이 따라잡기 한도보다 오래 멈춰 있던 동안의)
        // 세그먼트도 커서 뒤에 남은 줄을 건너뛴 줄로 세고 커서를 끝까지 옮겨야 "감시 지연"으로 남는다.
        List<LogWatchRepository.Pending> pending = repository.pendingSegments(startedAt, MAX_SEGMENTS_PER_CYCLE);
        boolean capHit = pending.size() >= MAX_SEGMENTS_PER_CYCLE;
        Map<Long, LogWatchDetector.Config> configs = new HashMap<>();
        Map<Long, ProjectPatterns> rules = projectRules();
        Map<Long, String> environments = new HashMap<>();
        Map<String, Aggregate> aggregates = new LinkedHashMap<>();
        List<CursorUpdate> cursors = new ArrayList<>();
        long lines = 0, skipped = 0, lastProcessedMicros = Long.MIN_VALUE, excluded = 0, readErrors = 0;
        int segmentsRead = 0;
        long[] tally = new long[2];   // {후보 수, 사건 상한으로 세지 못한 후보 수}
        // 후보는 쌓아 두지 않고 바로 묶는다(오류가 쏟아져도 메모리는 사건 수 × 발췌 상한까지만 쓴다).
        java.util.function.Consumer<LogWatchDetector.Candidate> sink = candidate -> {
            tally[0]++;
            if (!aggregate(aggregates, candidate)) tally[1]++;
        };
        long cap = s.maxLinesPerCycle();

        for (LogWatchRepository.Pending p : pending) {
            if (lines >= cap) { capHit = true; break; }
            LogSegment segment = p.segment();
            long committed = segment.committedLength();
            // 세그먼트 전체가 따라잡기 한도보다 오래됐고(마지막 줄 < horizon) 감시 시작 기준 이후라면 줄마다 볼 것 없이 건너뛴 줄이다.
            boolean allSkipped = segment.lastTs() != null && segment.lastTs().isBefore(horizon)
                && segment.firstTs() != null && !segment.firstTs().isBefore(startedAt);
            if (allSkipped && !p.hasCursor()) {
                // 처음 보는 세그먼트: 내용을 읽지 않고 줄 수(line_count)만 세어 커서를 끝으로 옮긴다(한 주기 줄 상한을 쓰지 않음).
                skipped += segment.lineCount();
                cursors.add(new CursorUpdate(segment.id(), committed, 0));
                continue;
            }
            String environment = segment.environment() != null ? segment.environment()
                : environments.computeIfAbsent(segment.serverId(), this::serverEnvironment);
            Long projectKey = LogSegment.SOURCE_CONTAINER.equals(segment.source()) ? segment.projectId() : null;
            LogWatchDetector.Config config = configs.computeIfAbsent(projectKey == null ? -1L : projectKey, k -> config(s, rules.get(k)));
            LogWatchDetector.Session session = new LogWatchDetector.Session(segment, environment, config, http, sink);
            long consumed = 0;
            boolean stopped = false;
            segmentsRead++;
            try (BufferedReader reader = store.readerFrom(segment.relPath(), p.processedLength(), committed)) {
                for (long i = 0; i < p.skipLines(); i++) if (reader.readLine() == null) break;
                for (String raw; (raw = reader.readLine()) != null; ) {
                    if (lines >= cap) { stopped = true; capHit = true; break; }
                    lines++;
                    consumed++;
                    // 커서 뒤 남은 줄 수는 읽어야 알 수 있다(줄 상한 안에서 세기만 하고 해석·판단하지 않는다).
                    if (allSkipped) { skipped++; continue; }
                    LogStore.StoredLine line = LogStore.parse(raw);
                    if (line == null || line.tsMicros() < startMicros) continue;
                    if (line.tsMicros() < horizonMicros) { skipped++; continue; }
                    lastProcessedMicros = Math.max(lastProcessedMicros, line.tsMicros());
                    session.accept(line);
                }
                session.finish();
            } catch (IOException | RuntimeException failure) {
                readErrors++;
                stopped = false;
                log.warn("log watch read failed {}: {}", segment.relPath(), failure.toString());
            }
            excluded += session.excluded;
            cursors.add(stopped ? new CursorUpdate(segment.id(), p.processedLength(), p.skipLines() + consumed)
                : new CursorUpdate(segment.id(), committed, 0));
        }

        // 가림: 저장소의 줄은 수집 때 이미 가렸지만, 그 뒤 추가된 관리자 패턴까지 한 번 더 적용한 뒤에만 DB·AI·화면으로 보낸다.
        LogSettingsService.Settings logConfig = logSettings.current();
        List<Pattern> extraMasks = logSettings.extraPatterns();
        for (Aggregate a : aggregates.values()) a.excerpt = maskExcerpt(a.excerpt, logConfig.piiMasking(), extraMasks);

        boolean aiOn = aiActive(s);
        List<Long> touched = new ArrayList<>();
        int[] counts = new int[2];
        transactions.executeWithoutResult(status -> {
            if (!repository.tryLease(instanceId, now, nowUtc().plus(LEASE))) throw new IllegalStateException("감시 실행 표식을 잃었습니다.");
            for (Aggregate a : aggregates.values()) {
                boolean inserted = upsert(a, s, aiOn, now, touched);
                counts[inserted ? 0 : 1]++;
            }
            for (CursorUpdate c : cursors) repository.saveCursor(c.segmentId(), c.processedLength(), c.skipLines(), now);
        });
        for (Long id : touched) notifyIfNeeded(id, s);

        // AI 판단(트랜잭션 밖 — 모델 응답을 기다리는 동안 DB 잠금을 쥐지 않는다).
        int[] judged = judgePending(s, aiOn, now);
        String aiStatus = !s.aiEnabled() ? "DISABLED" : !ai.isEnabled() ? "OFF" : judged[0] == 0 ? "IDLE" : judged[1] >= judged[0] ? "FAIL" : "OK";

        long lag = 0;
        List<String> notes = new ArrayList<>();
        if (capHit) {
            lag = lastProcessedMicros == Long.MIN_VALUE ? 0 : Math.max(0, Duration.between(LogStore.toUtc(lastProcessedMicros), now).toSeconds());
            notes.add("한 주기 상한(줄 " + cap + "개 또는 세그먼트 " + MAX_SEGMENTS_PER_CYCLE + "개)에 걸려 나머지는 다음 주기에 이어 읽습니다");
        }
        if (skipped > 0) {
            lag = Math.max(lag, s.maxCatchupMinutes() * 60L);
            notes.add("감시 지연: " + s.maxCatchupMinutes() + "분보다 오래된 로그 " + skipped + "줄은 판단하지 않고 건너뛰었습니다");
        }
        if (tally[1] > 0) notes.add("한 주기 사건 상한(" + MAX_SIGNATURES_PER_CYCLE + "개)을 넘은 후보 " + tally[1] + "건은 세지 못했습니다");
        if (readErrors > 0) notes.add("읽지 못한 세그먼트 " + readErrors + "개는 건너뛰었습니다");
        if (excluded > 0) notes.add("제외 패턴으로 뺀 후보 " + excluded + "건");
        if (judged[1] > 0 && aiMessage != null) notes.add("AI 판단 실패 " + judged[1] + "건(" + aiMessage + ")");
        String status = capHit || skipped > 0 ? "LAGGING" : "OK";
        if (counts[0] > 0) log.info("log watch: new incidents={} updated={} lines={} ai={}/{}", counts[0], counts[1], lines, judged[0] - judged[1], judged[0]);
        return new CycleResult(status, segmentsRead, lines, (int) Math.min(Integer.MAX_VALUE, tally[0]), counts[0], counts[1], judged[0], judged[1], aiStatus, lag, skipped,
            capHit, notes.isEmpty() ? null : String.join(" · ", notes));
    }

    boolean aiActive(LogWatchSettingsService.Settings s) {
        return s.aiEnabled() && s.aiMaxPerCycle() > 0 && ai.isEnabled();
    }

    private static String aiOffNote(LogWatchSettingsService.Settings s) {
        return !s.aiEnabled() ? "AI 판단 꺼짐(감시 설정)" : "AI 사용 꺼짐(AI 설정)";
    }

    private boolean aggregate(Map<String, Aggregate> aggregates, LogWatchDetector.Candidate c) {
        String head = c.head() == null ? "" : c.head();
        String exceptionClass = c.http5xx() ? "HTTP_5XX" : LogWatchSignature.exceptionClass(c.block());
        String normalized = LogWatchSignature.normalize(head);
        Long projectId = LogSegment.SOURCE_CONTAINER.equals(c.source()) ? c.projectId() : null;
        String signature = LogWatchSignature.hash(projectId, c.environment(), c.source(), exceptionClass, normalized);
        Aggregate a = aggregates.get(signature);
        if (a == null) {
            if (aggregates.size() >= MAX_SIGNATURES_PER_CYCLE) return false;
            a = new Aggregate(signature, c.source(), projectId, c.environment(), exceptionClass, normalized);
            aggregates.put(signature, a);
        }
        if (a.excerpt == null && c.excerpt() != null) {
            String text = String.join("\n", c.excerpt());
            a.excerpt = text.length() > MAX_EXCERPT_CHARS ? text.substring(0, MAX_EXCERPT_CHARS) + "\n…(발췌 일부 생략)" : text;
            a.head = head;
        }
        a.count += c.count();
        a.first = Math.min(a.first, c.firstTsMicros());
        if (c.lastTsMicros() >= a.last) { a.last = c.lastTsMicros(); a.lastServerId = c.serverId(); }
        if (a.serverIds.size() < MAX_LIST_ITEMS) { a.serverIds.add(c.serverId()); a.serverNames.add(c.serverName()); }
        if (c.container() != null && a.containers.size() < MAX_LIST_ITEMS) a.containers.add(c.container());
        a.oom |= c.oom(); a.connection |= c.connection(); a.nginxSevere |= c.nginxSevere(); a.http5xx |= c.http5xx();
        if (c.httpStatus() != null) a.httpStatus = c.httpStatus();
        return true;
    }

    private String maskExcerpt(String excerpt, boolean pii, List<Pattern> extra) {
        if (excerpt == null) return "";
        StringBuilder out = new StringBuilder(excerpt.length());
        for (String line : excerpt.split("\n", -1)) {
            if (out.length() > 0) out.append('\n');
            out.append(masking.mask(line, pii, extra));
        }
        return out.toString();
    }

    private static LogWatchRules.Signals signals(Aggregate a) {
        return new LogWatchRules.Signals(a.oom, a.connection, a.nginxSevere, a.http5xx, a.httpStatus, a.count, a.source, a.exceptionClass);
    }

    /** @return 새로 만든 사건이면 true */
    private boolean upsert(Aggregate a, LogWatchSettingsService.Settings s, boolean aiOn, LocalDateTime now, List<Long> touched) {
        LogWatchRules.Verdict rule = LogWatchRules.judge(signals(a));
        LocalDateTime first = LogStore.toUtc(a.first), last = LogStore.toUtc(a.last);
        Optional<LogWatchIncident> found = repository.findBySignature(a.signature);
        String hint = a.http5xx ? "\" " + (a.httpStatus == null ? "5" : a.httpStatus) + " " : LogWatchSignature.searchHint(a.exceptionClass, a.head);
        if (found.isEmpty()) {
            long id = repository.insert(new LogWatchIncident(null, a.signature, a.projectId, a.environment, a.source, a.exceptionClass,
                cut(a.normalized.isEmpty() ? "(빈 줄)" : a.normalized, 512), join(a.serverIds), cut(String.join(", ", a.serverNames), 1024),
                cut(String.join(", ", a.containers), 1024), a.lastServerId, first, last, a.count, (int) Math.min(Integer.MAX_VALUE, a.count),
                a.excerpt == null || a.excerpt.isEmpty() ? "(발췌 없음)" : a.excerpt, cut(hint, 200), rule.verdict(), rule.severity(), cut(rule.reason(), 600),
                cut(String.join("\n", rule.actions()), 1000), LogWatchIncident.SOURCE_RULE, aiOn ? AI_WAITING : aiOffNote(s), null, now, aiOn,
                LogWatchIncident.STATUS_NEW, null, null, null, null, 0, null, now, now));
            touched.add(id);
            return true;
        }
        LogWatchIncident e = found.get();
        boolean reopen = LogWatchIncident.STATUS_RESOLVED.equals(e.status());
        boolean ruleJudged = LogWatchIncident.SOURCE_RULE.equals(e.judgeSource());
        String verdict = e.verdict(), reason = e.reason(), actions = e.actionItems(), note = e.judgeNote();
        int severity = e.severity();
        if (ruleJudged) {
            LogWatchRules.Verdict previous = new LogWatchRules.Verdict(e.verdict(), e.severity(), e.reason(),
                e.actionItems() == null ? List.of() : e.actionItems().lines().toList());
            LogWatchRules.Verdict chosen = LogWatchRules.worse(previous, rule);
            verdict = chosen.verdict(); severity = chosen.severity();
            reason = cut(chosen.reason(), 600); actions = cut(String.join("\n", chosen.actions()), 1000);
        }
        boolean recheckDue = e.judgedAt() == null || e.judgedAt().isBefore(now.minusMinutes(s.aiRecheckMinutes()));
        boolean pending = e.aiPending() || aiOn && (reopen || recheckDue);
        if (pending && !e.aiPending()) note = AI_WAITING;
        Set<Long> ids = new LinkedHashSet<>(split(e.serverIds()).stream().map(Long::valueOf).toList());
        Set<String> names = new LinkedHashSet<>(splitNames(e.serverNames()));
        Set<String> containers = new LinkedHashSet<>(splitNames(e.containerNames()));
        for (Long id : a.serverIds) if (ids.size() < MAX_LIST_ITEMS) ids.add(id);
        for (String name : a.serverNames) if (names.size() < MAX_LIST_ITEMS) names.add(name);
        for (String name : a.containers) if (containers.size() < MAX_LIST_ITEMS) containers.add(name);
        boolean newer = !last.isBefore(e.lastSeenAt());
        LogWatchIncident updated = new LogWatchIncident(e.id(), e.signature(), e.projectId(), e.environment(), e.source(), e.exceptionClass(),
            e.normalizedText(), join(ids), cut(String.join(", ", names), 1024), cut(String.join(", ", containers), 1024),
            newer ? a.lastServerId : e.lastServerId(), first.isBefore(e.firstSeenAt()) ? first : e.firstSeenAt(),
            newer ? last : e.lastSeenAt(), e.occurrenceCount() + a.count, (int) Math.min(Integer.MAX_VALUE, a.count),
            reopen && a.excerpt != null && !a.excerpt.isEmpty() ? a.excerpt : e.excerpt(), e.searchHint() == null ? cut(hint, 200) : e.searchHint(),
            verdict, severity, reason, actions, e.judgeSource(), note, e.modelName(), e.judgedAt(), pending,
            reopen ? LogWatchIncident.STATUS_NEW : e.status(), e.ackedBy(), e.ackedAt(), reopen ? null : e.resolvedBy(),
            reopen ? null : e.resolvedAt(), e.reopenedCount() + (reopen ? 1 : 0), reopen ? null : e.notifiedAt(), e.createdAt(), now);
        repository.updateOccurrence(updated);
        touched.add(e.id());
        return false;
    }

    /** @return {호출 수, 실패 수} */
    private int[] judgePending(LogWatchSettingsService.Settings s, boolean aiOn, LocalDateTime cycleStart) {
        aiMessage = null;
        if (!aiOn) {
            for (LogWatchIncident p : repository.findPendingAi(500)) repository.clearPending(p.id(), aiOffNote(s), nowUtc());
            return new int[] {0, 0};
        }
        long budgetNanos = Duration.ofSeconds(Math.max(10, s.intervalSec() - 10)).toNanos();
        long deadline = System.nanoTime() + budgetNanos;
        int calls = 0, failures = 0;
        String transportFailure = null;
        for (LogWatchIncident p : repository.findPendingAi(s.aiMaxPerCycle())) {
            if (transportFailure != null) {
                repository.updateJudgment(p.id(), p.verdict(), p.severity(), p.reason(), p.actionItems(), LogWatchIncident.SOURCE_RULE,
                    cut("AI 판단 없음: " + transportFailure, 255), p.modelName(), nowUtc());
                notifyIfNeeded(p.id(), s);
                continue;
            }
            if (System.nanoTime() > deadline) break;   // 남은 건은 다음 주기에(대기 유지)
            LogWatchJudge.Outcome outcome = judge.judge(context(p), s.aiMaxTokens(), s.aiTimeoutSec());
            calls++;
            if (outcome.ok()) {
                LogWatchJudge.Parsed parsed = outcome.parsed();
                repository.updateJudgment(p.id(), parsed.verdict(), parsed.severity(), cut(parsed.reason(), 600),
                    cut(String.join("\n", parsed.actions()), 1000), LogWatchIncident.SOURCE_AI, null, cut(outcome.model(), 255), nowUtc());
            } else {
                failures++;
                aiMessage = outcome.failure();
                repository.updateJudgment(p.id(), p.verdict(), p.severity(), p.reason(), p.actionItems(), LogWatchIncident.SOURCE_RULE,
                    cut("AI 판단 없음: " + outcome.failure(), 255), cut(outcome.model(), 255), nowUtc());
                if (outcome.transport()) transportFailure = outcome.failure();
            }
            notifyIfNeeded(p.id(), s);
        }
        return new int[] {calls, failures};
    }

    private LogWatchJudge.Context context(LogWatchIncident i) {
        String projectName = i.projectId() == null ? null : repository.projectName(i.projectId());
        return new LogWatchJudge.Context(projectName, i.projectId(), i.environment(), sourceLabel(i.source()), i.containerNames(),
            i.serverNames(), i.lastCycleCount(), i.occurrenceCount(), kst(i.firstSeenAt()), kst(i.lastSeenAt()), i.exceptionClass(),
            i.verdict(), i.severity(), i.excerpt());
    }

    private void notifyIfNeeded(long id, LogWatchSettingsService.Settings s) {
        LogWatchIncident i = repository.findById(id).orElse(null);
        if (i == null || i.aiPending() || i.notifiedAt() != null || !LogWatchIncident.OUTAGE.equals(i.verdict())
            || i.severity() < s.notifyMinSeverity() || LogWatchIncident.STATUS_RESOLVED.equals(i.status())) return;
        IncidentNotifier.Notice notice = new IncidentNotifier.Notice(i.id(), i.verdict(), i.severity(), i.projectId(),
            i.projectId() == null ? null : repository.projectName(i.projectId()), i.environment(), i.serverNames(), i.reason(),
            i.actionItems(), i.judgeSource(), i.lastSeenAt(), i.occurrenceCount(), "/deploy/log-briefing?verdict=OUTAGE");
        for (IncidentNotifier notifier : notifiers) {
            try { notifier.notify(notice); }
            catch (RuntimeException e) { log.warn("incident notifier {} failed: {}", notifier.getClass().getSimpleName(), e.toString()); }
        }
        repository.markNotified(id, nowUtc());
    }

    // ================================================================== 보조

    private record ProjectPatterns(List<Pattern> include, List<Pattern> exclude) { }

    private Map<Long, ProjectPatterns> projectRules() {
        Map<Long, ProjectPatterns> out = new HashMap<>();
        for (LogWatchRepository.ProjectRule rule : repository.rules())
            out.put(rule.projectId(), new ProjectPatterns(LogWatchSettingsService.compileLines(rule.includePatterns()),
                LogWatchSettingsService.compileLines(rule.excludePatterns())));
        return out;
    }

    private LogWatchDetector.Config config(LogWatchSettingsService.Settings s, ProjectPatterns project) {
        List<Pattern> include = new ArrayList<>(settings.includePatterns());
        List<Pattern> exclude = new ArrayList<>(settings.excludePatterns());
        if (project != null) { include.addAll(project.include()); exclude.addAll(project.exclude()); }
        return new LogWatchDetector.Config(s.contextLines(), List.copyOf(include), List.copyOf(exclude), s.http5xxPerMinute());
    }

    private String serverEnvironment(long serverId) {
        try {
            return servers.findById(serverId).map(Server::getEnvironment).map(Enum::name).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String sourceLabel(String source) {
        return switch (source == null ? "" : source) {
            case LogSegment.SOURCE_NGINX_ACCESS -> "Nginx 접근 로그";
            case LogSegment.SOURCE_NGINX_ERROR -> "Nginx 오류 로그";
            default -> "컨테이너 로그";
        };
    }

    static String kst(LocalDateTime utc) {
        String value = LogQueryService.kst(utc);
        return value == null ? "-" : value.substring(0, 19);
    }

    static List<String> split(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return Arrays.stream(csv.split(",")).map(String::strip).filter(x -> x.matches("\\d{1,19}")).toList();
    }

    private static List<String> splitNames(String value) {
        if (value == null || value.isBlank()) return List.of();
        return Arrays.stream(value.split(",")).map(String::strip).filter(x -> !x.isEmpty()).toList();
    }

    private static String join(Set<Long> ids) {
        return cut(String.join(",", ids.stream().map(String::valueOf).toList()), 512);
    }

    static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
