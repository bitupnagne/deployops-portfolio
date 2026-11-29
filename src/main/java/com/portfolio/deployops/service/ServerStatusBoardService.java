package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.repository.ServerRepository;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * 서버 상태 보드: 에이전트가 바깥으로만 보내 온 최신 실행 상태를 서버별로 모은다.
 *
 * <p>대상 서버에 새로 접속하지 않는다(에이전트 수신 API 없음). 등록 식별자·머신 ID·자격 증명 같은
 * 값은 내보내지 않고, 화면에 필요한 상태만 고정 필드로 돌려준다.
 */
@Service
public class ServerStatusBoardService {
    private final ServerRepository servers;
    private final AgentQueueService agents;
    /** r18 "로그 수집" 열. 없으면(단위 시험) null. */
    private final LogQueryService logs;

    public ServerStatusBoardService(ServerRepository servers, AgentQueueService agents) { this(servers, agents, null); }

    @Autowired
    public ServerStatusBoardService(ServerRepository servers, AgentQueueService agents, LogQueryService logs) {
        this.servers = servers; this.agents = agents; this.logs = logs;
    }

    /** 화면 시각은 로그 조회와 같이 한국 시각(KST)으로 통일한다(r18 V06). 저장 값은 서버 JVM 시간대의 LocalDateTime 이다. */
    public static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private ZoneId serverZone = ZoneId.systemDefault();

    void setServerZone(ZoneId zone) { this.serverZone = zone; }

    /** 서버 JVM 시간대의 시각을 KST 벽시계 시각으로. */
    public static LocalDateTime toKst(LocalDateTime local, ZoneId zone) {
        return com.portfolio.deployops.view.KstTime.toKst(local, zone);
    }

    private static Map<String, Object> unknownTask(Map<?, ?> busy) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("id", busy.get("id"));
        out.put("state", busy.get("state"));
        out.put("settleAllowed", Boolean.TRUE.equals(busy.get("settleAllowed")));
        out.put("settleBlockedReason", busy.get("settleBlockedReason"));
        out.put("request", busy.get("request"));
        return out;
    }

    public record Row(Long serverId, String name, String serverType, String environment, String groupName,
                      String ipAddress, String registrationState, String connectionState, LocalDateTime lastSeenAt,
                      String agentVersion, Boolean ready, LocalDateTime observedAt, boolean stale,
                      AgentProtocol.RuntimeSnapshot snapshot, Map<String, Object> logCollection, Map<String, Object> busyTask,
                      Boolean agentUpdateRequired, String minAgentVersion) {
        /*
         * agentUpdateRequired (r19 버전 짝): 에이전트 버전이 AgentProtocol.MIN_AGENT_VERSION 보다 낮으면 true("에이전트 갱신 필요").
         * 버전을 모르거나(SSH·미등록) 숫자 버전이 아니면 null. 배포를 막지는 않는다.
         */
    }

    public List<Row> board() {
        return servers.findAll().stream()
            .filter(server -> server.getServerType() == ServerType.WEB || server.getServerType() == ServerType.WAS)
            .map(this::row).toList();
    }

    private Row row(Server server) {
        String group = server.getServerGroup() == null ? null : server.getServerGroup().getName();
        String environment = server.getEnvironment() == null ? null : server.getEnvironment().name();
        if (!server.isAgentControlled()) {
            return new Row(server.getId(), server.getName(), server.getServerType().name(), environment, group,
                server.getIpAddress(), "SSH", "SSH", null, null, null, null, true, null, null, null, null, null);
        }
        Map<String, Object> status = agents.status(server.getId());
        Object readiness = status.get("readiness");
        Boolean ready = readiness instanceof Map<?, ?> map && map.get("ready") instanceof Boolean value ? value : null;
        AgentQueueService.RuntimeStatus runtime = agents.runtime(server.getId());
        return new Row(server.getId(), server.getName(), server.getServerType().name(), environment, group,
            server.getIpAddress(), String.valueOf(status.get("registrationState")), String.valueOf(status.get("connectionState")),
            toKst((LocalDateTime) status.get("lastSeenAt"), serverZone), (String) status.get("version"), ready,
            toKst(runtime.observedAt(), serverZone), runtime.stale(), runtime.snapshot(),
            logs == null ? null : logs.collectionStatus(server.getId(), status, runtime.snapshot()),
            // r18 N5: 미확정(UNKNOWN) 작업이 있으면 이 서버로는 배포할 수 없다. 보드에서 바로 알리고 조치로 안내한다.
            status.get("busyTask") instanceof Map<?, ?> busy && "UNKNOWN".equals(busy.get("state")) ? unknownTask(busy) : null,
            AgentProtocol.agentUpdateRequired((String) status.get("version")), AgentProtocol.MIN_AGENT_VERSION);
    }
}
