package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.NginxChangeRequest;
import com.portfolio.deployops.domain.NginxPolicyType;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerGroup;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.repository.DeployComponentRepository;
import com.portfolio.deployops.repository.NginxChangeRequestRepository;
import com.portfolio.deployops.repository.ProjectRepository;
import com.portfolio.deployops.repository.ServerRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class WebContainerPortGuardTest {
    private final ProjectRepository projects = mock(ProjectRepository.class);
    private final DeployComponentRepository components = mock(DeployComponentRepository.class);
    private final ServerRepository servers = mock(ServerRepository.class);
    private final NginxChangeRequestRepository policies = mock(NginxChangeRequestRepository.class);
    private final WebContainerPortGuard guard = new WebContainerPortGuard(projects, components, servers, policies);
    private final ServerGroup group = ServerGroup.builder().id(3L).build();
    private final Server web = Server.builder().id(8L).name("web1").serverType(ServerType.WEB).serverGroup(group).build();
    private final Project portal = Project.builder().id(5L).name("포털").active(true).build();
    private final Project admin = Project.builder().id(6L).name("관리").active(true).build();

    @BeforeEach
    void prepare() {
        when(projects.findAll()).thenReturn(List.of(portal, admin));
        when(projects.findServerGroupsByProjectId(5L)).thenReturn(List.of(group));
        when(projects.findServerGroupsByProjectId(6L)).thenReturn(List.of(group));
        when(servers.findByServerGroupId(3L)).thenReturn(List.of(web));
        when(components.findActiveByProjectId(5L)).thenReturn(List.of(webContainer(21L, "18080:8080")));
        when(components.findActiveByProjectId(6L)).thenReturn(List.of(webContainer(31L, "18090:8080")));
        when(policies.findCompletedPolicyNames(8L)).thenReturn(List.of("portal", "site"));
        when(policies.findLatestCompletedId(8L, "portal")).thenReturn(101L);
        when(policies.findLatestCompletedId(8L, "site")).thenReturn(102L);
        when(policies.findById(101L)).thenReturn(Optional.of(policy("portal", 443, 18080, 5L)));
        when(policies.findById(102L)).thenReturn(Optional.of(policy("site", 80, 8080, null)));
    }

    private static DeployComponent webContainer(Long id, String ports) {
        return DeployComponent.builder().id(id).code("web").role(ServerType.WEB).artifactType(ArtifactType.CONTAINER)
            .containerPorts(ports).active(true).build();
    }

    private static NginxChangeRequest policy(String name, int listen, int upstream, Long webProject) {
        return NginxChangeRequest.builder().policyName(name).policyType(NginxPolicyType.REVERSE_PROXY).listenPort(listen)
            .upstreamHost("127.0.0.1").upstreamPort(upstream).webContainerProjectId(webProject).build();
    }

    @Test
    void unchangedPortsAndAddedPortPass() {
        assertThat(guard.componentProblem(5L, 21L, "18080:8080")).isNull();
        assertThat(guard.componentProblem(5L, 21L, "18080:8080,18081:8080")).isNull();
    }

    @Test
    void droppingThePortOfAnAppliedLocalPolicyIsBlocked() {
        assertThat(guard.componentProblem(5L, 21L, "18081:8080")).contains("portal", "127.0.0.1:18080", "다시 승인");
        assertThat(guard.serverProblem(5L, web, "18081:8080")).contains("502");
    }

    @Test
    void portsOfOtherWebContainersAndNginxListenersAreRejected() {
        assertThat(guard.componentProblem(5L, 21L, "18080:8080,18090:8080")).contains("관리");
        assertThat(guard.componentProblem(5L, 21L, "18080:8080,8443:8080")).isNull();
        when(policies.findById(102L)).thenReturn(Optional.of(policy("site", 18085, 8080, null)));
        assertThat(guard.componentProblem(5L, 21L, "18080:8080,18085:8080")).contains("site", "18085");
        assertThat(guard.serverProblem(6L, web, "18080:8080")).contains("다른 프로젝트");
    }

    @Test
    void legacyLoopbackPolicyWithoutMarkerIsNotTreatedAsAWebContainerBinding() {
        when(policies.findById(101L)).thenReturn(Optional.of(policy("portal", 443, 18080, null)));
        assertThat(guard.serverProblem(5L, web, "18081:8080")).isNull();
    }
}
