package com.portfolio.deployops.repository;

import com.portfolio.deployops.domain.LogSegment;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

/**
 * log_segment 접근. MyBatis 대신 JdbcTemplate 을 쓴다: 수집 경로가 짧은 고정 SQL 몇 개뿐이고,
 * H2(MySQL 모드) 단위 시험에서 같은 SQL 을 그대로 돌리기 위해서다. 시각은 UTC LocalDateTime 으로 넣고 읽는다.
 */
@Repository
public class LogSegmentRepository {
    private static final String COLUMNS = "id,server_id,server_name,source,project_id,component_id,environment,container_name,"
        + "hour_start,seq,rel_path,first_ts,last_ts,line_count,raw_bytes,committed_length,sealed,sha256,prev_sha256,state,created_at,sealed_at";
    private final JdbcTemplate jdbc;

    public LogSegmentRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** 같은 키(서버·소스·컨테이너·시간대)의 가장 큰 seq 행. */
    public Optional<LogSegment> findLatest(long serverId, String source, String containerName, LocalDateTime hourStart) {
        List<LogSegment> rows = containerName == null
            ? jdbc.query("SELECT " + COLUMNS + " FROM log_segment WHERE server_id=? AND source=? AND container_name IS NULL AND hour_start=? ORDER BY seq DESC LIMIT 1",
                this::row, serverId, source, hourStart)
            : jdbc.query("SELECT " + COLUMNS + " FROM log_segment WHERE server_id=? AND source=? AND container_name=? AND hour_start=? ORDER BY seq DESC LIMIT 1",
                this::row, serverId, source, containerName, hourStart);
        return rows.stream().findFirst();
    }

    /** 같은 키·같은 label(프로젝트·배포 단위·환경)의 덧붙일 수 있는(미봉인·OK) 세그먼트 중 seq 가 가장 큰 것. */
    public Optional<LogSegment> findOpenMatching(long serverId, String source, String containerName, LocalDateTime hourStart,
                                                 Long projectId, Long componentId, String environment) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM log_segment WHERE server_id=? AND source=? AND hour_start=? AND sealed=0 AND state='OK'");
        List<Object> args = new ArrayList<>(List.of(serverId, source, hourStart));
        nullSafe(sql, args, "container_name", containerName);
        nullSafe(sql, args, "project_id", projectId);
        nullSafe(sql, args, "component_id", componentId);
        nullSafe(sql, args, "environment", environment);
        sql.append(" ORDER BY seq DESC LIMIT 1");
        return jdbc.query(sql.toString(), this::row, args.toArray()).stream().findFirst();
    }

    private static void nullSafe(StringBuilder sql, List<Object> args, String column, Object value) {
        if (value == null) sql.append(" AND ").append(column).append(" IS NULL");
        else { sql.append(" AND ").append(column).append("=?"); args.add(value); }
    }

    public Optional<LogSegment> findById(long id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM log_segment WHERE id=?", this::row, id).stream().findFirst();
    }

    public Optional<LogSegment> findByPath(String relPath) {
        return jdbc.query("SELECT " + COLUMNS + " FROM log_segment WHERE rel_path=?", this::row, relPath).stream().findFirst();
    }

    /** 같은 키의 바로 앞 봉인 세그먼트(선택적 해시 체인용). */
    public Optional<LogSegment> findPreviousSealed(LogSegment segment) {
        List<LogSegment> rows = segment.containerName() == null
            ? jdbc.query("SELECT " + COLUMNS + " FROM log_segment WHERE server_id=? AND source=? AND container_name IS NULL AND sealed=1 AND (hour_start<? OR (hour_start=? AND seq<?)) ORDER BY hour_start DESC,seq DESC LIMIT 1",
                this::row, segment.serverId(), segment.source(), segment.hourStart(), segment.hourStart(), segment.seq())
            : jdbc.query("SELECT " + COLUMNS + " FROM log_segment WHERE server_id=? AND source=? AND container_name=? AND sealed=1 AND (hour_start<? OR (hour_start=? AND seq<?)) ORDER BY hour_start DESC,seq DESC LIMIT 1",
                this::row, segment.serverId(), segment.source(), segment.containerName(), segment.hourStart(), segment.hourStart(), segment.seq());
        return rows.stream().findFirst();
    }

    public long insert(LogSegment s) {
        GeneratedKeyHolder keys = new GeneratedKeyHolder();
        jdbc.update(connection -> {
            var ps = connection.prepareStatement("""
                INSERT INTO log_segment(server_id,server_name,source,project_id,component_id,environment,container_name,hour_start,seq,
                  rel_path,first_ts,last_ts,line_count,raw_bytes,committed_length,sealed,state,created_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,0,'OK',?)
                """, Statement.RETURN_GENERATED_KEYS);
            int i = 1;
            ps.setLong(i++, s.serverId()); ps.setString(i++, s.serverName()); ps.setString(i++, s.source());
            ps.setObject(i++, s.projectId()); ps.setObject(i++, s.componentId()); ps.setString(i++, s.environment());
            ps.setString(i++, s.containerName()); ps.setObject(i++, s.hourStart()); ps.setInt(i++, s.seq());
            ps.setString(i++, s.relPath()); ps.setObject(i++, s.firstTs()); ps.setObject(i++, s.lastTs());
            ps.setLong(i++, s.lineCount()); ps.setLong(i++, s.rawBytes()); ps.setLong(i++, s.committedLength());
            ps.setObject(i, s.createdAt());
            return ps;
        }, keys);
        Number key = keys.getKeyList().isEmpty() ? null : (Number) keys.getKeyList().getFirst().values().iterator().next();
        if (key == null) throw new IllegalStateException("log_segment id 를 받지 못했습니다.");
        return key.longValue();
    }

    /** 미봉인 행만, 직전 커밋 길이가 같을 때만 갱신한다(동시 변경 방어). */
    public int updateAfterAppend(long id, long expectedCommitted, long newCommitted, LocalDateTime firstTs, LocalDateTime lastTs,
                                 long addLines, long addBytes) {
        return jdbc.update("""
            UPDATE log_segment SET committed_length=?,
              first_ts=CASE WHEN first_ts>? THEN ? ELSE first_ts END,
              last_ts=CASE WHEN last_ts<? THEN ? ELSE last_ts END,
              line_count=line_count+?, raw_bytes=raw_bytes+?
            WHERE id=? AND committed_length=? AND sealed=0 AND state='OK'
            """, newCommitted, firstTs, firstTs, lastTs, lastTs, addLines, addBytes, id, expectedCommitted);
    }

    public int markSealed(long id, long committed, String sha256, String prevSha256, LocalDateTime sealedAt) {
        return jdbc.update("UPDATE log_segment SET sealed=1,sha256=?,prev_sha256=?,sealed_at=? WHERE id=? AND sealed=0 AND committed_length=?",
            sha256, prevSha256, sealedAt, id, committed);
    }

    public int setState(long id, String state) { return jdbc.update("UPDATE log_segment SET state=? WHERE id=?", state, id); }

    public List<LogSegment> findUnsealedBefore(LocalDateTime hourStartBefore, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM log_segment WHERE sealed=0 AND state='OK' AND hour_start<? ORDER BY hour_start,id LIMIT ?",
            this::row, hourStartBefore, limit);
    }

    /** 보존 기간이 지난 행: 봉인됐거나 OK 가 아닌(파일 없음·손상) 것. */
    public List<LogSegment> findExpired(LocalDateTime hourStartBefore, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM log_segment WHERE hour_start<? AND (sealed=1 OR state<>'OK') ORDER BY hour_start,id LIMIT ?",
            this::row, hourStartBefore, limit);
    }

    public int delete(long id) { return jdbc.update("DELETE FROM log_segment WHERE id=?", id); }

    public List<LogSegment> page(long afterId, int limit) {
        return jdbc.query("SELECT " + COLUMNS + " FROM log_segment WHERE id>? ORDER BY id LIMIT ?", this::row, afterId, limit);
    }

    /** 디렉터리(접두어) 아래에 DB 가 아는 파일 경로. 고아 파일 판정용. */
    public List<String> pathsUnder(String prefix) {
        String escaped = prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        return jdbc.queryForList("SELECT rel_path FROM log_segment WHERE rel_path LIKE ?", String.class, escaped + "%");
    }

    public record Filter(Collection<Long> serverIds, String source, String containerName, Long projectId,
                         LocalDateTime from, LocalDateTime to, String environment) { }

    /** 검색·다운로드 대상. 시간 범위와 겹치는 세그먼트를 시간 순으로. */
    public List<LogSegment> search(Filter f, int limit) {
        // 읽을 수 있는(OK) 세그먼트만. 손상·누락은 countUnreadable 로 따로 세어 화면에 알린다.
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM log_segment WHERE state='OK' AND last_ts>=? AND first_ts<=?");
        List<Object> args = new ArrayList<>(List.of(f.from(), f.to()));
        if (!appendFilter(sql, args, f)) return List.of();
        sql.append(" ORDER BY hour_start,first_ts,id LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), this::row, args.toArray());
    }

    /** 범위 안의 손상(DAMAGED)·누락(MISSING) 세그먼트 수. */
    public int countUnreadable(Filter f) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM log_segment WHERE state<>'OK' AND last_ts>=? AND first_ts<=?");
        List<Object> args = new ArrayList<>(List.of(f.from(), f.to()));
        if (!appendFilter(sql, args, f)) return 0;
        Integer n = jdbc.queryForObject(sql.toString(), Integer.class, args.toArray());
        return n == null ? 0 : n;
    }

    private static boolean appendFilter(StringBuilder sql, List<Object> args, Filter f) {
        if (f.serverIds() != null) {
            if (f.serverIds().isEmpty()) return false;
            sql.append(" AND server_id IN (").append(String.join(",", f.serverIds().stream().map(x -> "?").toList())).append(')');
            args.addAll(f.serverIds());
        }
        if (f.source() != null) { sql.append(" AND source=?"); args.add(f.source()); }
        if (f.containerName() != null) { sql.append(" AND container_name=?"); args.add(f.containerName()); }
        if (f.projectId() != null) { sql.append(" AND project_id=?"); args.add(f.projectId()); }
        if (f.environment() != null) { sql.append(" AND environment=?"); args.add(f.environment()); }
        return true;
    }

    /** 실시간 tail 대체: 링버퍼가 비었을 때(재기동 직후) 가장 최근 세그먼트. */
    public List<LogSegment> latest(long serverId, String source, Long projectId, String containerName, int limit) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM log_segment WHERE server_id=? AND source=? AND state='OK'");
        List<Object> args = new ArrayList<>(List.of(serverId, source));
        if (projectId != null) { sql.append(" AND project_id=?"); args.add(projectId); }
        if (containerName != null) { sql.append(" AND container_name=?"); args.add(containerName); }
        sql.append(" ORDER BY last_ts DESC,id DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), this::row, args.toArray());
    }

    public record Usage(long segments, long bytes, LocalDateTime oldest) { }

    public Usage usage() {
        return jdbc.queryForObject("SELECT COUNT(*) AS n, COALESCE(SUM(committed_length),0) AS b, MIN(hour_start) AS o FROM log_segment",
            (r, i) -> new Usage(r.getLong("n"), r.getLong("b"), r.getObject("o", LocalDateTime.class)));
    }

    /** 검색 필터용 컨테이너 이름 목록. */
    public List<String> containerNames(Collection<Long> serverIds, Long projectId, LocalDateTime since) {
        if (serverIds != null && serverIds.isEmpty()) return List.of();
        StringBuilder sql = new StringBuilder("SELECT DISTINCT container_name FROM log_segment WHERE source='CONTAINER' AND container_name IS NOT NULL AND last_ts>=?");
        List<Object> args = new ArrayList<>(List.of(since));
        if (serverIds != null) {
            sql.append(" AND server_id IN (").append(String.join(",", serverIds.stream().map(x -> "?").toList())).append(')');
            args.addAll(serverIds);
        }
        if (projectId != null) { sql.append(" AND project_id=?"); args.add(projectId); }
        sql.append(" ORDER BY container_name LIMIT 200");
        return jdbc.queryForList(sql.toString(), String.class, args.toArray());
    }

    private LogSegment row(ResultSet r, int n) throws SQLException {
        return new LogSegment(r.getLong("id"), r.getLong("server_id"), r.getString("server_name"), r.getString("source"),
            nullableLong(r, "project_id"), nullableLong(r, "component_id"), r.getString("environment"),
            r.getString("container_name"), r.getObject("hour_start", LocalDateTime.class), r.getInt("seq"), r.getString("rel_path"),
            r.getObject("first_ts", LocalDateTime.class), r.getObject("last_ts", LocalDateTime.class), r.getLong("line_count"),
            r.getLong("raw_bytes"), r.getLong("committed_length"), r.getBoolean("sealed"), r.getString("sha256"),
            r.getString("prev_sha256"), r.getString("state"), r.getObject("created_at", LocalDateTime.class),
            r.getObject("sealed_at", LocalDateTime.class));
    }

    private static Long nullableLong(ResultSet r, String column) throws SQLException {
        long value = r.getLong(column);
        return r.wasNull() ? null : value;
    }
}
