package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerControlMode;
import com.portfolio.deployops.domain.ServerEnvironment;
import com.portfolio.deployops.domain.ServerGroup;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.repository.ServerRepository;
import java.lang.reflect.RecordComponent;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ServerStatusBoardServiceTest {
    private final ServerRepository servers = mock(ServerRepository.class);
    private final AgentQueueService agents = mock(AgentQueueService.class);
    private final ServerStatusBoardService board = new ServerStatusBoardService(servers, agents);

    @Test
    void reportsOnlyWebAndWasWithLatestAgentSnapshotAndNoRegistrationSecrets() {
        var group = ServerGroup.builder().id(1L).name("PRD-WEB").build();
        Server web = Server.builder().id(3L).name("prdweb1").serverType(ServerType.WEB).environment(ServerEnvironment.PROD)
            .ipAddress("10.0.0.3").serverGroup(group).controlMode(ServerControlMode.AGENT).agentBindingId("binding").build();
        Server legacy = Server.builder().id(4L).name("devwas").serverType(ServerType.WAS).environment(ServerEnvironment.TEST)
            .controlMode(ServerControlMode.SSH).build();
        Server gitlab = Server.builder().id(5L).name("git").serverType(ServerType.GITLAB).controlMode(ServerControlMode.AGENT).build();
        when(servers.findAll()).thenReturn(List.of(web, legacy, gitlab));
        LocalDateTime seen = LocalDateTime.now();
        when(agents.status(3L)).thenReturn(Map.of("registrationState", "ACTIVE", "connectionState", "CONNECTED",
            "lastSeenAt", seen, "version", "1.17.0", "readiness", Map.of("ready", true), "machineId", "secret-machine",
            "agentBindingId", "binding"));
        var snapshot = new AgentProtocol.RuntimeSnapshot(true, true, true, false, List.of(), List.of(), List.of(), true);
        when(agents.runtime(3L)).thenReturn(new AgentQueueService.RuntimeStatus(seen, false, snapshot));

        board.setServerZone(java.time.ZoneOffset.UTC);
        var rows = board.board();

        assertThat(rows).extracting(ServerStatusBoardService.Row::serverId).containsExactly(3L, 4L);
        var row = rows.getFirst();
        assertThat(row.groupName()).isEqualTo("PRD-WEB");
        assertThat(row.connectionState()).isEqualTo("CONNECTED");
        assertThat(row.ready()).isTrue();
        assertThat(row.snapshot()).isSameAs(snapshot);
        // r18 V06: 서버(JVM) 시간대가 UTC 여도 화면 값은 한국 시각(KST, +9시간)이다. 로그 조회 화면과 같은 규칙.
        assertThat(row.lastSeenAt()).isEqualTo(seen.plusHours(9));
        assertThat(row.observedAt()).isEqualTo(seen.plusHours(9));
        assertThat(ServerStatusBoardService.toKst(LocalDateTime.of(2026, 11, 23, 12, 37, 13), java.time.ZoneOffset.UTC))
            .isEqualTo(LocalDateTime.of(2026, 11, 23, 21, 37, 13));
        assertThat(ServerStatusBoardService.toKst(LocalDateTime.of(2026, 11, 23, 21, 37, 13), ServerStatusBoardService.KST))
            .isEqualTo(LocalDateTime.of(2026, 11, 23, 21, 37, 13));
        assertThat(ServerStatusBoardService.toKst(null, java.time.ZoneOffset.UTC)).isNull();
        // r19 버전 짝: 1.17.0 >= 최소 1.1.0 이면 갱신 필요 아님, SSH 서버는 판단하지 않음(null)
        assertThat(row.agentUpdateRequired()).isFalse();
        assertThat(row.minAgentVersion()).isEqualTo(AgentProtocol.MIN_AGENT_VERSION);
        assertThat(rows.get(1).agentUpdateRequired()).isNull();
        assertThat(rows.get(1).registrationState()).isEqualTo("SSH");
        assertThat(rows.get(1).snapshot()).isNull();
        verify(agents, never()).status(4L);
        assertThat(Arrays.stream(ServerStatusBoardService.Row.class.getRecordComponents()).map(RecordComponent::getName))
            .doesNotContain("machineId", "agentBindingId", "credentialHash");
    }

    @Test
    void anAgentOlderThanTheMinimumVersionNeedsAnUpdateAndUnknownVersionsAreNotJudged() {
        assertThat(AgentProtocol.agentUpdateRequired("1.0.0")).isTrue();
        assertThat(AgentProtocol.agentUpdateRequired("1.0.9")).isTrue();
        assertThat(AgentProtocol.agentUpdateRequired("1.1")).isFalse();
        assertThat(AgentProtocol.agentUpdateRequired("1.1.0")).isFalse();
        assertThat(AgentProtocol.agentUpdateRequired("1.2.0")).isFalse();
        assertThat(AgentProtocol.agentUpdateRequired("1.10.0")).isFalse();
        assertThat(AgentProtocol.agentUpdateRequired(null)).isNull();
        assertThat(AgentProtocol.agentUpdateRequired("1.2.0-rc1")).isNull();
        assertThat(AgentProtocol.agentUpdateRequired("")).isNull();

        Server was = Server.builder().id(9L).name("oldwas").serverType(ServerType.WAS).environment(ServerEnvironment.TEST)
            .controlMode(ServerControlMode.AGENT).agentBindingId("binding").build();
        when(servers.findAll()).thenReturn(List.of(was));
        when(agents.status(9L)).thenReturn(Map.of("registrationState", "ACTIVE", "connectionState", "CONNECTED",
            "lastSeenAt", LocalDateTime.now(), "version", "1.0.0", "readiness", Map.of("ready", true)));
        when(agents.runtime(9L)).thenReturn(new AgentQueueService.RuntimeStatus(null, true, null));
        var row = board.board().getFirst();
        assertThat(row.agentUpdateRequired()).isTrue();
        assertThat(row.agentVersion()).isEqualTo("1.0.0");
    }
}
