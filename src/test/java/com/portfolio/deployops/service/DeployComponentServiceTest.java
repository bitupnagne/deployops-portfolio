package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.HealthCheckMode;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.DeployComponentForm;
import com.portfolio.deployops.repository.DeployComponentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

/** r18 N3: 새 WEB 컨테이너 단위의 기본 상태 확인 경로는 Dockerfile 초안의 고정 경로 /healthz. 기존 단위는 그대로. */
class DeployComponentServiceTest {
    private final DeployComponentService service = new DeployComponentService(mock(DeployComponentRepository.class));

    private static DeployComponentForm webContainer(String healthPath) {
        DeployComponentForm form = new DeployComponentForm();
        form.setCode("web");
        form.setRole("WEB");
        form.setArtifactType("CONTAINER");
        form.setContainerPorts("18080:8080");
        form.setHealthCheckMode("SSH_LOCAL_CURL");
        form.setHealthCheckPort(18080);
        form.setHealthCheckPath(healthPath);
        form.setActive(true);
        return form;
    }

    @Test void aNewWebContainerUnitWithoutAHealthPathUsesTheDraftsFixedEndpoint() {
        assertThat(service.toComponent(3L, null, webContainer(null)).getHealthCheckPath()).isEqualTo("/healthz");
        assertThat(service.toComponent(3L, null, webContainer("  ")).getHealthCheckPath()).isEqualTo("/healthz");
        assertThat(service.toComponent(3L, null, webContainer("/status")).getHealthCheckPath()).isEqualTo("/status");
    }

    @Test void existingUnitsAndOtherKindsAreNotChanged() {
        DeployComponent existing = DeployComponent.builder().id(7L).projectId(3L).code("web").role(ServerType.WEB)
            .artifactType(ArtifactType.CONTAINER).healthCheckMode(HealthCheckMode.SSH_LOCAL_CURL).healthCheckPort(18080)
            .healthCheckPath("/").containerPorts("18080:8080").active(true).build();
        assertThat(service.toComponent(3L, existing, webContainer("/")).getHealthCheckPath()).isEqualTo("/");
        // 기존 단위의 경로를 비우는 수정은 예전처럼 거부된다(기본값으로 몰래 바꾸지 않는다).
        assertThatThrownBy(() -> service.toComponent(3L, existing, webContainer(null)))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("상태 확인 경로도 입력하세요");

        DeployComponentForm was = new DeployComponentForm();
        was.setCode("api"); was.setRole("WAS"); was.setArtifactType("CONTAINER"); was.setActive(true);
        assertThat(service.toComponent(3L, null, was).getHealthCheckPath()).isNull();
    }
}
