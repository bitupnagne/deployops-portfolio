package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.repository.DeployComponentRepository;
import com.portfolio.deployops.repository.ProjectRepository;
import com.portfolio.deployops.repository.ServerRepository;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ProjectMemoryCapacityServiceTest {
    final ProjectRepository projects = mock(ProjectRepository.class);
    final ServerRepository servers = mock(ServerRepository.class);
    final DeployComponentRepository components = mock(DeployComponentRepository.class);
    final AgentQueueService agents = mock(AgentQueueService.class);
    final SystemSettingService settings = mock(SystemSettingService.class);
    final ProjectMemoryCapacityService capacity = new ProjectMemoryCapacityService(projects, servers, components, agents, settings);

    @SuppressWarnings("unchecked")
    @Test void warnsAbove90PercentOfHostMemoryAndReportsUnknownForOldAgents() {
        Server known = Server.builder().id(1L).name("was1").serverType(ServerType.WAS).controlMode(ServerControlMode.AGENT).build();
        Server old = Server.builder().id(2L).name("was2").serverType(ServerType.WAS).controlMode(ServerControlMode.AGENT).build();
        ServerGroup group = ServerGroup.builder().id(10L).name("g").build();
        when(servers.findByServerGroupId(10L)).thenReturn(List.of(known, old));
        when(settings.get(eq(RemoteDeployService.CONTAINER_MEMORY_SETTING), any())).thenReturn("2g");
        Project existing = Project.builder().id(5L).name("a").containerMemoryMiB(3000).build();
        Project noComponents = Project.builder().id(6L).name("b").build();
        when(projects.findByActiveTrue()).thenReturn(List.of(existing, noComponents));
        when(projects.findServerGroupsByProjectId(5L)).thenReturn(List.of(group));
        when(projects.findServerGroupsByProjectId(6L)).thenReturn(List.of(group));
        when(components.findByProjectId(5L)).thenReturn(List.of(DeployComponent.builder().role(ServerType.WAS)
            .artifactType(ArtifactType.CONTAINER).containerMemoryMiB(1000).active(true).build()));
        when(components.findByProjectId(6L)).thenReturn(List.of());
        var running = new AgentProtocol.RuntimeContainer(5L, "a", "sha256:" + "a".repeat(64), "running", 0, 1.0, "300MiB / 1000MiB", List.of());
        var snapshot = new AgentProtocol.RuntimeSnapshot(true, null, null, false, List.of(running), null, null, null, null, null, 4096L, null);
        when(agents.runtime(1L)).thenReturn(new AgentQueueService.RuntimeStatus(null, false, snapshot));
        when(agents.runtime(2L)).thenReturn(new AgentQueueService.RuntimeStatus(null, true,
            new AgentProtocol.RuntimeSnapshot(true, null, null, false, List.of(), null, null, null)));

        Map<String, Object> result = capacity.check(List.of(10L), 800, null);

        List<Map<String, Object>> rows = (List<Map<String, Object>>) result.get("servers");
        // 배포 단위 1000 + 프로젝트 b 기본 2048 + 새 값 800 = 3848 > 4096 × 0.9
        assertThat(rows.get(0)).containsEntry("committedMiB", 3048L).containsEntry("totalMiB", 3848L)
            .containsEntry("warning", true).containsEntry("observedLimitMiB", 1000L);
        assertThat(rows.get(1)).containsEntry("hostMemoryKnown", false).containsEntry("warning", false);
        assertThat(rows.get(1).get("message")).asString().contains("알 수 없음");
        assertThat(result.get("warning")).isEqualTo(true);
        assertThat(capacity.check(List.of(10L), 16, null).get("warning")).isEqualTo(false);
    }

    @Test void settingParsesDockerMemorySyntax() {
        assertThat(ProjectMemoryCapacityService.parseSetting("2g")).isEqualTo(2048);
        assertThat(ProjectMemoryCapacityService.parseSetting("1536m")).isEqualTo(1536);
        assertThat(ProjectMemoryCapacityService.parseSetting("")).isZero();
        assertThat(ProjectMemoryCapacityService.parseSetting("nonsense")).isEqualTo(2048);
        assertThat(ProjectMemoryCapacityService.parseSetting("1073741824")).isEqualTo(1024);
    }
}
