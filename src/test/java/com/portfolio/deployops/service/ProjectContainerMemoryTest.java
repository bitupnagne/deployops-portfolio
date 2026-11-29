package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.ProjectForm;
import com.portfolio.deployops.repository.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** r18 WP6: 프로젝트 기본 컨테이너 메모리와 등록 시 배포 단위 함께 만들기. */
class ProjectContainerMemoryTest {
    private final ProjectRepository projects = mock(ProjectRepository.class);
    private final DeployComponentRepository components = mock(DeployComponentRepository.class);
    private final ProjectService service = new ProjectService(projects, mock(ServerGroupRepository.class), mock(ServerRepository.class),
        mock(ApprovalPolicyRepository.class), mock(ApprovalStepRepository.class), mock(ProjectImageHistoryService.class),
        mock(ProjectPermissionService.class), components);
    private final JsonMapper json = JsonMapper.builder().build();
    private final Project existing = Project.builder().id(7L).name("relay").containerMemoryMiB(1024).build();
    private final List<DeployComponent> saved = new ArrayList<>();

    @BeforeEach
    void setUp() {
        when(projects.initializeContainerName(anyLong(), anyString())).thenReturn(1);
        when(projects.findById(7L)).thenReturn(Optional.of(existing));
        when(projects.save(any())).thenAnswer(invocation -> { Project p = invocation.getArgument(0); p.setId(7L); return p; });
        when(components.findByProjectId(7L)).thenAnswer(invocation -> List.copyOf(saved));
        when(components.save(any())).thenAnswer(invocation -> { DeployComponent c = invocation.getArgument(0); saved.add(c); return c; });
    }

    ProjectForm form(String body) { return json.readValue(body, ProjectForm.class); }

    @Test
    void memoryIsSavedOnCreateKeptWhenOmittedAndClearedByExplicitNull() {
        assertThat(service.create(form("{\"name\":\"relay\",\"containerMemoryMiB\":768}")).getContainerMemoryMiB()).isEqualTo(768);
        service.update(7L, form("{\"name\":\"relay\"}"));
        assertThat(existing.getContainerMemoryMiB()).isEqualTo(1024);
        service.update(7L, form("{\"name\":\"relay\",\"containerMemoryMiB\":2048}"));
        assertThat(existing.getContainerMemoryMiB()).isEqualTo(2048);
        service.update(7L, form("{\"name\":\"relay\",\"containerMemoryMiB\":null}"));
        assertThat(existing.getContainerMemoryMiB()).isNull();
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 15, 1_048_577})
    void memoryOutsideTheComponentRangeIsRejected(int value) {
        assertThatThrownBy(() -> service.update(7L, form("{\"name\":\"relay\",\"containerMemoryMiB\":" + value + "}")))
            .isInstanceOf(ResponseStatusException.class).hasMessage("400 BAD_REQUEST \"메모리 제한은 16~1048576 MiB로 입력하세요.\"");
        assertThatThrownBy(() -> service.create(form("{\"name\":\"relay\",\"containerMemoryMiB\":" + value + "}")))
            .isInstanceOf(ResponseStatusException.class);
        verify(projects, never()).save(any());
    }

    @Test
    void initialComponentsAreCreatedWithTheSameRulesAsTheComponentApi() {
        Project created = service.create(form("""
            {"name":"relay","containerMemoryMiB":1024,"initialComponents":[
              {"code":"api","displayName":"API","role":"WAS","artifactType":"CONTAINER","containerMemoryMiB":512},
              {"code":"web","role":"WEB","artifactType":"CONTAINER","containerPorts":"18080:80","healthCheckMode":"SSH_LOCAL_CURL",
               "healthCheckPort":18080,"healthCheckPath":"/health"}]}
            """));
        assertThat(created.getId()).isEqualTo(7L);
        assertThat(saved).extracting(DeployComponent::getCode, DeployComponent::getRole, DeployComponent::getContainerMemoryMiB)
            .containsExactly(org.assertj.core.groups.Tuple.tuple("api", ServerType.WAS, 512), org.assertj.core.groups.Tuple.tuple("web", ServerType.WEB, null));
        assertThat(saved).allSatisfy(c -> assertThat(c.getProjectId()).isEqualTo(7L));
        assertThat(saved.get(0).getArtifactType()).isEqualTo(ArtifactType.CONTAINER);
    }

    @Test
    void duplicateRoleOrInvalidComponentRejectsTheWholeRegistration() {
        assertThatThrownBy(() -> service.create(form("""
            {"name":"relay","initialComponents":[
              {"code":"a","role":"WAS","artifactType":"CONTAINER"},{"code":"b","role":"WAS","artifactType":"CONTAINER"}]}
            """))).isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode().value()).isEqualTo(409));
        saved.clear();
        // WEB 컨테이너에 게시 포트·상태 확인이 없으면 배포 단위 API 와 같은 문구로 거부된다.
        assertThatThrownBy(() -> service.create(form("""
            {"name":"relay","initialComponents":[{"code":"web","role":"WEB","artifactType":"CONTAINER"}]}
            """))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("WEB 컨테이너는 게시 포트");
        assertThatThrownBy(() -> service.create(form("""
            {"name":"relay","initialComponents":[{"code":"api","role":"WAS","artifactType":"CONTAINER","containerMemoryMiB":8}]}
            """))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("16~1048576");
        assertThatThrownBy(() -> service.create(form("""
            {"name":"relay","initialComponents":[{"code":"a","role":"WAS"},{"code":"b","role":"WEB"},{"code":"c","role":"WAS"}]}
            """))).isInstanceOf(ResponseStatusException.class).hasMessageContaining("최대 2개");
        // 같은 트랜잭션: ProjectService.create 는 @Transactional 이며 예외가 나면 프로젝트 저장도 롤백된다.
        assertThat(ProjectService.class.getMethods()).filteredOn(m -> m.getName().equals("create"))
            .allSatisfy(m -> assertThat(m.isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class)).isTrue());
    }
}
