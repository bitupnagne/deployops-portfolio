package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.domain.LogSegment;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerGroup;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.repository.LogGapRepository;
import com.portfolio.deployops.repository.LogSegmentRepository;
import com.portfolio.deployops.repository.LogStreamRepository;
import com.portfolio.deployops.repository.ServerRepository;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.Predicate;
import java.util.zip.GZIPOutputStream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * r18 중앙 로그 조회(목록·실시간 tail·검색·다운로드)와 서버별 수집 상태.
 *
 * <p>권한: 프로젝트를 지정하면 프로젝트 조회 권한(PROJECT_VIEW)과 그 프로젝트의 배포 대상 서버로 범위를 좁히고,
 * 컨테이너 로그만 본다. 프로젝트를 지정하지 않은 조회와 nginx 호스트 로그는 OPERATOR·SUPER_ADMIN 만.
 * 저장은 UTC, 화면 값은 Asia/Seoul(KST) 문자열로 돌려준다(브라우저 시간대와 무관).
 */
@Slf4j
@Service
public class LogQueryService {
    public static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter KST_TEXT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");
    private static final DateTimeFormatter KST_SHORT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    static final int SEARCH_MAX_SEGMENTS = 500;
    static final long SEARCH_MAX_INFLATED = 2L * 1024 * 1024 * 1024;
    static final int SEARCH_MAX_ROWS = 2000;
    static final Duration SEARCH_DEADLINE = Duration.ofSeconds(30);
    static final long DOWNLOAD_MAX_BYTES = 200L * 1024 * 1024;
    static final int DOWNLOAD_MAX_SEGMENTS = 5000;
    static final long LAG_WARNING_SEC = 120;
    static final long CLOCK_SKEW_WARNING_SEC = 60;
    private static final Duration TAIL_AUDIT_INTERVAL = Duration.ofMinutes(10);
    private static final Map<String, String> GAP_LABELS = Map.of("LOCAL_ROTATED", "서버 로컬 보존 기간 초과로 삭제됨",
        "TRUNCATED", "로그 파일이 잘림", "FILE_MISSING", "회전된 파일을 찾지 못함", "SUPPRESSED", "journald 가 일부를 버림");

    private final ProjectService projects;
    private final ServerRepository servers;
    private final AgentQueueService agents;
    private final LogSegmentRepository segments;
    private final LogStreamRepository streams;
    private final LogGapRepository gaps;
    private final LogStore store;
    private final LogTailBuffer tail;
    private final LogSettingsService settings;
    private final AuditLogService audit;
    private final RemoteDeployService remoteDeploy;
    private Clock clock = Clock.systemUTC();
    private final Semaphore searchSlots = new Semaphore(2);
    private final Semaphore downloadSlots = new Semaphore(2);
    private final Set<Long> searchingUsers = ConcurrentHashMap.newKeySet();
    private final Map<String, Instant> tailAudits = new ConcurrentHashMap<>();

    public LogQueryService(ProjectService projects, ServerRepository servers, AgentQueueService agents,
                           LogSegmentRepository segments, LogStreamRepository streams, LogGapRepository gaps, LogStore store,
                           LogTailBuffer tail, LogSettingsService settings, AuditLogService audit, RemoteDeployService remoteDeploy) {
        this.projects = projects; this.servers = servers; this.agents = agents;
        this.segments = segments; this.streams = streams; this.gaps = gaps; this.store = store; this.tail = tail;
        this.settings = settings; this.audit = audit; this.remoteDeploy = remoteDeploy;
    }

    void setClock(Clock clock) { this.clock = clock; }

    /** 수집 측 계수(label 불일치·가림 시간 초과)를 상태에 보이기 위해. 없으면(단위 시험) 생략. */
    private LogIngestService logIngest;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setIngest(LogIngestService ingest) { this.logIngest = ingest; }

    private LocalDateTime nowUtc() { return LocalDateTime.now(clock.withZone(ZoneOffset.UTC)); }

    // ================================================================== 범위·권한

    /** serverIds == null 이면 모든 서버(운영자). */
    public record Scope(Long projectId, Set<Long> serverIds, boolean operator, Project project) { }

    public Scope scope(Long projectId, Long serverId, String source, SecurityUserDetails user) {
        boolean operator = isOperator(user);
        boolean nginx = source != null && !LogSegment.SOURCE_CONTAINER.equals(source);
        if (source != null && !Set.of(LogSegment.SOURCE_CONTAINER, LogSegment.SOURCE_NGINX_ACCESS, LogSegment.SOURCE_NGINX_ERROR).contains(source))
            throw bad("로그 소스를 확인하세요.");
        if (nginx && !operator) throw forbidden("nginx 호스트 로그는 운영자 이상만 조회할 수 있습니다.");
        if (projectId == null) {
            if (!operator) throw forbidden("프로젝트를 선택하세요. 프로젝트를 지정하지 않은 로그 조회는 운영자 이상만 할 수 있습니다.");
            return new Scope(null, serverId == null ? null : Set.of(serverId), true, null);
        }
        Project project;
        try {
            project = projects.findByIdWithDetails(projectId, user);
        } catch (IllegalArgumentException missing) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "프로젝트를 찾을 수 없습니다.");
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (Server server : serversOf(project)) ids.add(server.getId());
        if (serverId != null) {
            if (!ids.contains(serverId)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "이 프로젝트의 배포 대상 서버가 아닙니다.");
            ids = Set.of(serverId);
        }
        return new Scope(projectId, ids, operator, project);
    }

    static boolean isOperator(SecurityUserDetails user) {
        return user != null && ("OPERATOR".equals(user.getRole()) || "SUPER_ADMIN".equals(user.getRole()));
    }

    static List<Server> serversOf(Project project) {
        Map<Long, Server> result = new LinkedHashMap<>();
        if (project.getServerGroups() != null) {
            for (ServerGroup group : project.getServerGroups()) {
                if (group.getServers() == null) continue;
                for (Server s : group.getServers()) result.putIfAbsent(s.getId(), s);
            }
        }
        return new ArrayList<>(result.values());
    }

    // ================================================================== 수집 상태

    /** 서버 한 대의 수집 상태(상태 보드 "로그 수집" 열, 실시간 tail 판단). */
    public Map<String, Object> collectionStatus(long serverId) {
        Map<String, Object> status;
        AgentProtocol.RuntimeSnapshot snapshot = null;
        try {
            status = agents.status(serverId);
        } catch (RuntimeException e) {
            return Map.of("state", "NOT_APPLICABLE", "label", "수집 대상 아님", "capable", false, "warnings", List.of());
        }
        try { snapshot = agents.runtime(serverId).snapshot(); } catch (RuntimeException ignored) { }
        return collectionStatus(serverId, status, snapshot);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> collectionStatus(long serverId, Map<String, Object> agentStatus, AgentProtocol.RuntimeSnapshot snapshot) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> readiness = agentStatus.get("readiness") instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        boolean capable = readiness.get("capabilities") instanceof Collection<?> caps && caps.contains(AgentProtocol.LOG_CAPABILITY);
        boolean ingest = settings.current().ingestEnabled();
        LocalDateTime now = nowUtc();
        List<Map<String, Object>> streamRows = new ArrayList<>();
        Long lag = null;
        for (LogStreamRepository.StreamRow row : streams.findByServer(serverId)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("stream", row.stream());
            item.put("lastBatchAt", kst(row.lastBatchAt()));
            item.put("lastEntryAt", kst(row.lastEntryTs()));
            Long streamLag = row.lastBatchAt() == null ? null : Math.max(0, Duration.between(row.lastBatchAt(), now).toSeconds());
            item.put("lagSec", streamLag);
            if (streamLag != null) lag = lag == null ? streamLag : Math.max(lag, streamLag);
            streamRows.add(item);
        }
        List<String> redeploy = new ArrayList<>();
        if (snapshot != null && snapshot.containers() != null) {
            for (var container : snapshot.containers()) {
                if (container.logDriver() != null && !"journald".equals(container.logDriver()) && !container.name().endsWith(".deploy-previous"))
                    redeploy.add(container.name());
            }
        }
        Long localDays = snapshot != null && snapshot.journal() != null && snapshot.journal().oldestEntryAgeSec() != null
            ? snapshot.journal().oldestEntryAgeSec() / 86400 : null;
        Long skew = null;
        if (readiness.get("agentTimeMs") instanceof Number agent && readiness.get("receivedAtMs") instanceof Number received)
            skew = Math.abs(agent.longValue() - received.longValue()) / 1000;
        // r18 R4: 저장소 사용률이 고수위 이상이면 모든 서버의 수집을 507 로 거절한다. "지연"이 아니라 원인을 보여 준다.
        StoreFull full = storeFull();
        LogIngestService.Refusal refusal = logIngest == null ? null : logIngest.lastRefusal(serverId);
        String state, label, detail = null;
        if (!ingest) { state = "DISABLED"; label = "수집 꺼짐"; }
        else if (!capable) { state = "AGENT_R18_REQUIRED"; label = "에이전트 r18 필요"; }
        else if (full != null) { state = "STORE_FULL"; label = STORE_FULL_LABEL; detail = full.message(); }
        // r18 업그레이드: 저장소에 쓸 수 없으면(소유자·권한) 앱은 정상인데 수집만 실패한다. "수집 대기"가 아니라 원인을 보여 준다.
        else if (storeProblem() != null) { state = "STORE_ERROR"; label = STORE_ERROR_LABEL; detail = storeProblem(); }
        else if (streamRows.isEmpty()) { state = "WAITING"; label = "수집 대기"; }
        else if (lag != null && lag > LAG_WARNING_SEC) { state = "LAGGING"; label = "지연 " + lag + "초"; }
        else { state = "OK"; label = "정상"; }
        List<String> warnings = new ArrayList<>();
        if (!redeploy.isEmpty()) warnings.add("재배포 필요 " + redeploy.size() + "개(json-file)");
        // 하루치가 안 되면(설치 직후) 표시하지 않는다. "0일"은 보존 설정이 0일인 것처럼 읽힌다(r18 V04).
        if (localDays != null && localDays >= 1 && localDays < LOCAL_RETENTION_DAYS)
            warnings.add("서버 로컬 로그 " + localDays + "일치(보존 설정 " + LOCAL_RETENTION_DAYS + "일)");
        if (full == null && refusal != null && "LOG_RATE_LIMITED".equals(refusal.code())
            && Duration.between(refusal.at(), now).toSeconds() <= REFUSAL_RECENT_SEC)
            warnings.add("수집 속도 제한으로 늦어지는 중(마지막 " + kst(refusal.at()).substring(11, 19) + ")");
        if (skew != null && skew > CLOCK_SKEW_WARNING_SEC) warnings.add("시계 차이 " + skew + "초");
        if (logIngest != null && logIngest.unlabelledCount(serverId) > 0)
            warnings.add("배포 대상과 맞지 않는 프로젝트 label " + logIngest.unlabelledCount(serverId) + "행(운영자만 조회)");
        if (logIngest != null && logIngest.maskTimeoutCount(serverId) > 0)
            warnings.add("가림 처리 시간 초과로 생략한 행 " + logIngest.maskTimeoutCount(serverId) + "개");
        if (readiness.get("logShipper") instanceof Map<?, ?> shipper && "SERVER_UNSUPPORTED".equals(shipper.get("state")))
            warnings.add("에이전트가 수집 API 를 찾지 못함(404)");
        out.put("state", state);
        out.put("label", label);
        out.put("detail", detail);
        out.put("lastRefusalCode", refusal == null ? null : refusal.code());
        out.put("lastRefusalAt", refusal == null ? null : kst(refusal.at()));
        out.put("capable", capable);
        out.put("ingestEnabled", ingest);
        out.put("lagSec", lag);
        out.put("streams", streamRows);
        out.put("redeployContainers", redeploy);
        out.put("localRetentionDays", localDays);
        out.put("clockSkewSec", skew);
        out.put("warnings", warnings);
        return out;
    }

    static final String STORE_FULL_LABEL = "저장소 가득 참";
    static final String STORE_ERROR_LABEL = "저장소에 쓸 수 없음";
    /** 최근 저장 실패를 "지금도 실패 중"으로 보는 시간(초). 에이전트는 수 초마다 다시 보낸다. */
    static final long STORE_FAILURE_RECENT_SEC = 600;

    /** 중앙 저장소에 쓸 수 없을 때의 안내(화면·health 세부). 쓸 수 있으면 null. */
    public String storeProblem() {
        if (!settings.current().ingestEnabled()) return null;
        String unwritable = store.writeProblem();
        if (unwritable != null) return unwritable + " 로그 수집이 멈춰 있습니다.";
        LocalDateTime failed = logIngest == null ? null : logIngest.lastStoreFailureAt();
        if (failed != null && Duration.between(failed, LocalDateTime.now(java.time.ZoneOffset.UTC)).toSeconds() <= STORE_FAILURE_RECENT_SEC)
            return "최근 로그를 저장소에 쓰지 못했습니다(마지막 실패 " + kst(failed).substring(11, 19) + " KST). 중앙 로그 저장소("
                + store.root() + ")의 소유자·권한과 디스크 상태를 확인하세요.";
        return null;
    }
    /** 서버 로컬 journal·nginx 로그 보존 일수(설치기 정책, docs/33). */
    static final int LOCAL_RETENTION_DAYS = 7;
    static final long REFUSAL_RECENT_SEC = 600;

    /** 중앙 저장소가 고수위 이상일 때의 안내. 아니면 null. */
    record StoreFull(int usedPercent, int highWatermarkPercent) {
        String message() {
            return "저장소 가득 참 — 사용률 " + usedPercent + "%가 고수위 " + highWatermarkPercent
                + "% 이상이라 로그 수집을 멈췄습니다. 보관 기간을 줄이거나 디스크를 늘려 주세요.";
        }
    }

    StoreFull storeFull() {
        LogSettingsService.Settings current = settings.current();
        if (!current.ingestEnabled()) return null;
        int used = store.usagePercent();
        return used >= current.highWatermarkPercent() ? new StoreFull(used, current.highWatermarkPercent()) : null;
    }

    /** 이 서버에서 이 프로젝트(또는 컨테이너)의 실시간 로그를 중앙 수집에서 읽을 수 있는가. 아니면 사유 코드. */
    private String notCollectedReason(Map<String, Object> status, Long projectId, String containerName, AgentProtocol.RuntimeSnapshot snapshot) {
        String state = String.valueOf(status.get("state"));
        if ("NOT_APPLICABLE".equals(state)) return "NOT_APPLICABLE";
        if ("DISABLED".equals(state)) return "INGEST_DISABLED";
        if ("AGENT_R18_REQUIRED".equals(state)) return "AGENT_R18_REQUIRED";
        if ("WAITING".equals(state)) return "WAITING";
        if (snapshot != null && snapshot.containers() != null) {
            boolean anyJournald = false, anyMatching = false;
            for (var container : snapshot.containers()) {
                boolean match = (projectId == null || container.projectId() == projectId)
                    && (containerName == null || containerName.equals(container.name()));
                if (!match || container.name().endsWith(".deploy-previous")) continue;
                anyMatching = true;
                if (container.logDriver() == null || "journald".equals(container.logDriver())) anyJournald = true;
            }
            if (anyMatching && !anyJournald) return "REDEPLOY_REQUIRED";
        }
        return null;
    }

    private static final Map<String, String> REASON_LABELS = Map.of(
        "NOT_APPLICABLE", "중앙 수집 대상이 아닌 서버입니다.",
        "INGEST_DISABLED", "중앙 로그 수집이 꺼져 있습니다.",
        "AGENT_R18_REQUIRED", "에이전트 r18 필요 — 서버 에이전트를 업데이트하면 중앙 수집으로 바뀝니다.",
        "WAITING", "에이전트가 아직 로그를 보내지 않았습니다.",
        "REDEPLOY_REQUIRED", "재배포 필요 — 컨테이너가 json-file 로그 드라이버라 수집되지 않습니다.");

    // ================================================================== 목록

    public Map<String, Object> streams(Long projectId, Long serverId, SecurityUserDetails user) {
        if (projectId == null && !isOperator(user)) {
            // 프로젝트 조회 권한만 있는 사용자: 먼저 프로젝트를 고르게 한다(서버 전체 목록은 보이지 않음).
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("servers", List.of());
            out.put("containers", List.of());
            out.put("projects", visibleProjects(user));
            out.put("operator", false);
            out.put("retentionDays", settings.current().retentionDays());
            return out;
        }
        Scope scope = scope(projectId, serverId, null, user);
        List<Server> targets;
        if (scope.serverIds() == null) {
            targets = servers.findAll().stream().filter(s -> s.getServerType() == ServerType.WEB || s.getServerType() == ServerType.WAS).toList();
        } else {
            targets = scope.serverIds().stream().map(id -> servers.findById(id).orElse(null)).filter(Objects::nonNull).toList();
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Server server : targets) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("serverId", server.getId());
            row.put("serverName", server.getName());
            row.put("serverType", server.getServerType().name());
            row.put("environment", server.getEnvironment() == null ? null : server.getEnvironment().name());
            row.put("agent", server.isAgentControlled());
            row.put("collection", server.isAgentControlled() ? collectionStatus(server.getId())
                : Map.of("state", "NOT_APPLICABLE", "label", "SSH 관리 서버 · 수집 없음", "capable", false, "warnings", List.of()));
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("servers", rows);
        out.put("containers", segments.containerNames(scope.serverIds(), scope.projectId(), nowUtc().minusDays(settings.current().retentionDays())));
        out.put("projects", visibleProjects(user));
        out.put("operator", scope.operator());
        out.put("retentionDays", settings.current().retentionDays());
        return out;
    }

    private List<Map<String, Object>> visibleProjects(SecurityUserDetails user) {
        List<Map<String, Object>> visible = new ArrayList<>();
        for (Project p : projects.findVisibleActive(user)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", p.getId());
            item.put("name", p.getName());
            visible.add(item);
        }
        return visible;
    }

    // ================================================================== tail

    public Map<String, Object> tail(Long projectId, long serverId, String containerName, String source, long afterSeq, String epoch,
                                    int limit, SecurityUserDetails user) {
        String src = source == null ? LogSegment.SOURCE_CONTAINER : source;
        if (containerName != null && !LogStore.CONTAINER_NAME.matcher(containerName).matches()) throw bad("컨테이너 이름을 확인하세요.");
        Scope scope = scope(projectId, serverId, src, user);
        int max = Math.max(1, Math.min(limit, 1000));
        Map<String, Object> status;
        AgentProtocol.RuntimeSnapshot snapshot = null;
        try {
            Map<String, Object> agentStatus = agents.status(serverId);
            try { snapshot = agents.runtime(serverId).snapshot(); } catch (RuntimeException ignored) { }
            status = collectionStatus(serverId, agentStatus, snapshot);
        } catch (RuntimeException e) {
            status = Map.of("state", "NOT_APPLICABLE");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (scope.project() != null && LogSegment.SOURCE_CONTAINER.equals(src)) {
            // 정적 파일·프록시 배포에는 컨테이너 로그가 없다 → 화면은 예전 경로의 안내 문구를 그대로 보인다.
            Server target = serversOf(scope.project()).stream().filter(s -> s.getId() == serverId).findFirst().orElse(null);
            if (target != null && remoteDeploy.artifactTypeOf(scope.project(), target) != com.portfolio.deployops.domain.ArtifactType.CONTAINER) {
                out.put("collected", false);
                out.put("reason", "NOT_CONTAINER");
                out.put("reasonLabel", "정적 파일·프록시에는 프로젝트 컨테이너 로그가 없습니다.");
                return out;
            }
        }
        String reason = notCollectedReason(status, LogSegment.SOURCE_CONTAINER.equals(src) ? scope.projectId() : null, containerName, snapshot);
        out.put("lagSec", status.get("lagSec"));
        if (reason != null) {
            out.put("collected", false);
            out.put("reason", reason);
            out.put("reasonLabel", REASON_LABELS.get(reason));
            return out;
        }
        Long project = LogSegment.SOURCE_CONTAINER.equals(src) ? scope.projectId() : null;
        Predicate<LogTailBuffer.TailLine> filter = line -> (project == null || project.equals(line.projectId()))
            && (containerName == null || containerName.equals(line.containerName()));
        boolean continuing = epoch != null && epoch.equals(tail.epoch()) && afterSeq > 0;
        List<Map<String, Object>> lines = new ArrayList<>();
        if (continuing) {
            for (var line : tail.tail(serverId, src, filter, afterSeq, max)) lines.add(tailRow(line.seq(), line.tsMicros(), line.containerName(), line.stream(), line.message()));
        } else {
            List<LogTailBuffer.TailLine> ring = tail.tail(serverId, src, filter, 0, max);
            if (!ring.isEmpty()) {
                for (var line : ring) lines.add(tailRow(line.seq(), line.tsMicros(), line.containerName(), line.stream(), line.message()));
            } else {
                lines.addAll(fromLatestSegments(serverId, src, project, containerName, max));
            }
        }
        out.put("collected", true);
        out.put("epoch", tail.epoch());
        out.put("lastSeq", tail.lastSeq());
        out.put("lines", lines);
        auditTail(user, scope, serverId, src);
        return out;
    }

    private List<Map<String, Object>> fromLatestSegments(long serverId, String source, Long projectId, String containerName, int max) {
        List<LogSegment> recent = segments.latest(serverId, source, projectId, containerName, 4);
        List<Map<String, Object>> rows = new ArrayList<>();
        ArrayDeque<Map<String, Object>> window = new ArrayDeque<>();
        List<LogSegment> ordered = new ArrayList<>(recent);
        ordered.sort(Comparator.comparing(LogSegment::firstTs));
        for (LogSegment segment : ordered) {
            try (BufferedReader reader = store.reader(segment.relPath(), segment.committedLength())) {
                for (String raw; (raw = reader.readLine()) != null; ) {
                    LogStore.StoredLine line = LogStore.parse(raw);
                    if (line == null) continue;
                    window.addLast(tailRow(0, line.tsMicros(), segment.containerName(), line.stream(), line.message()));
                    if (window.size() > max) window.removeFirst();
                }
            } catch (IOException | RuntimeException e) {
                log.debug("tail fallback read failed {}: {}", segment.relPath(), e.toString());
            }
        }
        rows.addAll(window);
        rows.sort(Comparator.comparing(r -> (Long) r.get("tsMicros")));
        return rows;
    }

    private static Map<String, Object> tailRow(long seq, long micros, String container, String stream, String message) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("seq", seq);
        row.put("tsMicros", micros);
        row.put("time", kstMicros(micros));
        row.put("container", container);
        row.put("stream", stream);
        row.put("message", message);
        return row;
    }

    private void auditTail(SecurityUserDetails user, Scope scope, long serverId, String source) {
        String key = (user == null ? "-" : user.getId()) + "|" + serverId + "|" + scope.projectId() + "|" + source;
        Instant now = clock.instant();
        Instant previous = tailAudits.get(key);
        if (previous != null && Duration.between(previous, now).compareTo(TAIL_AUDIT_INTERVAL) < 0) return;
        tailAudits.put(key, now);
        if (tailAudits.size() > 10_000) tailAudits.entrySet().removeIf(e -> Duration.between(e.getValue(), now).compareTo(TAIL_AUDIT_INTERVAL) > 0);
        audit.recordCurrent("LOG_TAIL", "LOG", String.valueOf(serverId),
            "실시간 로그 조회 server=" + serverId + (scope.projectId() == null ? "" : " project=" + scope.projectId()) + " source=" + source, AuditResult.SUCCESS);
    }

    // ================================================================== 검색

    public record SearchQuery(Long projectId, Long serverId, String source, String container, String environment,
                              String from, String to, String q, boolean ignoreCase, int limit) { }

    private record Plan(Scope scope, String source, LocalDateTime from, LocalDateTime to, LogSegmentRepository.Filter filter, String needle) { }

    private Plan plan(SearchQuery query, SecurityUserDetails user) {
        String source = query.source() == null || query.source().isBlank() ? LogSegment.SOURCE_CONTAINER : query.source();
        Scope scope = scope(query.projectId(), query.serverId(), source, user);
        if (query.container() != null && !query.container().isBlank() && !LogStore.CONTAINER_NAME.matcher(query.container()).matches())
            throw bad("컨테이너 이름을 확인하세요.");
        String environment = query.environment() == null || query.environment().isBlank() ? null : query.environment();
        if (environment != null && !Set.of("TEST", "PROD").contains(environment)) throw bad("환경을 확인하세요.");
        LocalDateTime to = query.to() == null || query.to().isBlank() ? nowUtc() : parseKst(query.to(), "종료 시각");
        LocalDateTime from = query.from() == null || query.from().isBlank() ? to.minusHours(1) : parseKst(query.from(), "시작 시각");
        if (from.isAfter(to)) throw bad("시작 시각이 종료 시각보다 늦습니다.");
        String needle = query.q() == null ? "" : query.q();
        if (needle.length() > 200) throw bad("검색어는 200자 이하로 입력하세요.");
        Long project = LogSegment.SOURCE_CONTAINER.equals(source) ? scope.projectId() : null;
        String container = LogSegment.SOURCE_CONTAINER.equals(source) && query.container() != null && !query.container().isBlank() ? query.container() : null;
        var filter = new LogSegmentRepository.Filter(scope.serverIds(), source, container, project, from, to, environment);
        return new Plan(scope, source, from, to, filter, needle);
    }

    public Map<String, Object> search(SearchQuery query, SecurityUserDetails user) {
        Plan plan = plan(query, user);
        int limit = Math.max(1, Math.min(query.limit() <= 0 ? 500 : query.limit(), SEARCH_MAX_ROWS));
        Long userId = user == null ? -1L : user.getId();
        if (!searchingUsers.add(userId)) throw tooMany("이미 진행 중인 로그 검색이 있습니다. 끝난 뒤 다시 시도하세요.");
        try {
            if (!searchSlots.tryAcquire()) throw tooMany("다른 로그 검색이 진행 중입니다. 잠시 뒤 다시 시도하세요.");
            try {
                return runSearch(plan, query.ignoreCase(), limit);
            } finally {
                searchSlots.release();
            }
        } finally {
            searchingUsers.remove(userId);
            audit.recordCurrent("LOG_SEARCH", "LOG", plan.scope().projectId() == null ? "server" : String.valueOf(plan.scope().projectId()),
                describe(plan) + " q=" + plan.needle(), AuditResult.SUCCESS);
        }
    }

    private Map<String, Object> runSearch(Plan plan, boolean ignoreCase, int limit) {
        long deadline = System.nanoTime() + SEARCH_DEADLINE.toNanos();
        List<LogSegment> candidates = segments.search(plan.filter(), SEARCH_MAX_SEGMENTS + 1);
        int unreadable = segments.countUnreadable(plan.filter());
        String truncatedReason = null;
        if (candidates.size() > SEARCH_MAX_SEGMENTS) { candidates = candidates.subList(0, SEARCH_MAX_SEGMENTS); truncatedReason = "SEGMENTS"; }
        String needle = ignoreCase ? plan.needle().toLowerCase(Locale.ROOT) : plan.needle();
        long fromMicros = LogStore.toMicros(plan.from()), toMicros = LogStore.toMicros(plan.to());
        long inflated = 0, linesRead = 0;
        int scanned = 0;
        List<Map<String, Object>> rows = new ArrayList<>();
        outer:
        for (LogSegment segment : candidates) {
            scanned++;
            try (BufferedReader reader = store.reader(segment.relPath(), segment.committedLength())) {
                for (String raw; (raw = reader.readLine()) != null; ) {
                    inflated += raw.length() + 1;
                    if (inflated > SEARCH_MAX_INFLATED) { truncatedReason = "BYTES"; break outer; }
                    if (++linesRead % 2048 == 0 && System.nanoTime() > deadline) { truncatedReason = "TIME"; break outer; }
                    LogStore.StoredLine line = LogStore.parse(raw);
                    if (line == null || line.tsMicros() < fromMicros || line.tsMicros() > toMicros) continue;
                    if (!needle.isEmpty()) {
                        String haystack = ignoreCase ? line.message().toLowerCase(Locale.ROOT) : line.message();
                        if (!haystack.contains(needle)) continue;
                    }
                    rows.add(resultRow(segment, line));
                    if (rows.size() >= limit) { truncatedReason = truncatedReason == null ? "ROWS" : truncatedReason; break outer; }
                }
            } catch (IOException | RuntimeException e) {
                log.warn("log search read failed {}: {}", segment.relPath(), e.toString());
                unreadable++;
            }
            if (System.nanoTime() > deadline) { truncatedReason = "TIME"; break; }
        }
        rows.sort(Comparator.comparing(r -> (Long) r.get("tsMicros")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", rows);
        out.put("gaps", gapRows(plan));
        out.put("truncated", truncatedReason != null);
        out.put("truncatedReason", truncatedReason);
        out.put("scannedSegments", scanned);
        out.put("skippedSegments", unreadable);
        out.put("skippedNote", unreadable == 0 ? null
            : "손상되었거나 파일이 없는 세그먼트 " + unreadable + "개는 건너뛰었습니다. 백업에서 복원하거나 관리자에게 알리세요.");
        out.put("from", kst(plan.from()));
        out.put("to", kst(plan.to()));
        return out;
    }

    private List<Map<String, Object>> gapRows(Plan plan) {
        List<String> streamNames = switch (plan.source()) {
            case LogSegment.SOURCE_NGINX_ACCESS -> List.of(AgentProtocol.STREAM_NGINX_ACCESS);
            case LogSegment.SOURCE_NGINX_ERROR -> List.of(AgentProtocol.STREAM_NGINX_ERROR);
            default -> List.of(AgentProtocol.STREAM_JOURNAL);
        };
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var gap : gaps.overlapping(plan.scope().serverIds(), streamNames, plan.from(), plan.to(), 200)) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("serverId", gap.serverId());
            row.put("serverName", servers.findById(gap.serverId()).map(Server::getName).orElse("서버 " + gap.serverId()));
            row.put("stream", gap.stream());
            row.put("from", kst(gap.fromTs()));
            row.put("to", kst(gap.toTs()));
            row.put("fromMicros", LogStore.toMicros(gap.fromTs()));
            row.put("reason", gap.reason());
            row.put("reasonLabel", GAP_LABELS.getOrDefault(gap.reason(), gap.reason()));
            rows.add(row);
        }
        return rows;
    }

    private static Map<String, Object> resultRow(LogSegment segment, LogStore.StoredLine line) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("tsMicros", line.tsMicros());
        row.put("time", kstMicros(line.tsMicros()));
        row.put("serverId", segment.serverId());
        row.put("serverName", segment.serverName());
        row.put("source", segment.source());
        row.put("container", segment.containerName());
        row.put("environment", segment.environment());
        row.put("stream", line.stream());
        row.put("message", line.message());
        return row;
    }

    // ================================================================== 다운로드

    /** 다운로드 준비: 권한·범위를 확인하고 감사를 남긴 뒤, 응답 스트림에 쓰는 작업을 돌려준다. */
    /**
     * 다운로드. 요청 스레드에서 동기로 쓴다(r18 review 1): StreamingResponseBody 는 MVC 비동기 기본 제한(30초)에 끊기고
     * 배포 실행 공용 풀을 쓴다. 동시 2건 슬롯은 어떤 실패(열기 실패·쓰기 실패·클라이언트 끊김)에도 finally 에서 돌려준다.
     *
     * @param open 파일 이름을 받아 응답 헤더를 쓰고 본문 스트림을 돌려준다
     */
    public void download(SearchQuery query, SecurityUserDetails user, DownloadTarget open) throws IOException {
        Plan plan = plan(query, user);
        if (!downloadSlots.tryAcquire()) throw tooMany("다른 로그 다운로드가 진행 중입니다. 잠시 뒤 다시 시도하세요.");
        try {
            audit.recordCurrent("LOG_DOWNLOAD", "LOG", plan.scope().projectId() == null ? "server" : String.valueOf(plan.scope().projectId()),
                describe(plan) + " q=" + plan.needle(), AuditResult.SUCCESS);
            String name = "logs-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").format(plan.from().atOffset(ZoneOffset.UTC).atZoneSameInstant(KST))
                + "-" + DateTimeFormatter.ofPattern("yyyyMMdd-HHmm").format(plan.to().atOffset(ZoneOffset.UTC).atZoneSameInstant(KST)) + ".log.gz";
            writeDownload(plan, query.ignoreCase(), open.open(name));
        } finally {
            downloadSlots.release();
        }
    }

    @FunctionalInterface
    public interface DownloadTarget { OutputStream open(String fileName) throws IOException; }

    int availableDownloadSlots() { return downloadSlots.availablePermits(); }

    void writeDownload(Plan plan, boolean ignoreCase, OutputStream target) throws IOException {
        List<LogSegment> candidates = segments.search(plan.filter(), DOWNLOAD_MAX_SEGMENTS);
        int unreadable = segments.countUnreadable(plan.filter());
        String needle = ignoreCase ? plan.needle().toLowerCase(Locale.ROOT) : plan.needle();
        long fromMicros = LogStore.toMicros(plan.from()), toMicros = LogStore.toMicros(plan.to());
        long written = 0;
        try (GZIPOutputStream gzip = new GZIPOutputStream(target, 65536);
             Writer writer = new OutputStreamWriter(gzip, StandardCharsets.UTF_8)) {
            writer.write("# 시각(KST)\t서버\t컨테이너\t스트림\t메시지 — 범위 " + kst(plan.from()) + " ~ " + kst(plan.to()) + " (KST)\n");
            if (unreadable > 0) writer.write("# 손상되었거나 파일이 없는 세그먼트 " + unreadable + "개는 건너뛰었습니다.\n");
            outer:
            for (LogSegment segment : candidates) {
                try (BufferedReader reader = store.reader(segment.relPath(), segment.committedLength())) {
                    for (String raw; (raw = reader.readLine()) != null; ) {
                        LogStore.StoredLine line = LogStore.parse(raw);
                        if (line == null || line.tsMicros() < fromMicros || line.tsMicros() > toMicros) continue;
                        if (!needle.isEmpty() && !(ignoreCase ? line.message().toLowerCase(Locale.ROOT) : line.message()).contains(needle)) continue;
                        StringBuilder text = new StringBuilder(line.message().length() + 64);
                        text.append(kstMicros(line.tsMicros())).append('\t').append(segment.serverName()).append('\t')
                            .append(segment.containerName() == null ? segment.source() : segment.containerName()).append('\t')
                            .append(line.stream()).append('\t');
                        LogStore.escape(text, line.message());
                        text.append('\n');
                        written += text.length();
                        if (written > DOWNLOAD_MAX_BYTES) {
                            writer.write("# 200MiB 제한에 걸려 여기서 멈췄습니다. 기간을 줄여 다시 받으세요.\n");
                            break outer;
                        }
                        writer.write(text.toString());
                    }
                } catch (IOException e) {
                    writer.write("# 세그먼트를 읽지 못했습니다: " + segment.relPath() + "\n");
                }
            }
            if (candidates.size() >= DOWNLOAD_MAX_SEGMENTS) writer.write("# 세그먼트가 너무 많아 일부만 담았습니다. 기간을 줄여 다시 받으세요.\n");
        }
    }

    // ================================================================== 설정

    public Map<String, Object> settingsView() {
        LogSettingsService.Settings current = settings.current();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("retentionDays", current.retentionDays());
        out.put("ingestEnabled", current.ingestEnabled());
        out.put("highWatermarkPercent", current.highWatermarkPercent());
        out.put("extraPatterns", current.extraPatterns());
        out.put("piiMasking", current.piiMasking());
        var usage = segments.usage();
        var disk = store.diskUsage();
        out.put("storeRoot", store.root().toString());
        out.put("segmentCount", usage.segments());
        out.put("storedBytes", usage.bytes());
        out.put("oldest", kst(usage.oldest()));
        out.put("diskTotalBytes", disk.totalBytes());
        out.put("diskUsableBytes", disk.usableBytes());
        out.put("diskUsedPercent", disk.usedPercent());
        // r18 R4: 수집 판단과 같은 기준(LogStore.usagePercent, 캐시 포함)으로 "가득 참"을 알린다.
        StoreFull full = storeFull();
        out.put("storeFull", full != null);
        out.put("storeFullMessage", full == null ? null : full.message());
        String problem = storeProblem();
        out.put("storeWritable", problem == null);
        out.put("storeProblemMessage", problem);
        return out;
    }

    // ================================================================== 보조

    private String describe(Plan plan) {
        return "source=" + plan.source() + (plan.scope().projectId() == null ? "" : " project=" + plan.scope().projectId())
            + (plan.scope().serverIds() == null ? " servers=all" : " servers=" + plan.scope().serverIds())
            + (plan.filter().containerName() == null ? "" : " container=" + plan.filter().containerName())
            + " range=" + kst(plan.from()) + "~" + kst(plan.to());
    }

    /** 화면 입력(KST, yyyy-MM-ddTHH:mm[:ss]) → UTC LocalDateTime. */
    static LocalDateTime parseKst(String value, String label) {
        try {
            LocalDateTime local = LocalDateTime.parse(value.trim().replace(' ', 'T'));
            return local.atZone(KST).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime();
        } catch (DateTimeParseException e) {
            throw bad(label + "을 yyyy-MM-ddTHH:mm 형식으로 입력하세요.");
        }
    }

    static String kst(LocalDateTime utc) {
        return utc == null ? null : KST_TEXT.format(utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(KST));
    }

    static String kstMicros(long micros) {
        LocalDateTime utc = LogStore.toUtc(micros);
        return KST_TEXT.format(utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(KST));
    }

    static String kstShort(LocalDateTime utc) {
        return utc == null ? null : KST_SHORT.format(utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(KST));
    }

    private static ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
    private static ResponseStatusException forbidden(String message) { return new ResponseStatusException(HttpStatus.FORBIDDEN, message); }
    private static ResponseStatusException tooMany(String message) { return new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, message); }
}
