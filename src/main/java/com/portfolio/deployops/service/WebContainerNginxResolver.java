package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.ContainerPortBindings;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.NginxChangeRequest;
import com.portfolio.deployops.domain.NginxPolicyType;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.NginxPolicyForm;
import com.portfolio.deployops.repository.DeployComponentRepository;
import com.portfolio.deployops.repository.ProjectRepository;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class WebContainerNginxResolver {
    static final String LOOPBACK_HOST = "127.0.0.1";

    private final ProjectRepository projects;
    private final DeployComponentRepository components;

    public record Choice(Long projectId, String projectName, int port) { }

    public List<Choice> choices(Server web) {
        if (web == null || web.getServerType() != ServerType.WEB || web.getServerGroup() == null
            || web.getEnvironment() == null) return List.of();
        return projects.findAll().stream().flatMap(project -> choice(project, web).stream()).toList();
    }

    private Optional<Choice> choice(Project project, Server web) {
        if (!project.isActive() || projects.findServerGroupsByProjectId(project.getId()).stream().noneMatch(group ->
            Objects.equals(group.getId(), web.getServerGroup().getId()) && group.getEnvironment() == web.getEnvironment())) {
            return Optional.empty();
        }
        List<DeployComponent> webComponents = components.findActiveByProjectId(project.getId()).stream()
            .filter(component -> component.isActive() && component.getRole() == ServerType.WEB).toList();
        if (webComponents.size() != 1 || webComponents.getFirst().getArtifactType() != ArtifactType.CONTAINER)
            return Optional.empty();
        return httpPort(webComponents.getFirst()).map(port -> new Choice(project.getId(), project.getName(), port));
    }

    private Optional<Integer> httpPort(DeployComponent component) {
        List<Integer> ports;
        try {
            ports = ContainerPortBindings.bindings(component.getContainerPorts()).stream()
                .map(binding -> Integer.valueOf(binding.substring(0, binding.indexOf(':')))).toList();
        } catch (IllegalArgumentException invalidBinding) {
            return Optional.empty();
        }
        Integer configured = component.getHealthCheckPort();
        if (configured != null) return ports.contains(configured) ? Optional.of(configured) : Optional.empty();
        return ports.size() == 1 ? Optional.of(ports.getFirst()) : Optional.empty();
    }

    public void resolve(NginxPolicyForm form, Server web) {
        if (!NginxPolicyType.REVERSE_PROXY.name().equals(form.getPolicyType()) || form.isApiProxyEnabled())
            throw bad("WEB 컨테이너는 리버스 프록시에서 선택하세요.");
        if (form.getWasVipProjectId() != null || form.getWasVipGroupId() != null || form.isUpstreamListPresent()
            || (form.getUpstreams() != null && !form.getUpstreams().isEmpty()) || form.isSecondaryUpstreamEnabled()
            || form.getSecondaryUpstreamHost() != null || form.getSecondaryUpstreamPort() != null
            || form.getUpstreamHost() != null || form.getApiUpstreamHost() != null
            || form.isLegacyUpstreamPortPresent() || form.isLegacyApiUpstreamPortPresent()) {
            throw bad("WEB 컨테이너는 WAS 목록, VIP 또는 직접 주소와 함께 지정할 수 없습니다.");
        }
        Choice choice = choices(web).stream().filter(value -> value.projectId().equals(form.getWebContainerProjectId()))
            .findFirst().orElseThrow(() -> bad("이 서버와 연결된 프로젝트의 WEB 컨테이너 및 게시 포트를 확인하세요."));
        form.setUpstreamHost(LOOPBACK_HOST);
        form.setUpstreamPort(choice.port());
    }

    static boolean isLocalProxy(NginxChangeRequest policy) {
        return policy.getWebContainerProjectId() != null
            && policy.getPolicyType() == NginxPolicyType.REVERSE_PROXY && LOOPBACK_HOST.equals(policy.getUpstreamHost())
            && !policy.hasSecondaryUpstream() && (policy.getUpstreamSnapshots() == null || policy.getUpstreamSnapshots().isEmpty());
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
