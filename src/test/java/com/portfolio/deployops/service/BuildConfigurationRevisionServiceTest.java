package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.deployops.repository.BuildConfigurationRevisionRepository;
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

/** 실제 V63 migration + MyBatis mapper(H2 MySQL mode)로 불변 revision 저장·복원·차단을 확인한다. */
class BuildConfigurationRevisionServiceTest {
    private JdbcTemplate jdbc;
    private BuildConfigurationRevisionService service;

    static BuildConfigurationRevisionRepository repository(String name) throws Exception {
        DataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + name + System.nanoTime()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection,
                new FileSystemResource("src/main/resources/db/migration/V63__build_configuration_revision.sql"));
        }
        var bean = new SqlSessionFactoryBean();
        bean.setDataSource(dataSource);
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        bean.setConfiguration(configuration);
        var factory = bean.getObject();
        factory.getConfiguration().addMapper(BuildConfigurationRevisionRepository.class);
        return new SqlSessionTemplate(factory).getMapper(BuildConfigurationRevisionRepository.class);
    }

    @BeforeEach
    void setUp() throws Exception {
        DataSource dataSource = new DriverManagerDataSource("jdbc:h2:mem:revision" + System.nanoTime()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection,
                new FileSystemResource("src/main/resources/db/migration/V63__build_configuration_revision.sql"));
        }
        jdbc = new JdbcTemplate(dataSource);
        var bean = new SqlSessionFactoryBean();
        bean.setDataSource(dataSource);
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        bean.setConfiguration(configuration);
        var factory = bean.getObject();
        factory.getConfiguration().addMapper(BuildConfigurationRevisionRepository.class);
        service = new BuildConfigurationRevisionService(new SqlSessionTemplate(factory).getMapper(BuildConfigurationRevisionRepository.class));
    }

    @Test
    void sameContentIsStoredOnceAndPastContentIsRestoredExactly() {
        String settings = NexusMavenBuildService.settingsXml("https://nexus.internal/repository/deploy-p1-aaaa/");
        var first = service.store(BuildConfigurationRevisionService.MAVEN_SETTINGS, settings);
        var again = service.store(BuildConfigurationRevisionService.MAVEN_SETTINGS, settings);
        var changed = service.store(BuildConfigurationRevisionService.MAVEN_SETTINGS,
            NexusMavenBuildService.settingsXml("https://nexus.internal/repository/deploy-p1-bbbb/"));

        assertThat(again).isEqualTo(first);
        assertThat(changed.revisionId()).isNotEqualTo(first.revisionId());
        assertThat(first.contentHash()).isEqualTo(com.portfolio.deployops.domain.ToolchainSpec.sha256(settings));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM build_configuration_revision", Integer.class)).isEqualTo(2);
        // 새 설정이 저장된 뒤에도 과거 revision 은 과거 원문 그대로다.
        assertThat(service.resolve(first.revisionId(), first.contentHash())).isEqualTo(settings);
        // 같은 원문이라도 종류가 다르면 다른 revision 이다.
        assertThat(service.store(BuildConfigurationRevisionService.WAR_RUNTIME_PROFILE, "{\"contextPath\":\"/app\"}").revisionId())
            .isNotEqualTo(service.store(BuildConfigurationRevisionService.NPM_REGISTRY, "{\"contextPath\":\"/app\"}").revisionId());
    }

    @Test
    void actualGeneratedMavenGradleAndNpmConfigurationsAreSecretFree() {
        service.store(BuildConfigurationRevisionService.GRADLE_INIT_SCRIPT,
            NexusGradleBuildService.initScript("https://nexus.internal/repository/deploy-p1-aaaa/"));
        service.store(BuildConfigurationRevisionService.NPM_REGISTRY, "https://nexus.internal/repository/npm-group/");
        service.store(BuildConfigurationRevisionService.MAVEN_SETTINGS,
            NexusMavenBuildService.settingsXml("https://nexus.internal/repository/deploy-p1-aaaa/"));
    }

    @Test
    void missingOrTamperedRevisionIsBlockedInsteadOfUsingCurrentContent() {
        var stored = service.store(BuildConfigurationRevisionService.GRADLE_INIT_SCRIPT,
            NexusGradleBuildService.initScript("https://nexus.internal/repository/deploy-p1-aaaa/"));
        assertThatThrownBy(() -> service.resolve("f".repeat(64), stored.contentHash()))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("찾을 수 없습니다")
            .hasMessageContaining("현재 설정으로 대신 실행하지 않습니다");
        assertThatThrownBy(() -> service.resolve(stored.revisionId(), "0".repeat(64)))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("hash");
        jdbc.update("UPDATE build_configuration_revision SET content=CONCAT(content,'// changed') WHERE revision_id=?",
            stored.revisionId());
        assertThatThrownBy(() -> service.resolve(stored.revisionId(), stored.contentHash()))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("hash");
        assertThatThrownBy(() -> service.resolve("../etc", stored.contentHash()))
            .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void credentialsAndUnknownKindsAreRejected() {
        assertThatThrownBy(() -> service.store(BuildConfigurationRevisionService.MAVEN_SETTINGS,
            "<settings><servers><server><password>s3cret</password></server></servers></settings>"))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("비밀번호");
        assertThatThrownBy(() -> service.store(BuildConfigurationRevisionService.GRADLE_INIT_SCRIPT,
            "credentials { password = 'literal' }")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.store(BuildConfigurationRevisionService.NPM_REGISTRY,
            "https://user:pass@nexus.internal/repository/npm/")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.store(BuildConfigurationRevisionService.NPM_REGISTRY,
            "//nexus.internal/repository/npm/:_authToken=abc")).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.store("SHELL", "echo")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.store(BuildConfigurationRevisionService.NPM_REGISTRY, "x".repeat(70_000)))
            .isInstanceOf(ResponseStatusException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM build_configuration_revision", Integer.class)).isZero();
    }

    /** review 2: 우회 형식도 저장 전에 거부한다(저장소는 append-only 라 한 번 들어가면 고칠 수 없다). */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "MAVEN_SETTINGS|<settings><servers><server><password><![CDATA[s3cret]]></password></server></servers></settings>",
        "MAVEN_SETTINGS|<settings><servers><server><password attr=\"x\">s3cret</password></server></servers></settings>",
        "MAVEN_SETTINGS|<settings><servers><server><password attr=\"x\"/></server></servers></settings>",
        "MAVEN_SETTINGS|<settings><servers><server><passphrase>s3cret</passphrase></server></servers></settings>",
        "MAVEN_SETTINGS|<settings><servers><server><configuration><httpHeaders><property><name>Private-Token</name><value>glpat-abc</value></property></httpHeaders></configuration></server></servers></settings>",
        "GRADLE_INIT_SCRIPT|credentials { password 'literal' }",
        "GRADLE_INIT_SCRIPT|credentials { setPassword('literal') }",
        "GRADLE_INIT_SCRIPT|credentials { password = 'pa$$w0rd' }",
        "GRADLE_INIT_SCRIPT|credentials { password \"literal\" }",
        "GRADLE_INIT_SCRIPT|def apiToken = 'abc'",
        "NPM_REGISTRY|_auth=dXNlcjpwYXNz",
        "NPM_REGISTRY|_authToken=npm_abc",
        "NPM_REGISTRY|_password=cGFzcw==",
        "NPM_REGISTRY|//nexus.internal/repository/npm/:_authToken=abc",
        "WAR_RUNTIME_PROFILE|{\"contextPath\":\"/app\",\"httpPort\":8080,\"jvmOptions\":[\"-Ddb.password=hunter2\"]}",
        "WAR_RUNTIME_PROFILE|{\"contextPath\":\"/app\",\"httpPort\":8080,\"jvmOptions\":[\"-Djavax.net.ssl.trustStorePassword=changeit\"]}",
        "WAR_RUNTIME_PROFILE|{\"contextPath\":\"/app\",\"httpPort\":8080,\"jvmOptions\":[\"-Dapp.apiKey=abc\"]}"
    })
    void secretBypassesAreRejected(String kind, String content) {
        assertThatThrownBy(() -> service.store(kind, content))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("비밀값");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM build_configuration_revision", Integer.class)).isZero();
    }

    /** review 2·8: 비밀 이름이 아닌 값(TTL·별칭·참조)은 거부하지 않는다. */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "WAR_RUNTIME_PROFILE|{\"contextPath\":\"/app\",\"httpPort\":8080,\"jvmOptions\":[\"-Dapp.tokenTtl=30\",\"-Dapp.keyAlias=main\"]}",
        "GRADLE_INIT_SCRIPT|credentials { password = System.getenv('NEXUS_MAVEN_PASSWORD'); username = 'deploy' }",
        "GRADLE_INIT_SCRIPT|def tokenTtl = '30'",
        "NPM_REGISTRY|always-auth=true",
        "NPM_REGISTRY|//nexus.internal/repository/npm/:_authToken=${NPM_TOKEN}",
        "MAVEN_SETTINGS|<settings><servers><server><password><![CDATA[${env.NEXUS_MAVEN_PASSWORD}]]></password></server></servers></settings>"
    })
    void nonSecretValuesAndEnvironmentReferencesAreAccepted(String kind, String content) {
        service.store(kind, content);
    }

    /**
     * review 6: 같은 내용을 동시에 처음 저장할 때 다른 트랜잭션이 먼저 커밋하면, 오래된 일관 읽기로는 행이 보이지 않아
     * 409 가 났다. 이제 충돌 없는 INSERT 뒤 잠금 조회(최신 커밋 행)만 쓰므로 일반 조회 결과와 무관하게 성공한다.
     */
    @Test
    void concurrentFirstStoreUsesTheLatestCommittedRowInsteadOfAStaleSnapshot() {
        String content = "https://nexus.internal/repository/npm-group/";
        String id = BuildConfigurationRevisionService.revisionId(BuildConfigurationRevisionService.NPM_REGISTRY, content);
        var committedByOther = new BuildConfigurationRevisionRepository.Row(id, BuildConfigurationRevisionService.NPM_REGISTRY,
            BuildConfigurationRevisionService.sha256(content), content, content.length());
        var racing = new BuildConfigurationRevisionRepository() {
            int inserts;
            public int insertIfAbsent(String r, String k, String h, String c, int s) {
                inserts++;
                throw new org.springframework.dao.DuplicateKeyException("uk_build_configuration_revision_content");
            }
            public Row find(String r) { return null; } // REPEATABLE READ 의 오래된 snapshot
            public Row findLocked(String r) { return committedByOther; }
            public long countSnapshotReferences(String p) { return 0; }
            public int delete(String r) { return 0; }
        };
        var stored = new BuildConfigurationRevisionService(racing).store(BuildConfigurationRevisionService.NPM_REGISTRY, content);
        assertThat(stored.revisionId()).isEqualTo(id);
        assertThat(racing.inserts).isEqualTo(1);
        // 실제 H2 에서도 같은 내용을 두 번 저장하면 INSERT … ON DUPLICATE KEY UPDATE 가 예외 없이 한 행만 둔다.
        service.store(BuildConfigurationRevisionService.NPM_REGISTRY, content);
        service.store(BuildConfigurationRevisionService.NPM_REGISTRY, content);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM build_configuration_revision", Integer.class)).isEqualTo(1);
    }

    /** review 2: 실수로 저장된 revision 은 최고 관리자가 감사 기록과 함께, snapshot 이 참조하지 않을 때만 지운다. */
    @Test
    void purgeIsSuperAdminOnlyAuditedAndRefusedWhileAnySnapshotReferencesTheRevision() {
        jdbc.execute("CREATE TABLE deploy_request(id BIGINT PRIMARY KEY, status VARCHAR(32), plan_snapshot_json LONGTEXT)");
        var audit = org.mockito.Mockito.mock(AuditLogService.class);
        service.configureAudit(audit);
        var referenced = service.store(BuildConfigurationRevisionService.NPM_REGISTRY, "https://nexus.internal/repository/a/");
        var stray = service.store(BuildConfigurationRevisionService.NPM_REGISTRY, "https://nexus.internal/repository/b/");
        jdbc.update("INSERT INTO deploy_request VALUES(1,'COMPLETED',?)",
            "{\"buildEnvironment\":{\"jobs\":[{\"repositoryConfigRevisionId\":\"" + referenced.revisionId() + "\"}]}}");
        var admin = org.mockito.Mockito.mock(com.portfolio.deployops.config.SecurityUserDetails.class);
        org.mockito.Mockito.when(admin.getRole()).thenReturn("SUPER_ADMIN");
        var operator = org.mockito.Mockito.mock(com.portfolio.deployops.config.SecurityUserDetails.class);
        org.mockito.Mockito.when(operator.getRole()).thenReturn("OPERATOR");

        assertThatThrownBy(() -> service.purge(stray.revisionId(), "실수", operator))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("최고 관리자");
        assertThatThrownBy(() -> service.purge(stray.revisionId(), " ", admin)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.purge(referenced.revisionId(), "실수", admin))
            .isInstanceOf(ResponseStatusException.class).hasMessageContaining("참조");
        service.purge(stray.revisionId(), "잘못 저장한 설정", admin);

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM build_configuration_revision", Integer.class)).isEqualTo(1);
        org.mockito.Mockito.verify(audit).recordCurrentRequired(org.mockito.ArgumentMatchers.eq("빌드 설정 revision 삭제"),
            org.mockito.ArgumentMatchers.eq("BuildConfigurationRevision"), org.mockito.ArgumentMatchers.eq(stray.revisionId()),
            org.mockito.ArgumentMatchers.contains("reason=잘못 저장한 설정"), org.mockito.ArgumentMatchers.eq(com.portfolio.deployops.domain.AuditResult.SUCCESS));
    }
}
