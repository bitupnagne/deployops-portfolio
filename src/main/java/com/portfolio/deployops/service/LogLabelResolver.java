package com.portfolio.deployops.service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * r18 review 3: 에이전트가 보낸 프로젝트·배포 단위 label(p/k)을 서버의 실제 배포 대상 관계로 확인한다.
 * 그 서버를 배포 대상(서버 그룹)으로 둔 프로젝트와 그 프로젝트의 배포 단위만 인정한다. 30초 캐시(단일 인스턴스).
 */
@Component
public class LogLabelResolver {
    static final long CACHE_MS = 30_000;
    private final JdbcTemplate jdbc;
    private final Map<Long, Entry> cache = new ConcurrentHashMap<>();

    /** projectId → 그 프로젝트의 배포 단위 id 들. */
    public record Mapping(Map<Long, Set<Long>> components) {
        public boolean project(Long projectId) { return projectId != null && components.containsKey(projectId); }
        public boolean component(Long projectId, Long componentId) {
            return componentId != null && project(projectId) && components.get(projectId).contains(componentId);
        }
    }

    private record Entry(Mapping mapping, long loadedAt) { }

    public LogLabelResolver(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Mapping forServer(long serverId) {
        long now = System.currentTimeMillis();
        Entry entry = cache.get(serverId);
        if (entry != null && now - entry.loadedAt() < CACHE_MS) return entry.mapping();
        List<Long> projects = jdbc.queryForList("""
            SELECT DISTINCT psg.project_id FROM project_server_groups psg
            JOIN server s ON s.server_group_id = psg.server_group_id WHERE s.id = ?
            """, Long.class, serverId);
        Map<Long, Set<Long>> components = new HashMap<>();
        for (Long project : projects) components.put(project, new HashSet<>());
        if (!projects.isEmpty()) {
            String in = String.join(",", projects.stream().map(x -> "?").toList());
            jdbc.query("SELECT id, project_id FROM deploy_component WHERE project_id IN (" + in + ")",
                rs -> { components.get(rs.getLong("project_id")).add(rs.getLong("id")); }, projects.toArray());
        }
        Mapping mapping = new Mapping(Map.copyOf(components));
        cache.put(serverId, new Entry(mapping, now));
        return mapping;
    }

    void clear() { cache.clear(); }
}
