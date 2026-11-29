package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.ContainerPortBindings;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.NginxChangeRequest;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerGroup;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.repository.DeployComponentRepository;
import com.portfolio.deployops.repository.NginxChangeRequestRepository;
import com.portfolio.deployops.repository.ProjectRepository;
import com.portfolio.deployops.repository.ServerRepository;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * WEB 컨테이너 호스트 포트와 같은 WEB 서버의 nginx·다른 WEB 컨테이너 사이의 충돌을 찾는다.
 *
 * <p>배포 단위 저장(API)과 배포 직전 준비 검사가 같은 규칙을 쓴다. 문제가 없으면 null 을 돌려준다.
 */
@Service
@RequiredArgsConstructor
public class WebContainerPortGuard {
    private final ProjectRepository projects;
    private final DeployComponentRepository components;
    private final ServerRepository servers;
    private final NginxChangeRequestRepository policies;

    /** Called when a WEB CONTAINER component is saved with {@code ports} (normalized). */
    public String componentProblem(Long projectId, Long componentId, String ports) {
        if (ports == null) return null;
        Set<Long> groups = new HashSet<>();
        projects.findServerGroupsByProjectId(projectId).forEach(group -> groups.add(group.getId()));
        if (groups.isEmpty()) return null;
        for (Project other : projects.findAll()) {
            if (!other.isActive() || projects.findServerGroupsByProjectId(other.getId()).stream()
                    .map(ServerGroup::getId).noneMatch(groups::contains)) continue;
            for (DeployComponent component : components.findActiveByProjectId(other.getId())) {
                if (!component.isActive() || component.getRole() != ServerType.WEB || component.getArtifactType() != ArtifactType.CONTAINER
                    || Objects.equals(component.getId(), componentId)) continue;
                Integer clash = firstShared(ports, component.getContainerPorts());
                if (clash != null) {
                    return "호스트 포트 " + clash + "는 같은 WEB 서버 그룹의 다른 WEB 컨테이너(" + other.getName() + " / " + component.getCode()
                        + ")가 이미 사용합니다. 다른 호스트 포트를 지정하세요.";
                }
            }
        }
        for (Long group : groups) {
            for (Server web : servers.findByServerGroupId(group)) {
                if (web.getServerType() != ServerType.WEB) continue;
                String problem = serverProblem(projectId, web, ports);
                if (problem != null) return problem;
            }
        }
        return null;
    }

    /** Applied nginx policies on one WEB server versus the component's published host ports. */
    public String serverProblem(Long projectId, Server web, String ports) {
        if (web == null || web.getId() == null) return null;
        for (NginxChangeRequest policy : applied(web)) {
            if (ContainerPortBindings.containsHostPort(ports, policy.getListenPort())) {
                return "WEB " + web.getName() + "의 nginx 정책 '" + policy.getPolicyName() + "'이 포트 " + policy.getListenPort()
                    + "에서 대기합니다. WEB 컨테이너 호스트 포트와 겹치지 않게 지정하세요.";
            }
            if (!WebContainerNginxResolver.isLocalProxy(policy)) continue;
            boolean owned = Objects.equals(policy.getWebContainerProjectId(), projectId);
            boolean bound = ContainerPortBindings.containsHostPort(ports, policy.getUpstreamPort());
            if (owned && !bound) {
                return "WEB " + web.getName() + "의 nginx 정책 '" + policy.getPolicyName() + "'은 127.0.0.1:" + policy.getUpstreamPort()
                    + "로 연결하지만 이 포트가 게시 포트에 없습니다(502 발생). 기존 포트를 유지한 채 새 포트를 추가하고, "
                    + "nginx 정책을 새 포트로 다시 승인·적용한 뒤 기존 포트를 지우세요.";
            }
            if (!owned && bound) {
                return "호스트 포트 " + policy.getUpstreamPort() + "는 WEB " + web.getName() + "에서 다른 프로젝트의 WEB 컨테이너 정책 '"
                    + policy.getPolicyName() + "'이 사용합니다.";
            }
        }
        return null;
    }

    private List<NginxChangeRequest> applied(Server web) {
        List<NginxChangeRequest> result = new ArrayList<>();
        for (String name : policies.findCompletedPolicyNames(web.getId())) {
            Long id = policies.findLatestCompletedId(web.getId(), name);
            if (id == null) continue;
            policies.findById(id).filter(policy -> !policy.isRestoreAbsent()).ifPresent(result::add);
        }
        return result;
    }

    private static Integer firstShared(String ports, String others) {
        List<String> theirs;
        try { theirs = ContainerPortBindings.bindings(others); }
        catch (IllegalArgumentException invalid) { return null; }
        for (String binding : theirs) {
            int host = Integer.parseInt(binding.substring(0, binding.indexOf(':')));
            if (ContainerPortBindings.containsHostPort(ports, host)) return host;
        }
        return null;
    }
}
