package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class EffectiveDeployTargetsComponentRolesTest {
    private Project project(List<DeployComponent> components) {
        return Project.builder().components(components).serverGroups(List.of(
            ServerGroup.builder().environment(ServerEnvironment.TEST).servers(List.of(
                Server.builder().id(1L).serverType(ServerType.WAS).build(),
                Server.builder().id(2L).serverType(ServerType.WEB).build())).build(),
            ServerGroup.builder().environment(ServerEnvironment.PROD).servers(List.of(
                Server.builder().id(3L).serverType(ServerType.WEB).build())).build())).build();
    }
    private DeployComponent component(ServerType role, boolean active) {
        return DeployComponent.builder().role(role).active(active).build();
    }
    private List<ServerType> missing(Project project, DeployEnvironment environment, DeployScope scope) {
        return EffectiveDeployTargets.missingComponentRoles(project, EffectiveDeployTargets.resolve(project, environment, scope));
    }
    @Test void legacyWithoutComponentsRetainsBothTargets() {
        var project = project(List.of());
        assertThat(EffectiveDeployTargets.resolve(project, DeployEnvironment.TEST, DeployScope.ALL)).extracting(Server::getId).containsExactly(1L, 2L);
        assertThat(missing(project, DeployEnvironment.TEST, DeployScope.ALL)).isEmpty();
    }
    @Test void explicitWasRejectsMappedWeb() {
        assertThat(missing(project(List.of(component(ServerType.WAS, true))), DeployEnvironment.TEST, DeployScope.ALL)).containsExactly(ServerType.WEB);
    }
    @Test void bothActiveRolesAreValid() {
        assertThat(missing(project(List.of(component(ServerType.WAS, true), component(ServerType.WEB, true))), DeployEnvironment.TEST, DeployScope.ALL)).isEmpty();
    }
    @Test void wasOnlyScopeDoesNotRequireWeb() {
        assertThat(missing(project(List.of(component(ServerType.WAS, true))), DeployEnvironment.TEST, DeployScope.WAS_ONLY)).isEmpty();
    }
    @Test void inactiveWebDoesNotSatisfyRole() {
        assertThat(missing(project(List.of(component(ServerType.WAS, true), component(ServerType.WEB, false))), DeployEnvironment.TEST, DeployScope.ALL)).containsExactly(ServerType.WEB);
    }
    @Test void inactiveOnlyComponentsAreNotLegacy() {
        assertThat(missing(project(List.of(component(ServerType.WAS, false))), DeployEnvironment.TEST, DeployScope.ALL)).containsExactly(ServerType.WAS, ServerType.WEB);
    }
    @Test void componentlessProjectWithAgentWebTargetIsNamedBeforeTheBuild() {
        // r17 D8: WAS 전용(배포 단위 없음) 프로젝트를 WEB 포함 그룹에 매핑하면 빌드 뒤에야 WEB 컨테이너 검사로 실패했다.
        var project = project(List.of());
        project.getServerGroups().getFirst().getServers().get(1).setName("test-web-01");
        var all = EffectiveDeployTargets.resolve(project, DeployEnvironment.TEST, DeployScope.ALL);
        assertThat(EffectiveDeployTargets.componentlessAgentWebTargets(project, all)).containsExactly("test-web-01");
        assertThat(EffectiveDeployTargets.componentlessWebMessage(List.of("test-web-01"))).contains("test-web-01", "'WAS만'", "WEB 배포 단위");
        var wasOnly = EffectiveDeployTargets.resolve(project, DeployEnvironment.TEST, DeployScope.WAS_ONLY);
        assertThat(EffectiveDeployTargets.componentlessAgentWebTargets(project, wasOnly)).isEmpty();
        assertThat(EffectiveDeployTargets.componentlessAgentWebTargets(project(List.of(component(ServerType.WAS, true))), all)).isEmpty();
        project.getServerGroups().getFirst().getServers().get(1).setControlMode(ServerControlMode.SSH);
        assertThat(EffectiveDeployTargets.componentlessAgentWebTargets(project, all)).as("SSH WEB 은 예전 동작 유지").isEmpty();
    }
    @Test void selectedEnvironmentLimitsRequiredRoles() {
        assertThat(missing(project(List.of(component(ServerType.WEB, true))), DeployEnvironment.PROD, DeployScope.ALL)).isEmpty();
    }
}
