package com.portfolio.deployops.repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** log_stream: (서버, 스트림)마다 수락한 마지막 커서. CAS 로만 바꾼다. 시각은 UTC. */
@Repository
public class LogStreamRepository {
    public record StreamRow(long serverId, String stream, String cursor, LocalDateTime lastEntryTs, LocalDateTime lastBatchAt) { }
    private static final String COLUMNS = "server_id,stream,cursor_value,last_entry_ts,last_batch_at";
    private final JdbcTemplate jdbc;

    public LogStreamRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Optional<StreamRow> find(long serverId, String stream) {
        return jdbc.query("SELECT " + COLUMNS + " FROM log_stream WHERE server_id=? AND stream=?",
            (r, n) -> new StreamRow(r.getLong(1), r.getString(2), r.getString(3), r.getObject(4, LocalDateTime.class), r.getObject(5, LocalDateTime.class)),
            serverId, stream).stream().findFirst();
    }

    public List<StreamRow> findByServer(long serverId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM log_stream WHERE server_id=? ORDER BY stream",
            (r, n) -> new StreamRow(r.getLong(1), r.getString(2), r.getString(3), r.getObject(4, LocalDateTime.class), r.getObject(5, LocalDateTime.class)),
            serverId);
    }

    /**
     * previous 와 같을 때만 next 로 바꾼다. 행이 없고 previous 가 null 이면 새로 만든다.
     * @return 바뀌었으면 true
     */
    public boolean compareAndSet(long serverId, String stream, String previous, String next, LocalDateTime lastEntryTs, LocalDateTime now) {
        int rows = previous == null
            ? jdbc.update("UPDATE log_stream SET cursor_value=?,last_entry_ts=COALESCE(?,last_entry_ts),last_batch_at=?,updated_at=? WHERE server_id=? AND stream=? AND cursor_value IS NULL",
                next, lastEntryTs, now, now, serverId, stream)
            : jdbc.update("UPDATE log_stream SET cursor_value=?,last_entry_ts=COALESCE(?,last_entry_ts),last_batch_at=?,updated_at=? WHERE server_id=? AND stream=? AND cursor_value=?",
                next, lastEntryTs, now, now, serverId, stream, previous);
        if (rows == 1) return true;
        if (previous != null || find(serverId, stream).isPresent()) return false;
        try {
            return jdbc.update("INSERT INTO log_stream(server_id,stream,cursor_value,last_entry_ts,last_batch_at,updated_at) VALUES(?,?,?,?,?,?)",
                serverId, stream, next, lastEntryTs, now, now) == 1;
        } catch (DuplicateKeyException raced) {
            return false;
        }
    }
}
