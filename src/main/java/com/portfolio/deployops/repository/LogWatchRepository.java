package com.portfolio.deployops.repository;

import com.portfolio.deployops.domain.LogSegment;
import com.portfolio.deployops.domain.LogWatchIncident;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/**
 * r19 AI 로그 감시 표(V70) 접근. {@link LogSegmentRepository} 처럼 JdbcTemplate 고정 SQL 로 두어
 * H2(MySQL 모드) 시험에서 같은 SQL 을 그대로 돌린다. 시각은 모두 UTC LocalDateTime.
 */
@Repository
public class LogWatchRepository {
    private static final String SEGMENT_COLUMNS = "s.id,s.server_id,s.server_name,s.source,s.project_id,s.component_id,s.environment,"
        + "s.container_name,s.hour_start,s.seq,s.rel_path,s.first_ts,s.last_ts,s.line_count,s.raw_bytes,s.committed_length,s.sealed,"
        + "s.sha256,s.prev_sha256,s.state,s.created_at,s.sealed_at";
    private static final String INCIDENT_COLUMNS = "id,signature,project_id,environment,source,exception_class,normalized_text,server_ids,"
        + "server_names,container_names,last_server_id,first_seen_at,last_seen_at,occurrence_count,last_cycle_count,excerpt,search_hint,"
        + "verdict,severity,reason,action_items,judge_source,judge_note,model_name,judged_at,ai_pending,status,acked_by,acked_at,"
        + "resolved_by,resolved_at,reopened_count,notified_at,created_at,updated_at";
    private final JdbcTemplate jdbc;

    public LogWatchRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    // ------------------------------------------------------------------ 커서

    /** 아직 다 읽지 않은 세그먼트와 그 커서. */
    public record Pending(LogSegment segment, long processedLength, long skipLines, boolean hasCursor) { }

    /**
     * 마지막 줄이 {@code lastTsFrom}(감시 시작 기준) 이후이고 아직 끝까지 처리하지 않은(커서 없음·처리 위치 &lt; 커밋 길이·
     * member 중간) OK 세그먼트. 오래된 것부터.
     * <p>R4: 따라잡기 한도(horizon)로 거르지 않는다. 마지막 줄이 한도보다 오래된 세그먼트도(봉인 여부와 무관) 여기서 골라야
     * 서비스가 그 줄을 "건너뛴 줄"로 세어 감시 지연으로 남기고 커서를 끝까지 옮긴다. 거르면 아무 기록 없이 버려진다.
     */
    public List<Pending> pendingSegments(LocalDateTime lastTsFrom, int limit) {
        return jdbc.query("SELECT " + SEGMENT_COLUMNS + ",c.processed_length AS c_len,c.skip_lines AS c_skip,c.segment_id AS c_id"
                + " FROM log_segment s LEFT JOIN log_watch_cursor c ON c.segment_id=s.id"
                + " WHERE s.state='OK' AND s.last_ts>=? AND (c.segment_id IS NULL OR c.processed_length<s.committed_length OR c.skip_lines>0)"
                + " ORDER BY s.last_ts,s.id LIMIT ?",
            (r, n) -> {
                long id = r.getLong("c_id");
                boolean has = !r.wasNull();
                return new Pending(segment(r), has ? r.getLong("c_len") : 0, has ? r.getLong("c_skip") : 0, has);
            }, lastTsFrom, limit);
    }

    public void saveCursor(long segmentId, long processedLength, long skipLines, LocalDateTime now) {
        int updated = jdbc.update("UPDATE log_watch_cursor SET processed_length=?,skip_lines=?,updated_at=? WHERE segment_id=?",
            processedLength, skipLines, now, segmentId);
        if (updated == 0) jdbc.update("INSERT INTO log_watch_cursor(segment_id,processed_length,skip_lines,updated_at) VALUES(?,?,?,?)",
            segmentId, processedLength, skipLines, now);
    }

    public Optional<long[]> cursor(long segmentId) {
        return jdbc.query("SELECT processed_length,skip_lines FROM log_watch_cursor WHERE segment_id=?",
            (r, n) -> new long[] {r.getLong(1), r.getLong(2)}, segmentId).stream().findFirst();
    }

    /**
     * 세그먼트가 지워졌거나 마지막 줄이 감시 시작 기준({@code lastTsBefore})보다 오래된 세그먼트의 커서를 지운다(감시 범위 밖).
     * 시작 기준 이후 세그먼트의 커서는 남긴다 — 지우면 {@link #pendingSegments} 가 처음 보는 세그먼트로 다시 고른다(R4).
     * {@code lastTsBefore} 가 null 이면 지워진 세그먼트의 커서만 지운다.
     */
    public int deleteStaleCursors(LocalDateTime lastTsBefore) {
        String missing = "DELETE FROM log_watch_cursor WHERE NOT EXISTS (SELECT 1 FROM log_segment s WHERE s.id=log_watch_cursor.segment_id)";
        if (lastTsBefore == null) return jdbc.update(missing);
        return jdbc.update(missing + " OR EXISTS (SELECT 1 FROM log_segment s WHERE s.id=log_watch_cursor.segment_id AND s.last_ts<?)", lastTsBefore);
    }

    // ------------------------------------------------------------------ 실행 표식(임대)

    /** 비어 있거나 만료됐거나 내 것이면 가져온다. */
    public boolean tryLease(String owner, LocalDateTime now, LocalDateTime until) {
        return jdbc.update("UPDATE log_watch_lease SET owner=?,expires_at=?,heartbeat_at=? WHERE id=1"
            + " AND (owner IS NULL OR owner=? OR expires_at IS NULL OR expires_at<?)", owner, until, now, owner, now) == 1;
    }

    public void releaseLease(String owner) {
        jdbc.update("UPDATE log_watch_lease SET owner=NULL,expires_at=NULL WHERE id=1 AND owner=?", owner);
    }

    public record Lease(String owner, LocalDateTime expiresAt, LocalDateTime heartbeatAt) { }

    public Optional<Lease> lease() {
        return jdbc.query("SELECT owner,expires_at,heartbeat_at FROM log_watch_lease WHERE id=1",
            (r, n) -> new Lease(r.getString(1), r.getObject(2, LocalDateTime.class), r.getObject(3, LocalDateTime.class))).stream().findFirst();
    }

    // ------------------------------------------------------------------ 사건

    public Optional<LogWatchIncident> findBySignature(String signature) {
        return jdbc.query("SELECT " + INCIDENT_COLUMNS + " FROM log_watch_incident WHERE signature=?", this::incident, signature)
            .stream().findFirst();
    }

    public Optional<LogWatchIncident> findById(long id) {
        return jdbc.query("SELECT " + INCIDENT_COLUMNS + " FROM log_watch_incident WHERE id=?", this::incident, id).stream().findFirst();
    }

    public long insert(LogWatchIncident i) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var ps = connection.prepareStatement("""
                INSERT INTO log_watch_incident(signature,project_id,environment,source,exception_class,normalized_text,server_ids,
                  server_names,container_names,last_server_id,first_seen_at,last_seen_at,occurrence_count,last_cycle_count,excerpt,
                  search_hint,verdict,severity,reason,action_items,judge_source,judge_note,model_name,judged_at,ai_pending,status,
                  reopened_count,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,?,?)
                """, Statement.RETURN_GENERATED_KEYS);
            int n = 1;
            ps.setString(n++, i.signature()); ps.setObject(n++, i.projectId()); ps.setString(n++, i.environment());
            ps.setString(n++, i.source()); ps.setString(n++, i.exceptionClass()); ps.setString(n++, i.normalizedText());
            ps.setString(n++, i.serverIds()); ps.setString(n++, i.serverNames()); ps.setString(n++, i.containerNames());
            ps.setObject(n++, i.lastServerId()); ps.setObject(n++, i.firstSeenAt()); ps.setObject(n++, i.lastSeenAt());
            ps.setLong(n++, i.occurrenceCount()); ps.setInt(n++, i.lastCycleCount()); ps.setString(n++, i.excerpt());
            ps.setString(n++, i.searchHint()); ps.setString(n++, i.verdict()); ps.setInt(n++, i.severity());
            ps.setString(n++, i.reason()); ps.setString(n++, i.actionItems()); ps.setString(n++, i.judgeSource());
            ps.setString(n++, i.judgeNote()); ps.setString(n++, i.modelName()); ps.setObject(n++, i.judgedAt());
            ps.setBoolean(n++, i.aiPending()); ps.setString(n++, i.status()); ps.setObject(n++, i.createdAt());
            ps.setObject(n, i.updatedAt());
            return ps;
        }, keys);
        Number key = keys.getKeyList().isEmpty() ? null : (Number) keys.getKeyList().getFirst().values().iterator().next();
        if (key == null) throw new IllegalStateException("log_watch_incident id 를 받지 못했습니다.");
        return key.longValue();
    }

    /** 재발 반영: 건수·시각·서버 목록·(규칙 판정)·상태(해결 → 새로 열림). */
    public int updateOccurrence(LogWatchIncident i) {
        return jdbc.update("""
            UPDATE log_watch_incident SET server_ids=?,server_names=?,container_names=?,last_server_id=?,first_seen_at=?,last_seen_at=?,
              occurrence_count=?,last_cycle_count=?,excerpt=?,search_hint=?,verdict=?,severity=?,reason=?,action_items=?,judge_source=?,
              judge_note=?,model_name=?,judged_at=?,ai_pending=?,status=?,resolved_by=?,resolved_at=?,reopened_count=?,notified_at=?,updated_at=?
            WHERE id=?
            """, i.serverIds(), i.serverNames(), i.containerNames(), i.lastServerId(), i.firstSeenAt(), i.lastSeenAt(),
            i.occurrenceCount(), i.lastCycleCount(), i.excerpt(), i.searchHint(), i.verdict(), i.severity(), i.reason(),
            i.actionItems(), i.judgeSource(), i.judgeNote(), i.modelName(), i.judgedAt(), i.aiPending(), i.status(),
            i.resolvedBy(), i.resolvedAt(), i.reopenedCount(), i.notifiedAt(), i.updatedAt(), i.id());
    }

    /** AI 판정(또는 AI 실패 뒤 규칙 유지) 결과. */
    public int updateJudgment(long id, String verdict, int severity, String reason, String actionItems, String source, String note,
                              String model, LocalDateTime judgedAt) {
        return jdbc.update("""
            UPDATE log_watch_incident SET verdict=?,severity=?,reason=?,action_items=?,judge_source=?,judge_note=?,model_name=?,
              judged_at=?,ai_pending=0,updated_at=? WHERE id=?
            """, verdict, severity, reason, actionItems, source, note, model, judgedAt, judgedAt, id);
    }

    public int clearPending(long id, String note, LocalDateTime now) {
        return jdbc.update("UPDATE log_watch_incident SET ai_pending=0,judge_note=?,updated_at=? WHERE id=?", note, now, id);
    }

    public List<LogWatchIncident> findPendingAi(int limit) {
        return jdbc.query("SELECT " + INCIDENT_COLUMNS + " FROM log_watch_incident WHERE ai_pending=1"
            + " ORDER BY severity DESC,last_seen_at DESC,id LIMIT ?", this::incident, limit);
    }

    public int markNotified(long id, LocalDateTime now) {
        return jdbc.update("UPDATE log_watch_incident SET notified_at=? WHERE id=?", now, id);
    }

    /** 상태 바꾸기. 같은 상태로는 바꾸지 않는다(감사 기록이 두 번 남지 않게). */
    public int ack(long id, String by, LocalDateTime now) {
        return jdbc.update("UPDATE log_watch_incident SET status='ACK',acked_by=?,acked_at=?,updated_at=? WHERE id=? AND status='NEW'",
            by, now, now, id);
    }

    public int resolve(long id, String by, LocalDateTime now) {
        return jdbc.update("UPDATE log_watch_incident SET status='RESOLVED',resolved_by=?,resolved_at=?,updated_at=? WHERE id=? AND status<>'RESOLVED'",
            by, now, now, id);
    }

    /** 화면 조회 조건. visibleProjects == null 이면 전체(운영자), 아니면 그 프로젝트의 컨테이너 사건만. */
    public record Filter(List<String> verdicts, Long projectId, String environment, LocalDateTime from, LocalDateTime to,
                         String status, Collection<Long> visibleProjects) { }

    public List<LogWatchIncident> search(Filter f, int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT " + INCIDENT_COLUMNS + " FROM log_watch_incident WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (!where(sql, args, f, true)) return List.of();
        sql.append(" ORDER BY CASE WHEN verdict='OUTAGE' AND status<>'RESOLVED' THEN 0 ELSE 1 END, last_seen_at DESC, id DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql.toString(), this::incident, args.toArray());
    }

    public long count(Filter f) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM log_watch_incident WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (!where(sql, args, f, true)) return 0;
        Long n = jdbc.queryForObject(sql.toString(), Long.class, args.toArray());
        return n == null ? 0 : n;
    }

    /** 판정별 건수(판정 조건은 빼고 나머지 조건은 같게). */
    public Map<String, Long> countByVerdict(Filter f) {
        StringBuilder sql = new StringBuilder("SELECT verdict, COUNT(*) AS n FROM log_watch_incident WHERE 1=1");
        List<Object> args = new ArrayList<>();
        Map<String, Long> out = new LinkedHashMap<>();
        if (!where(sql, args, f, false)) return out;
        sql.append(" GROUP BY verdict");
        jdbc.query(sql.toString(), (ResultSet r) -> { out.put(r.getString("verdict"), r.getLong("n")); }, args.toArray());
        return out;
    }

    private static boolean where(StringBuilder sql, List<Object> args, Filter f, boolean withVerdict) {
        if (f.visibleProjects() != null) {
            if (f.visibleProjects().isEmpty()) return false;
            sql.append(" AND source='CONTAINER' AND project_id IN (")
                .append(String.join(",", f.visibleProjects().stream().map(x -> "?").toList())).append(')');
            args.addAll(f.visibleProjects());
        }
        if (withVerdict && f.verdicts() != null && !f.verdicts().isEmpty()) {
            sql.append(" AND verdict IN (").append(String.join(",", f.verdicts().stream().map(x -> "?").toList())).append(')');
            args.addAll(f.verdicts());
        }
        if (f.projectId() != null) { sql.append(" AND project_id=?"); args.add(f.projectId()); }
        if (f.environment() != null) { sql.append(" AND environment=?"); args.add(f.environment()); }
        if (f.from() != null) { sql.append(" AND last_seen_at>=?"); args.add(f.from()); }
        if (f.to() != null) { sql.append(" AND last_seen_at<=?"); args.add(f.to()); }
        if (f.status() != null) { sql.append(" AND status=?"); args.add(f.status()); }
        return true;
    }

    /** 마지막 발생이 기준보다 오래된 사건을 지운다. */
    public int deleteIncidentsBefore(LocalDateTime lastSeenBefore) {
        return jdbc.update("DELETE FROM log_watch_incident WHERE last_seen_at<?", lastSeenBefore);
    }

    // ------------------------------------------------------------------ 실행 기록

    public long startRun(String instance, LocalDateTime startedAt) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var ps = connection.prepareStatement("INSERT INTO log_watch_run(instance_id,started_at,status) VALUES(?,?,'RUNNING')",
                Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, instance);
            ps.setObject(2, startedAt);
            return ps;
        }, keys);
        Number key = keys.getKeyList().isEmpty() ? null : (Number) keys.getKeyList().getFirst().values().iterator().next();
        if (key == null) throw new IllegalStateException("log_watch_run id 를 받지 못했습니다.");
        return key.longValue();
    }

    public record Run(Long id, String instanceId, LocalDateTime startedAt, LocalDateTime finishedAt, String status, int segmentsRead,
                      long linesRead, int candidates, int incidentsNew, int incidentsUpdated, int aiCalls, int aiFailures,
                      String aiStatus, String aiMessage, long lagSec, long skippedLines, boolean lineCapHit, String message) { }

    public void finishRun(Run run) {
        jdbc.update("""
            UPDATE log_watch_run SET finished_at=?,status=?,segments_read=?,lines_read=?,candidates=?,incidents_new=?,incidents_updated=?,
              ai_calls=?,ai_failures=?,ai_status=?,ai_message=?,lag_sec=?,skipped_lines=?,line_cap_hit=?,message=? WHERE id=?
            """, run.finishedAt(), run.status(), run.segmentsRead(), run.linesRead(), run.candidates(), run.incidentsNew(),
            run.incidentsUpdated(), run.aiCalls(), run.aiFailures(), run.aiStatus(), cut(run.aiMessage(), 255), run.lagSec(),
            run.skippedLines(), run.lineCapHit(), cut(run.message(), 500), run.id());
    }

    public Optional<Run> latestRun() {
        return jdbc.query("SELECT * FROM log_watch_run ORDER BY started_at DESC,id DESC LIMIT 1", this::run).stream().findFirst();
    }

    public List<Run> recentRuns(int limit) {
        return jdbc.query("SELECT * FROM log_watch_run ORDER BY started_at DESC,id DESC LIMIT ?", this::run, limit);
    }

    /** AI 를 마지막으로 부른 실행(연결 상태 표시용). */
    public Optional<Run> latestAiRun() {
        return jdbc.query("SELECT * FROM log_watch_run WHERE ai_calls>0 ORDER BY started_at DESC,id DESC LIMIT 1", this::run).stream().findFirst();
    }

    public int deleteRunsBefore(LocalDateTime startedBefore) {
        return jdbc.update("DELETE FROM log_watch_run WHERE started_at<?", startedBefore);
    }

    // ------------------------------------------------------------------ 프로젝트 규칙

    public record ProjectRule(long projectId, String includePatterns, String excludePatterns, String updatedBy, LocalDateTime updatedAt) { }

    public List<ProjectRule> rules() {
        return jdbc.query("SELECT project_id,include_patterns,exclude_patterns,updated_by,updated_at FROM log_watch_project_rule ORDER BY project_id",
            (r, n) -> new ProjectRule(r.getLong(1), r.getString(2), r.getString(3), r.getString(4), r.getObject(5, LocalDateTime.class)));
    }

    public Optional<ProjectRule> rule(long projectId) {
        return rules().stream().filter(rule -> rule.projectId() == projectId).findFirst();
    }

    public void saveRule(long projectId, String include, String exclude, String by, LocalDateTime now) {
        if (include.isBlank() && exclude.isBlank()) {
            jdbc.update("DELETE FROM log_watch_project_rule WHERE project_id=?", projectId);
            return;
        }
        int updated = jdbc.update("UPDATE log_watch_project_rule SET include_patterns=?,exclude_patterns=?,updated_by=?,updated_at=? WHERE project_id=?",
            include, exclude, by, now, projectId);
        if (updated == 0) jdbc.update("INSERT INTO log_watch_project_rule(project_id,include_patterns,exclude_patterns,updated_by,updated_at) VALUES(?,?,?,?,?)",
            projectId, include, exclude, by, now);
    }

    /** 프롬프트·화면용 프로젝트 이름. 없으면 null. */
    public String projectName(long projectId) {
        try {
            return jdbc.query("SELECT name FROM project WHERE id=?", (r, n) -> r.getString(1), projectId).stream().findFirst().orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ 행 변환

    private static String cut(String value, int max) { return value == null || value.length() <= max ? value : value.substring(0, max); }

    private static LogSegment segment(ResultSet r) throws SQLException {
        return new LogSegment(r.getLong("id"), r.getLong("server_id"), r.getString("server_name"), r.getString("source"),
            nullableLong(r, "project_id"), nullableLong(r, "component_id"), r.getString("environment"),
            r.getString("container_name"), r.getObject("hour_start", LocalDateTime.class), r.getInt("seq"), r.getString("rel_path"),
            r.getObject("first_ts", LocalDateTime.class), r.getObject("last_ts", LocalDateTime.class), r.getLong("line_count"),
            r.getLong("raw_bytes"), r.getLong("committed_length"), r.getBoolean("sealed"), r.getString("sha256"),
            r.getString("prev_sha256"), r.getString("state"), r.getObject("created_at", LocalDateTime.class),
            r.getObject("sealed_at", LocalDateTime.class));
    }

    private LogWatchIncident incident(ResultSet r, int n) throws SQLException {
        return new LogWatchIncident(r.getLong("id"), r.getString("signature"), nullableLong(r, "project_id"), r.getString("environment"),
            r.getString("source"), r.getString("exception_class"), r.getString("normalized_text"), r.getString("server_ids"),
            r.getString("server_names"), r.getString("container_names"), nullableLong(r, "last_server_id"),
            r.getObject("first_seen_at", LocalDateTime.class), r.getObject("last_seen_at", LocalDateTime.class),
            r.getLong("occurrence_count"), r.getInt("last_cycle_count"), r.getString("excerpt"), r.getString("search_hint"),
            r.getString("verdict"), r.getInt("severity"), r.getString("reason"), r.getString("action_items"),
            r.getString("judge_source"), r.getString("judge_note"), r.getString("model_name"),
            r.getObject("judged_at", LocalDateTime.class), r.getBoolean("ai_pending"), r.getString("status"),
            r.getString("acked_by"), r.getObject("acked_at", LocalDateTime.class), r.getString("resolved_by"),
            r.getObject("resolved_at", LocalDateTime.class), r.getInt("reopened_count"), r.getObject("notified_at", LocalDateTime.class),
            r.getObject("created_at", LocalDateTime.class), r.getObject("updated_at", LocalDateTime.class));
    }

    private Run run(ResultSet r, int n) throws SQLException {
        return new Run(r.getLong("id"), r.getString("instance_id"), r.getObject("started_at", LocalDateTime.class),
            r.getObject("finished_at", LocalDateTime.class), r.getString("status"), r.getInt("segments_read"), r.getLong("lines_read"),
            r.getInt("candidates"), r.getInt("incidents_new"), r.getInt("incidents_updated"), r.getInt("ai_calls"),
            r.getInt("ai_failures"), r.getString("ai_status"), r.getString("ai_message"), r.getLong("lag_sec"),
            r.getLong("skipped_lines"), r.getBoolean("line_cap_hit"), r.getString("message"));
    }

    private static Long nullableLong(ResultSet r, String column) throws SQLException {
        long value = r.getLong(column);
        return r.wasNull() ? null : value;
    }
}
