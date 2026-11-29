package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerGroup;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.repository.DeployComponentRepository;
import com.portfolio.deployops.repository.ProjectRepository;
import com.portfolio.deployops.repository.ServerRepository;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * r18 WP6: 프로젝트 등록·편집 화면의 메모리 합계 경고(차단하지 않음).
 *
 * <p>서버마다 ① 호스트 메모리(에이전트 snapshot hostMemoryMiB, r17 에이전트면 알 수 없음) ② 그 서버를 대상으로 하는
 * 기존 활성 프로젝트·배포 단위의 유효 메모리 합(배포 단위 > 프로젝트 > 시스템 기본) ③ 실측 컨테이너 상한 합(docker stats)
 * 을 돌려주고, ② + 새 값이 호스트 메모리의 90% 를 넘으면 warning=true.
 */
@Service
public class ProjectMemoryCapacityService {
    static final double WARNING_RATIO = 0.9;
    private static final Pattern MEMORY_LIMIT = Pattern.compile("/\\s*([0-9.]+)\\s*([KMGTPE]?)(i?)B");
    private final ProjectRepository projects;
    private final ServerRepository servers;
    private final DeployComponentRepository components;
    private final AgentQueueService agents;
    private final SystemSettingService settings;

    public ProjectMemoryCapacityService(ProjectRepository projects, ServerRepository servers, DeployComponentRepository components,
                                        AgentQueueService agents, SystemSettingService settings) {
        this.projects = projects; this.servers = servers; this.components = components; this.agents = agents; this.settings = settings;
    }

    public Map<String, Object> check(List<Long> serverGroupIds, Integer memoryMiB, Long excludeProjectId) {
        long defaultMiB = parseSetting(settings.get(RemoteDeployService.CONTAINER_MEMORY_SETTING, "2g"));
        long newMiB = memoryMiB != null ? memoryMiB : defaultMiB;
        Map<Long, Server> targets = new LinkedHashMap<>();
        List<Long> groupIds = serverGroupIds == null ? List.of() : serverGroupIds;
        if (groupIds.isEmpty() && excludeProjectId != null) // 프로젝트 상세: 그 프로젝트의 현재 배포 대상
            groupIds = projects.findServerGroupsByProjectId(excludeProjectId).stream().map(ServerGroup::getId).toList();
        for (Long groupId : groupIds) {
            for (Server server : servers.findByServerGroupId(groupId)) {
                if (server.getServerType() == ServerType.WAS || server.getServerType() == ServerType.WEB) targets.putIfAbsent(server.getId(), server);
            }
        }
        Map<Long, Long> committed = committedByServer(targets.keySet(), excludeProjectId, defaultMiB);
        List<Map<String, Object>> rows = new ArrayList<>();
        boolean anyWarning = false;
        for (Server server : targets.values()) {
            AgentProtocol.RuntimeSnapshot snapshot = null;
            if (server.isAgentControlled()) {
                try { snapshot = agents.runtime(server.getId()).snapshot(); } catch (RuntimeException ignored) { }
            }
            Long host = snapshot == null ? null : snapshot.hostMemoryMiB();
            long existing = committed.getOrDefault(server.getId(), 0L);
            Long observed = observedLimits(snapshot);
            boolean warning = host != null && host > 0 && existing + newMiB > host * WARNING_RATIO;
            anyWarning |= warning;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("serverId", server.getId());
            row.put("serverName", server.getName());
            row.put("serverType", server.getServerType().name());
            row.put("hostMemoryMiB", host);
            row.put("hostMemoryKnown", host != null);
            row.put("committedMiB", existing);
            row.put("observedLimitMiB", observed);
            row.put("requestedMiB", newMiB);
            row.put("totalMiB", existing + newMiB);
            row.put("warning", warning);
            row.put("message", host == null ? "호스트 메모리 알 수 없음(에이전트 r18 필요)"
                : warning ? "합계 " + (existing + newMiB) + " MiB 가 호스트 메모리 " + host + " MiB 의 90% 를 넘습니다."
                : "여유 있음");
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("defaultMemoryMiB", defaultMiB);
        out.put("requestedMiB", newMiB);
        out.put("warning", anyWarning);
        out.put("servers", rows);
        return out;
    }

    private Map<Long, Long> committedByServer(Set<Long> serverIds, Long excludeProjectId, long defaultMiB) {
        Map<Long, Long> totals = new HashMap<>();
        if (serverIds.isEmpty()) return totals;
        for (Project project : projects.findByActiveTrue()) {
            if (Objects.equals(project.getId(), excludeProjectId)) continue;
            List<DeployComponent> active = components.findByProjectId(project.getId()).stream().filter(DeployComponent::isActive).toList();
            Set<Long> seen = new HashSet<>();
            for (ServerGroup group : projects.findServerGroupsByProjectId(project.getId())) {
                for (Server server : servers.findByServerGroupId(group.getId())) {
                    if (!serverIds.contains(server.getId()) || !seen.add(server.getId())) continue;
                    totals.merge(server.getId(), effectiveMiB(project, active, server.getServerType(), defaultMiB), Long::sum);
                }
            }
        }
        return totals;
    }

    /** 서버 역할의 활성 CONTAINER 배포 단위가 있으면 그 값, 없으면 프로젝트 > 시스템 기본(프로젝트 단독 컨테이너). */
    static long effectiveMiB(Project project, List<DeployComponent> active, ServerType role, long defaultMiB) {
        List<DeployComponent> forRole = active.stream().filter(c -> c.getRole() == role).toList();
        if (!active.isEmpty() && forRole.isEmpty()) return 0; // 이 역할에는 배포하지 않는다
        for (DeployComponent component : forRole) {
            if (component.getArtifactType() != com.portfolio.deployops.domain.ArtifactType.CONTAINER) return 0;
            if (component.getContainerMemoryMiB() != null) return component.getContainerMemoryMiB();
        }
        return project.getContainerMemoryMiB() != null ? project.getContainerMemoryMiB() : defaultMiB;
    }

    static Long observedLimits(AgentProtocol.RuntimeSnapshot snapshot) {
        if (snapshot == null || snapshot.containers() == null) return null;
        long total = 0;
        for (var container : snapshot.containers()) {
            if (container.memory() == null || !"running".equals(container.state())) continue;
            Matcher m = MEMORY_LIMIT.matcher(container.memory());
            if (!m.find()) continue;
            double value = Double.parseDouble(m.group(1));
            boolean binary = !m.group(3).isEmpty();
            double factor = switch (m.group(2)) {
                case "K" -> 1.0 / 1024; case "M" -> 1; case "G" -> 1024; case "T" -> 1024 * 1024; case "" -> 1.0 / (1024 * 1024);
                default -> 1024.0 * 1024 * 1024;
            };
            if (!binary && !m.group(2).isEmpty()) factor *= Math.pow(1000.0 / 1024, " KMGTPE".indexOf(m.group(2)));
            total += Math.round(value * factor);
        }
        return total;
    }

    /** docker --memory 형식("2g", "1536m", 단위 없으면 바이트) → MiB. 해석할 수 없으면 2048(실행 시 기본값). 빈 값(상한 없음)은 0. */
    static long parseSetting(String value) {
        if (value == null) return 2048;
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) return 0;
        Matcher m = Pattern.compile("([0-9]+)([bkmg]?)").matcher(v);
        if (!m.matches()) return 2048;
        long n = Long.parseLong(m.group(1));
        return switch (m.group(2)) {
            case "g" -> n * 1024; case "m" -> n; case "k" -> Math.max(1, n / 1024);
            default -> Math.max(1, n / (1024 * 1024));
        };
    }
}
