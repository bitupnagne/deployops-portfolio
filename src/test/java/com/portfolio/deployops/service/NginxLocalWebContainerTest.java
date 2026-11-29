package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerEnvironment;
import com.portfolio.deployops.domain.ServerGroup;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.NginxPolicyForm;
import com.portfolio.deployops.repository.DeployComponentRepository;
import com.portfolio.deployops.repository.ExecutionGuardRepository;
import com.portfolio.deployops.repository.NginxChangeRequestRepository;
import com.portfolio.deployops.repository.ProjectRepository;
import com.portfolio.deployops.repository.ServerRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NginxLocalWebContainerTest {
    private final ProjectRepository projects = mock(ProjectRepository.class);
    private final DeployComponentRepository components = mock(DeployComponentRepository.class);
    private final NginxChangeRequestRepository requests = mock(NginxChangeRequestRepository.class);
    private final ServerRepository servers = mock(ServerRepository.class);
    private final SshCommandService ssh = mock(SshCommandService.class);
    private final NginxChangeService service = new NginxChangeService(requests, servers, ssh,
        mock(ExecutionGuardRepository.class));
    private final ServerGroup group = ServerGroup.builder().id(3L).environment(ServerEnvironment.TEST).build();
    private final Server server = Server.builder().id(8L).serverType(ServerType.WEB)
        .serverGroup(group).environment(ServerEnvironment.TEST).agentBindingId("binding-web-8").build();
    private final Project project = Project.builder().id(5L).name("포털").active(true).build();
    private final DeployComponent component = DeployComponent.builder().role(ServerType.WEB)
        .artifactType(ArtifactType.CONTAINER).containerPorts("9080:8080,9081:8081").healthCheckPort(9080).build();

    @BeforeEach
    void prepare() {
        service.setWebContainerResolver(new WebContainerNginxResolver(projects, components));
        when(projects.findAll()).thenReturn(List.of(project));
        when(projects.findServerGroupsByProjectId(project.getId())).thenReturn(List.of(group));
        when(components.findActiveByProjectId(project.getId())).thenReturn(List.of(component));
        when(servers.findById(server.getId())).thenReturn(Optional.of(server));
    }

    @Test
    void templateAndRequestUseTheRegisteredHostPortOnLoopback() {
        assertThat(service.webContainerChoices(server)).containsExactly(new WebContainerNginxResolver.Choice(5L, "포털", 9080));
        String config = service.preview(form()).config();
        assertThat(config).contains("proxy_pass http://127.0.0.1:9080;").doesNotContain("127.0.0.1:8080");
        NginxPolicyForm form = form();
        form.setRawConfig(config);
        var request = service.create(form, null, null, 4L);
        assertThat(request.getUpstreamHost()).isEqualTo("127.0.0.1");
        assertThat(request.getUpstreamPort()).isEqualTo(9080);
        assertThat(request.getWebContainerProjectId()).isEqualTo(5L);
        assertThat(WebContainerNginxResolver.isLocalProxy(request)).isTrue();
        assertThat(request.getRawConfig()).isEqualTo(config);
        verifyNoInteractions(ssh);
    }

    @Test
    void editedRawProxyMustRetainTheApprovedLoopbackPort() {
        NginxPolicyForm form = form();
        form.setRawConfig(service.preview(form()).config().replace(":9080;", ":9081;"));
        assertThatThrownBy(() -> service.create(form, null, null, 4L))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("127.0.0.1:9080");
        verifyNoInteractions(requests, ssh);
    }

    @Test
    void missingOrAmbiguousBindingDoesNotOfferAnUpstream() {
        component.setHealthCheckPort(8080);
        assertThat(service.webContainerChoices(server)).isEmpty();
        component.setHealthCheckPort(null);
        assertThat(service.webContainerChoices(server)).isEmpty();
        component.setContainerPorts("10080:8080");
        assertThat(service.webContainerChoices(server)).containsExactly(new WebContainerNginxResolver.Choice(5L, "포털", 10080));
        when(components.findActiveByProjectId(project.getId())).thenReturn(List.of(component,
            DeployComponent.builder().role(ServerType.WEB).artifactType(ArtifactType.CONTAINER).containerPorts("10081:8080").build()));
        assertThatThrownBy(() -> service.preview(form())).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void rejectsUnmappedProjectAndConflictingWASUpstream() {
        NginxPolicyForm withWas = form();
        withWas.setWasVipProjectId(5L);
        withWas.setWasVipGroupId(3L);
        assertThatThrownBy(() -> service.preview(withWas)).isInstanceOf(ResponseStatusException.class);
        when(projects.findServerGroupsByProjectId(project.getId())).thenReturn(List.of(ServerGroup.builder()
            .id(group.getId()).environment(ServerEnvironment.PROD).build()));
        assertThatThrownBy(() -> service.preview(form())).isInstanceOf(ResponseStatusException.class);
        verifyNoInteractions(requests, ssh);
    }

    private NginxPolicyForm form() {
        NginxPolicyForm form = new NginxPolicyForm();
        form.setServerId(server.getId());
        form.setPolicyName("portal");
        form.setServerName("portal.example.test");
        form.setListenPort(80);
        form.setWebContainerProjectId(project.getId());
        return form;
    }
}
