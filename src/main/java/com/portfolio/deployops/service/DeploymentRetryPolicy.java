package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.DeployEnvironment;
import com.portfolio.deployops.domain.DeployRequest;
import com.portfolio.deployops.domain.DeployStatus;
import com.portfolio.deployops.domain.DeployStrategy;
import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.DeployScope;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.domain.ServerEnvironment;
import java.util.List;

/** 실패한 SAFE 요청의 고정된 이미지로만 남은 대상을 다시 실행한다. */
public final class DeploymentRetryPolicy {
    private DeploymentRetryPolicy() {}

    public static boolean eligible(DeployRequest request) {
        if (request == null || request.getEnvironment() == null
            || (request.getDeployStrategy() != null && request.getDeployStrategy() != DeployStrategy.SAFE)) {
            return false;
        }
        DeployStatus failed = request.getEnvironment() == DeployEnvironment.TEST
            ? DeployStatus.TEST_FAILED : DeployStatus.PROD_FAILED;
        if (request.getStatus() != failed || request.getProject() == null
            || request.getTargetAttemptTrackingStartedAt() == null) return false;
        var project = request.getProject();
        var scope = request.getDeployScope() == null ? DeployScope.ALL : request.getDeployScope();
        var environment = request.getEnvironment() == DeployEnvironment.TEST ? ServerEnvironment.TEST : ServerEnvironment.PROD;
        List<ServerType> roles = project.getServerGroups() == null ? List.of(ServerType.WAS, ServerType.WEB)
            : project.getServerGroups().stream().filter(group -> group.getEnvironment() == environment)
                .flatMap(group -> group.getServers().stream()).map(server -> server.getServerType()).distinct().toList();
        roles = roles.stream().filter(role -> (role == ServerType.WAS || role == ServerType.WEB) && scope.includes(role)).toList();
        if (roles.isEmpty()) return false;
        for (ServerType role : roles) {
            List<DeployComponent> matching = project.getComponents() == null ? List.of() : project.getComponents().stream()
                .filter(DeployComponent::isActive).filter(component -> component.getRole() == role).toList();
            if (matching.size() > 1 && project.getManagedRuntimeSettings() != null && !project.getManagedRuntimeSettings().isEmpty()) return false;
            DeployComponent component = matching.isEmpty() ? null : matching.getFirst();
            if (component != null && component.getArtifactType() == ArtifactType.PROXY_RELOAD) continue;
            if (component != null && request.getItems() != null) {
                var item = request.getItems().stream().filter(value ->
                    (component.getId() != null && component.getId().equals(value.getComponentId()))
                    || (value.getComponentCode() != null && value.getComponentCode().equals(component.getCode())))
                    .findFirst().orElse(null);
                if (item != null) {
                    String repository = component.getImageRepository() != null && !component.getImageRepository().isBlank()
                        ? component.getImageRepository() : project.getImageRepository();
                    if (item.getImageDigest() != null && !item.getImageDigest().isBlank()) {
                        if (!digest(item.getImageDigest()) || repository == null || repository.isBlank()) return false;
                        continue;
                    }
                    if ((item.getImageTag() != null && !item.getImageTag().isBlank())
                        || (item.getBundleRef() != null && !item.getBundleRef().isBlank())) return false;
                }
            }
            if (!digest(request.getImageDigest()) || project.getImageRepository() == null || project.getImageRepository().isBlank()) return false;
        }
        return true;
    }

    /**
     * r19 V6: 마지막 실패가 기존 컨테이너의 종료 유예 초과(에이전트 exit 42, STOP_GRACE_EXCEEDED)인가.
     * "강제 교체로 재시도"는 이 실패에서만 보인다. 예전 요약("exit=42" 만 있는 것)도 같은 실패다.
     */
    public static boolean stopGraceExceeded(DeployRequest request) {
        if (!eligible(request)) return false;
        String reason = request.getFailureReason();
        return reason != null && (reason.contains("STOP_GRACE_EXCEEDED") || reason.contains("원격 배포 명령이 실패했습니다. exit=42"));
    }

    /**
     * r19 R5: 옛 에이전트(r19 미만)가 강제 교체를 거절했을 때 남는 실패 원인의 머리말. 이 거절은 강제 교체로 재시도에서만 나고,
     * 강제 교체로 재시도는 STOP_GRACE_EXCEEDED 실패에서만 시작되므로 "그 직전 실패가 종료 유예 초과"라는 뜻이다.
     * r19 첫 판의 문구("…갱신하거나…")도 같은 머리말로 시작한다.
     */
    public static final String FORCE_AGENT_UNSUPPORTED = "이 서버의 배포 에이전트는 강제 교체를 지원하지 않습니다(r19 이상 필요).";

    /** r19 R5: 거절 문구. 에이전트 갱신 뒤 바로 다시 누를 수 있도록 순서를 밝힌다(대상 서버는 바꾸지 않았다). */
    public static final String FORCE_AGENT_UNSUPPORTED_MESSAGE = FORCE_AGENT_UNSUPPORTED
        + " 설치기로 이 서버의 에이전트를 r19 이상으로 갱신한 뒤 다시 [강제 교체로 재시도]를 누르세요"
        + "(또는 서버에서 기존 컨테이너를 멈춘 뒤 [실패 대상 재시도]). 대상 서버 변경은 시작하지 않았습니다.";

    /** r19 R5: 실패 원인이 옛 에이전트의 강제 교체 거절인가. */
    public static boolean forceAgentUnsupported(String reason) {
        return reason != null && reason.contains(FORCE_AGENT_UNSUPPORTED);
    }

    /** r19 R5: 마지막 실패가 강제 교체 거절이고, 다시 재시도할 수 있는 요청인가. */
    public static boolean forceAgentUnsupported(DeployRequest request) {
        return eligible(request) && forceAgentUnsupported(request.getFailureReason());
    }

    /**
     * "강제 교체로 재시도"를 보이고 받아들이는 조건(화면 버튼과 서버 판정이 같은 이 판정을 쓴다):
     * 마지막 실패가 종료 유예 초과이거나, 그 실패 뒤의 강제 교체가 옛 에이전트에 거절된 경우.
     * 거절만 된 경우를 빼면 에이전트를 갱신해도 [실패 대상 재시도]로 유예 초과를 한 번 더 겪어야 버튼이 돌아왔다.
     */
    public static boolean forceReplaceRetryAllowed(DeployRequest request) {
        return stopGraceExceeded(request) || forceAgentUnsupported(request);
    }

    private static boolean digest(String value) {
        return value != null && value.matches("^sha256:[0-9a-fA-F]{64}$");
    }
}
