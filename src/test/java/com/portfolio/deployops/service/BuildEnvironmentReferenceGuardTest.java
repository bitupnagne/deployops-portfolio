package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.repository.BuildEnvironmentReferenceRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** 실제 V60 schema + 조회 mapper(H2 MySQL mode)로 Nexus 정리의 빌드 환경 참조 보호를 확인한다. */
class BuildEnvironmentReferenceGuardTest {
    private static final String APP = "nexus.local:5000/payment/api";
    private static final String TOOLCHAINS = "nexus.local:5000/toolchains";
    private JdbcTemplate jdbc;
    private BuildEnvironmentReferenceGuard guard;

    private static String digest(char c) { return "sha256:" + String.valueOf(c).repeat(64); }

    @BeforeEach
    void setUp() throws Exception {
        DataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:guard" + System.nanoTime()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("src/main/resources/db/migration/V60__toolchain_catalog.sql"));
        }
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE deploy_request(id BIGINT PRIMARY KEY, status VARCHAR(32), plan_snapshot_json LONGTEXT)");
        var bean = new SqlSessionFactoryBean();
        bean.setDataSource(dataSource);
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        bean.setConfiguration(configuration);
        var factory = bean.getObject();
        factory.getConfiguration().addMapper(BuildEnvironmentReferenceRepository.class);
        guard = new BuildEnvironmentReferenceGuard(new SqlSessionTemplate(factory).getMapper(BuildEnvironmentReferenceRepository.class),
            JsonMapper.builder().build());
    }

    private void image(long id, String repository, char digest, String spec) {
        jdbc.update("INSERT INTO toolchain_image(id,spec_hash,family,kind,canonical_spec,display_name,recipe_hash,material_hash,"
            + "image_repository,image_tag,manifest_digest,config_digest,platform,attested_versions,attempt_id,factory_commit,pipeline_id,job_id)"
            + " VALUES(?,?,'MAVEN','BUILD',?,'m',?,?,?,'t',?,?,'linux/amd64','{}','a',?,1,1)",
            id, String.valueOf(digest).repeat(64), spec, "r".repeat(64), "m".repeat(64), repository, digest(digest),
            digest('9'), "c".repeat(40));
    }

    private void snapshot(long id, String status, String builder, String runtime) {
        jdbc.update("INSERT INTO deploy_request(id,status,plan_snapshot_json) VALUES(?,?,?)", id, status,
            "{\"buildEnvironment\":{\"jobs\":[{\"name\":\"build_app\",\"imageId\":0,\"builderImage\":\"" + builder
                + "\",\"runtimeImageId\":0,\"runtimeImage\":\"" + runtime + "\"}]}}");
    }

    @Test
    void toolchainAndMaterialRepositoriesAreOutsideAppImageCleanupEvenWithoutReferences() {
        image(1, TOOLCHAINS, 'a', "{}");
        jdbc.update("INSERT INTO toolchain_material(material_key,revision,material_type,vendor,version,os,arch,source_kind,"
            + "registry_reference,sha256,status,requester_id,reason) VALUES('base',1,'BASE_IMAGE','u','22','linux','amd64','REGISTRY',?,?,"
            + "'APPROVED',1,'r')", "nexus.local:5000/base/ubuntu@" + digest('e'), "e".repeat(64));

        assertThatThrownBy(() -> guard.assertDeletable(TOOLCHAINS, digest('f')))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("toolchain");
        assertThatThrownBy(() -> guard.assertDeletable("http://nexus.local:5000/base/ubuntu/", digest('1')))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("toolchain");
        assertThatCode(() -> guard.assertDeletable(APP, digest('1'))).doesNotThrowAnyException();
    }

    @Test
    void executableApprovedSnapshotsProtectTheirPinnedRuntimeEvenWithoutProjectImageHistory() {
        String runtime = APP + "@" + digest('2');
        snapshot(1, "APPROVAL_COMPLETED", TOOLCHAINS + "@" + digest('3'), runtime);
        snapshot(2, "COMPLETED", TOOLCHAINS + "@" + digest('4'), APP + "@" + digest('5'));

        assertThatThrownBy(() -> guard.assertDeletable(APP, digest('2')))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("승인 배포 요청");
        // 끝난 요청의 snapshot 은 실행 가능한 참조가 아니다.
        assertThatCode(() -> guard.assertDeletable(APP, digest('5'))).doesNotThrowAnyException();
    }

    @Test
    void activeBindingsAndInProgressAttemptsProtectBuildersAndReferencedBaseMaterials() {
        String base = "nexus.local:5000/payment/base@" + digest('6');
        image(1, APP, '7', "{\"baseImage\":\"" + base + "\"}");
        jdbc.update("INSERT INTO project_toolchain_binding(project_id,scope_key,kind,image_id,spec_hash,generation,request_id,updated_by_id)"
            + " VALUES(1,'*','BUILD',1,?,1,'r',1)", "7".repeat(64));
        jdbc.update("INSERT INTO toolchain_material(material_key,revision,material_type,vendor,version,os,arch,source_kind,"
            + "registry_reference,sha256,status,requester_id,reason) VALUES('base2',1,'BASE_IMAGE','u','22','linux','amd64','REGISTRY',?,?,"
            + "'APPROVED',1,'r')", "nexus.local:5000/other/base@" + digest('8'), "8".repeat(64));
        jdbc.update("INSERT INTO toolchain_build_attempt(id,spec_hash,family,kind,canonical_spec,materials_json,material_hash,status,requested_by_id)"
            + " VALUES('a1',?,'MAVEN','BUILD','{}',?,?,'BUILDING',1)", "8".repeat(64), "[\"nexus.local:5000/other/base@" + digest('8') + "\"]",
            "m".repeat(64));

        assertThatThrownBy(() -> guard.assertDeletable(APP, digest('7')))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("정리");
        // 진행 중 시도의 재료(base 이미지)는 그 저장소째 정리 대상에서 빠진다.
        assertThatThrownBy(() -> guard.assertDeletable("nexus.local:5000/other/base", digest('8'))).isInstanceOf(ResponseStatusException.class);
        assertThatCode(() -> guard.assertDeletable("nexus.local:5000/payment/web", digest('0'))).doesNotThrowAnyException();
    }

    /** review 7: registry 표기(Docker Hub 축약·scheme·대소문자·tag)가 달라도 같은 저장소로 보고 보호한다. */
    @Test
    void repositoryNotationDifferencesStillMatchProtectedReferences() {
        image(1, TOOLCHAINS, 'a', "{}");
        snapshot(1, "TEST_BUILDING", TOOLCHAINS + "@" + digest('3'), "tomcat@" + digest('2'));
        assertThatThrownBy(() -> guard.assertDeletable("docker.io/library/tomcat", digest('2'))).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> guard.assertDeletable("https://index.docker.io/library/Tomcat:9.0", digest('2')))
            .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> guard.assertDeletable("http://NEXUS.local:5000/toolchains/", digest('f')))
            .as("toolchain 저장소 표기 차이").isInstanceOf(ResponseStatusException.class);
        assertThatCode(() -> guard.assertDeletable("docker.io/library/tomcat", digest('4'))).doesNotThrowAnyException();
        org.assertj.core.api.Assertions.assertThat(BuildEnvironmentReferenceGuard.normalizeRepository("tomcat"))
            .isEqualTo(BuildEnvironmentReferenceGuard.normalizeRepository("registry-1.docker.io/library/tomcat:latest"));
    }

    @Test
    void cleanupServiceRefusesAProtectedDigestBeforeCreatingARequest() throws Exception {
        var nexus = mock(NexusMetadataService.class);
        var projects = mock(com.portfolio.deployops.repository.ProjectRepository.class);
        var history = mock(com.portfolio.deployops.repository.ProjectImageHistoryRepository.class);
        var requests = mock(com.portfolio.deployops.repository.NexusCleanupRequestRepository.class);
        var project = Project.builder().id(1L).imageRepository(APP).build();
        when(projects.findById(1L)).thenReturn(Optional.of(project));
        when(nexus.resolveManifest(project, "v1")).thenReturn(Map.of("digest", digest('2'), "repositoryPath", "v2/payment/api"));
        when(history.findProtectedDigests(anyString(), anyInt())).thenReturn(List.of());
        var deployRequests = mock(com.portfolio.deployops.repository.DeployRequestRepository.class);
        var cleanup = new NexusCleanupService(requests, projects, history, deployRequests,
            mock(com.portfolio.deployops.repository.ExecutionGuardRepository.class), nexus,
            mock(org.springframework.transaction.PlatformTransactionManager.class));
        cleanup.configureBuildEnvironmentReferences(guard);
        snapshot(1, "TEST_REQUESTED", TOOLCHAINS + "@" + digest('3'), APP + "@" + digest('2'));

        assertThatThrownBy(() -> cleanup.create(1L, "v1", "정리", 9L))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("승인 배포 요청");
        verify(requests, never()).insert(any());
    }
}
