package com.portfolio.deployops.repository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** log_gap: 에이전트가 알린 수집 공백(LOCAL_ROTATED 등). 시각은 UTC. */
@Repository
public class LogGapRepository {
    public record Gap(long id, long serverId, String stream, LocalDateTime fromTs, LocalDateTime toTs, String reason, LocalDateTime detectedAt) { }
    private final JdbcTemplate jdbc;

    public LogGapRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public void insert(long serverId, String stream, LocalDateTime from, LocalDateTime to, String reason, LocalDateTime detectedAt) {
        jdbc.update("INSERT INTO log_gap(server_id,stream,from_ts,to_ts,reason,detected_at) VALUES(?,?,?,?,?,?)",
            serverId, stream, from, to, reason, detectedAt);
    }

    public List<Gap> overlapping(Collection<Long> serverIds, Collection<String> streams, LocalDateTime from, LocalDateTime to, int limit) {
        if (serverIds != null && serverIds.isEmpty()) return List.of();
        StringBuilder sql = new StringBuilder("SELECT id,server_id,stream,from_ts,to_ts,reason,detected_at FROM log_gap WHERE to_ts>=? AND from_ts<=?");
        List<Object> args = new ArrayList<>(List.of(from, to));
        if (serverIds != null) {
            sql.append(" AND server_id IN (").append(String.join(",", serverIds.stream().map(x -> "?").toList())).append(')');
            args.addAll(serverIds);
        }
        if (streams != null && !streams.isEmpty()) {
            sql.append(" AND stream IN (").append(String.join(",", streams.stream().map(x -> "?").toList())).append(')');
            args.addAll(streams);
        }
        sql.append(" ORDER BY from_ts LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (r, n) -> new Gap(r.getLong(1), r.getLong(2), r.getString(3), r.getObject(4, LocalDateTime.class),
            r.getObject(5, LocalDateTime.class), r.getString(6), r.getObject(7, LocalDateTime.class)), args.toArray());
    }

    public int deleteBefore(LocalDateTime cutoff) { return jdbc.update("DELETE FROM log_gap WHERE to_ts<?", cutoff); }
}
