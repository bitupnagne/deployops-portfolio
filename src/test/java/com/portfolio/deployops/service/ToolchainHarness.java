package com.portfolio.deployops.service;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.repository.DeployComponentRepository;
import com.portfolio.deployops.repository.ToolchainCatalogRepository;
import com.portfolio.deployops.repository.ToolchainMaterialRepository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * 실제 V60 migration + 실제 MyBatis mapper + Spring 트랜잭션 + 실제 서비스. GitLab factory·Nexus/registry 는 stub 이다.
 * 기본 DB 는 H2(MySQL mode). {@code -Dtoolchain.it.jdbcUrl=jdbc:mariadb://...}(+ {@code toolchain.it.user/password})를 주면
 * 그 MariaDB 의 빈 schema 에 V60 을 적용해 같은 시험을 실제 MariaDB 에서 돌린다.
 */
final class ToolchainHarness {
    static final long PROJECT = 1L, OTHER_PROJECT = 2L, FACTORY_PROJECT = 77L;
    static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";
    static final String REGISTRY = "registry.internal:5000";
    static final String IMAGE_REPOSITORY = REGISTRY + "/deploy-toolchains/builders";
    static final Path FACTORY = Path.of("src", "test", "resources", "factory", "ci", "toolchain-factory");
    static final String BASE_REF = REGISTRY + "/base/ubuntu-jammy@sha256:" + "b".repeat(64);

    final DataSource dataSource;
    final JdbcTemplate jdbc;
    final TransactionTemplate transaction;
    final ToolchainMaterialRepository materialRepository;
    final ToolchainCatalogRepository catalogRepository;
    final Map<String, String> settings = new ConcurrentHashMap<>();
    final Set<String> grants = ConcurrentHashMap.newKeySet();
    final SystemSettingService settingService = mock(SystemSettingService.class);
    final AuditLogService audit = mock(AuditLogService.class);
    final ProjectPermissionService permissions = mock(ProjectPermissionService.class);
    final NexusMetadataService nexus = mock(NexusMetadataService.class);
    final DeployComponentRepository components = mock(DeployComponentRepository.class);
    final FakeFactory factory = new FakeFactory();
    final FakeRemote remote = new FakeRemote();
    final MutableClock clock = new MutableClock();
    final ToolchainFactoryGateway gateway;
    final ToolchainRemoteStore remoteStore;
    final ToolchainFactoryTemplateService templates;
    final ToolchainMaterialService materials;
    final ToolchainCatalogService catalog;
    final ToolchainVerificationService verification;
    final ToolchainProvisioningService provisioning;
    /** 기본은 Task 6 Runner 준비가 확인된 것으로 본다. Runner 미준비 시험은 PassThrough(UNVERIFIED)로 바꾼다. */
    volatile RunnerToolchainPreparation runners = image -> new RunnerToolchainPreparation.Result(
        RunnerToolchainPreparation.Status.PREPARED, "test runner prepared");

    ToolchainHarness() throws Exception { this(null, null); }

    /** 실제 factory 실행기·실제 Nexus/registry 를 끼울 때(증적 시험). null 이면 stub. */
    ToolchainHarness(ToolchainFactoryGateway realGateway, ToolchainRemoteStore realRemote) throws Exception {
        gateway = realGateway == null ? factory : realGateway;
        remoteStore = realRemote == null ? remote : realRemote;
        String url = System.getProperty("toolchain.it.jdbcUrl");
        if (url == null || url.isBlank()) {
            dataSource = new DriverManagerDataSource("jdbc:h2:mem:toolchain" + System.nanoTime()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000", "sa", "");
        } else {
            dataSource = new DriverManagerDataSource(url, System.getProperty("toolchain.it.user", "root"),
                System.getProperty("toolchain.it.password", ""));
            JdbcTemplate reset = new JdbcTemplate(dataSource);
            for (String table : List.of("project_toolchain_binding", "toolchain_request", "toolchain_build_attempt",
                    "toolchain_image", "toolchain_material"))
                reset.execute("DROP TABLE IF EXISTS " + table);
        }
        jdbc = new JdbcTemplate(dataSource);
        try (var connection = dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("src/main/resources/db/migration/V60__toolchain_catalog.sql"));
        }
        var bean = new SqlSessionFactoryBean();
        bean.setDataSource(dataSource);
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        bean.setConfiguration(configuration);
        SqlSessionFactory sessions = bean.getObject();
        sessions.getConfiguration().addMapper(ToolchainMaterialRepository.class);
        sessions.getConfiguration().addMapper(ToolchainCatalogRepository.class);
        var template = new SqlSessionTemplate(sessions);
        materialRepository = template.getMapper(ToolchainMaterialRepository.class);
        catalogRepository = template.getMapper(ToolchainCatalogRepository.class);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));

        settings.put("toolchain.factory.project-id", String.valueOf(FACTORY_PROJECT));
        settings.put("toolchain.factory.ref", "main");
        settings.put("toolchain.factory.commit", COMMIT);
        settings.put("toolchain.factory.job-name", "toolchain-build");
        settings.put("toolchain.registry.repository", IMAGE_REPOSITORY);
        when(settingService.get(anyString(), anyString())).thenAnswer(i -> settings.getOrDefault(i.getArgument(0), i.getArgument(1)));
        when(permissions.hasPermission(any(), anyLong(), any(ProjectPermissionType.class))).thenAnswer(i -> {
            SecurityUserDetails user = i.getArgument(0);
            return user != null && ("SUPER_ADMIN".equals(user.getRole())
                || grants.contains(user.getId() + ":" + i.getArgument(1) + ":" + i.getArgument(2)));
        });
        when(nexus.listRepositories("raw")).thenReturn(List.of(Map.of("name", "toolchain-raw", "type", "hosted", "format", "raw"),
            Map.of("name", "raw-proxy", "type", "proxy", "format", "raw")));
        when(components.findById(anyLong())).thenReturn(Optional.empty());

        templates = new ToolchainFactoryTemplateService(settingService, gateway, remoteStore, audit);
        materials = new ToolchainMaterialService(materialRepository, remoteStore, nexus, audit, transaction);
        materials.setClock(clock);
        catalog = new ToolchainCatalogService(materialRepository, catalogRepository, templates, permissions, components);
        verification = new ToolchainVerificationService(gateway, remoteStore);
        provisioning = new ToolchainProvisioningService(catalogRepository, materialRepository, catalog, templates, gateway,
            verification, new RunnerToolchainPreparation() {
                @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image) { return runners.prepare(image); }
                @Override public Result prepare(ToolchainVerificationService.VerifiedToolchain image, Long projectId) { return runners.prepare(image, projectId); }
                @Override public Result verifyReady(ToolchainVerificationService.VerifiedToolchain image, Long projectId) { return runners.verifyReady(image, projectId); }
            }, permissions, settingService, audit, transaction);
        provisioning.setClock(clock);
        var userRepository = mock(com.portfolio.deployops.repository.UserRepository.class);
        when(userRepository.findById(anyLong())).thenAnswer(i -> Optional.ofNullable(USERS.get((Long) i.getArgument(0))));
        provisioning.setUsers(userRepository);
        for (Path file : List.of(Path.of(".gitlab-ci.yml"), Path.of("factory", "build-toolchain.sh"), Path.of("factory", "version-probe.sh"),
                Path.of("recipes", "maven", "Dockerfile.recipe"), Path.of("recipes", "gradle", "Dockerfile.recipe"),
                Path.of("recipes", "node", "Dockerfile.recipe"),
                Path.of("recipes", "jdk", "Dockerfile.recipe"),
                Path.of("recipes", "tomcat", "Dockerfile.recipe"), Path.of("recipes", "tomcat", "server.xml"),
                Path.of("recipes", "tomcat", "setenv.sh")))
            factory.files.put(file.toString().replace('\\', '/'), Files.readString(sourceOf(file)));
        // assemble-factory-project.sh 가 승인 commit 에 고정하는 위치·대상
        factory.files.put(ToolchainFactoryTemplateService.FACTORY_CONF, factoryConf(IMAGE_REPOSITORY));
    }

    static String factoryConf(String registryRepository) {
        return "# test\nTOOLCHAIN_NEXUS_URL=http://nexus.internal:8081\nTOOLCHAIN_RAW_REPOSITORIES=toolchain-raw\n"
            + "TOOLCHAIN_REGISTRY_REPOSITORY=" + registryRepository + "\nTOOLCHAIN_REGISTRY_INSECURE=0\n";
    }

    static String b64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** factory 저장소 경로 → 이 저장소의 원본 위치(assemble-factory-project.sh 와 같은 대응). */
    static Path sourceOf(Path factoryPath) {
        String path = factoryPath.toString().replace('\\', '/');
        return switch (path) {
            case ".gitlab-ci.yml" -> requireCiTemplate(FACTORY.resolve("gitlab-ci.yml"));
            case "factory/build-toolchain.sh" -> FACTORY.resolve("build-toolchain.sh");
            case "factory/version-probe.sh" -> FACTORY.resolve("version-probe.sh");
            default -> path.startsWith("recipes/tomcat/") ? Path.of("src", "test", "resources", "factory", "ci", "runtime", "tomcat").resolve(factoryPath.getFileName())
                : FACTORY.resolve(path.substring("recipes/".length()));
        };
    }

    /** 공개 저장소에는 YAML 인 CI 파이프라인 템플릿을 넣지 않는다. 없으면 해당 시험은 건너뛴다. */
    static Path requireCiTemplate(Path file) {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.exists(file), "CI pipeline template is not part of the public copy");
        return file;
    }

    // ---- users ---------------------------------------------------------------------------------------------------
    /** 마지막으로 만든 시험 사용자(같은 JVM·순차 실행). APPLYING 의 요청자 재확인이 이 값을 읽는다. */
    static final Map<Long, User> USERS = new ConcurrentHashMap<>();

    static SecurityUserDetails user(long id, UserRole role) {
        var user = new User();
        user.setId(id); user.setLoginId("qa-" + id); user.setName("QA" + id); user.setRole(role); user.setActive(true);
        user.setPassword("TEST_HASH_ONLY");
        USERS.put(id, user);
        return new SecurityUserDetails(user);
    }

    SecurityUserDetails operator(long id, long... projects) {
        for (long project : projects.length == 0 ? new long[]{PROJECT} : projects) {
            grants.add(id + ":" + project + ":CI_VARIABLE_MANAGE"); grants.add(id + ":" + project + ":PROJECT_VIEW");
        }
        return user(id, UserRole.OPERATOR);
    }

    SecurityUserDetails approver(long id) { return user(id, UserRole.APPROVER); }

    // ---- materials -----------------------------------------------------------------------------------------------
    record Materials(long jdk, long tool, long base) {}

    long approvedRaw(String type, String vendor, String version, String path, byte[] bytes) throws Exception {
        remote.raw.put("toolchain-raw/" + path, bytes);
        var view = materials.register(new ToolchainMaterialService.MaterialForm(type, vendor, version, "linux", "amd64",
            "toolchain-raw", path, null, sha256(bytes), "반입 재료 등록"), operator(10));
        materials.approve(view.id(), "검토 완료", approver(20));
        return view.id();
    }

    long approvedBase(String digestHex) throws Exception {
        remote.manifests.put(REGISTRY + "/base/ubuntu-jammy@sha256:" + digestHex,
            new ToolchainRemoteStore.ManifestInfo("sha256:" + digestHex, "application/vnd.oci.image.manifest.v1+json",
                "sha256:" + "c".repeat(64), "linux", "amd64", Map.of()));
        var view = materials.register(new ToolchainMaterialService.MaterialForm("BASE_IMAGE", "ubuntu", "22.04", "linux", "amd64",
            null, null, REGISTRY + "/base/ubuntu-jammy@sha256:" + digestHex, null, "base 등록"), operator(10));
        materials.approve(view.id(), "검토 완료", approver(20));
        return view.id();
    }

    Materials gradleMaterials(String jdkVersion) throws Exception {
        long jdk = approvedRaw("JDK", "temurin", jdkVersion, "jdk/jdk-" + jdkVersion + ".tar.gz", ("jdk " + jdkVersion).getBytes());
        long tool = approvedRaw("GRADLE_DIST", "gradle", "8.5", "gradle/gradle-8.5-bin.zip", "gradle 8.5".getBytes());
        long base = approvedBase("b".repeat(64));
        return new Materials(jdk, tool, base);
    }

    ToolchainCatalogService.Selection selection(String family, Materials m) {
        return new ToolchainCatalogService.Selection(family, null, m.jdk(), m.tool(), m.base());
    }

    ToolchainProvisioningService.ToolchainRequestView request(long project, ToolchainCatalogService.Selection selection, String key,
                                                              SecurityUserDetails actor) {
        var plan = catalog.preview(project, selection, actor);
        return provisioning.request(project, new ToolchainProvisioningService.RequestForm(selection, plan.planHash(), plan.generation(),
            key, "빌드 환경 준비"), actor);
    }

    static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    // ---- stubs ---------------------------------------------------------------------------------------------------

    /** 중앙 factory GitLab stub. trigger 횟수를 세고, 성공 pipeline·attestation 을 "정직하게" 만든다(시험이 일부를 위조). */
    final class FakeFactory implements ToolchainFactoryGateway {
        final Map<String, String> files = new ConcurrentHashMap<>();
        final AtomicInteger triggers = new AtomicInteger();
        final AtomicLong ids = new AtomicLong(500);
        final Map<Long, Pipeline> pipelines = new ConcurrentHashMap<>();
        final Map<Long, Map<String, String>> variables = new ConcurrentHashMap<>();
        final Map<Long, List<Job>> jobs = new ConcurrentHashMap<>();
        final Map<Long, String> artifacts = new ConcurrentHashMap<>();
        /** "OK" | "LOST_CREATED"(만들고 응답 유실) | "LOST_NOT_CREATED" | "REJECT" */
        volatile String triggerMode = "OK";
        /** trigger 직후 pipeline 상태. "success" 면 바로 완료된 것으로 본다. */
        volatile String pipelineStatus = "success";
        /** factory 프로젝트의 pipeline 변수 최소 역할(GitLab 설정). */
        volatile String minimumRole = "maintainer";
        /** attestation·registry 를 만드는 방법을 시험이 바꿀 수 있다. */
        java.util.function.Consumer<Map<String, Object>> tamper = a -> {};

        @Override
        public long trigger(long projectId, String ref, Map<String, String> vars) throws Exception {
            triggers.incrementAndGet();
            if ("REJECT".equals(triggerMode)) throw new TriggerRejectedException("HTTP 403");
            if ("LOST_NOT_CREATED".equals(triggerMode)) throw new java.net.http.HttpTimeoutException("timeout");
            long id = ids.incrementAndGet();
            long jobId = id * 10;
            pipelines.put(id, new Pipeline(id, projectId, pipelineStatus, ref, COMMIT, "api", Instant.now().toString()));
            variables.put(id, Map.copyOf(vars));
            jobs.put(id, List.of(new Job(jobId, "toolchain-build", "success".equals(pipelineStatus) ? "success" : pipelineStatus, COMMIT, false)));
            produce(id, jobId, vars);
            if ("LOST_CREATED".equals(triggerMode)) throw new java.io.IOException("connection reset");
            return id;
        }

        /** factory 가 정직하게 만들었을 때의 attestation 과 registry 상태. */
        void produce(long pipelineId, long jobId, Map<String, String> vars) {
            String family = vars.get("TOOLCHAIN_FAMILY"), spec = vars.get("TOOLCHAIN_SPEC_HASH"), tag = vars.get("TOOLCHAIN_IMAGE_TAG");
            // 실제 빌드처럼 재현되지 않는다: 시도(tag)마다 digest 가 다르다.
            String manifest = "sha256:" + ToolchainSpec.sha256("manifest-" + tag), config = "sha256:" + ToolchainSpec.sha256("config-" + tag);
            List<Map<String, String>> mats = new ArrayList<>();
            for (String role : List.of("base", "jdk", "tool")) {
                String[] parts = vars.get("TOOLCHAIN_" + role.toUpperCase(Locale.ROOT) + "_MATERIAL").split(":");
                mats.add(Map.of("role", role, "id", parts[0], "sha256", parts[1]));
            }
            String materialHash = ToolchainSpec.sha256("base=" + mats.get(0).get("id") + ":" + mats.get(0).get("sha256") + "\n"
                + "jdk=" + mats.get(1).get("id") + ":" + mats.get(1).get("sha256") + "\n"
                + "tool=" + mats.get(2).get("id") + ":" + mats.get(2).get("sha256") + "\n");
            String toolOut = switch (family) {
                case "MAVEN" -> "Apache Maven " + vars.get("TOOLCHAIN_TOOL_VERSION") + " (abc)\nMaven home: /opt/maven";
                case "GRADLE" -> "\n------\nGradle " + vars.get("TOOLCHAIN_TOOL_VERSION") + "\n------";
                case "NODE" -> vars.get("TOOLCHAIN_TOOL_VERSION");
                case "JDK" -> "javac " + vars.get("TOOLCHAIN_JDK_VERSION");
                case "JAVA_RUNTIME" -> "openjdk version \"" + vars.get("TOOLCHAIN_JDK_VERSION") + "\" 2024-01-16";
                default -> "Server version: Apache Tomcat/" + vars.get("TOOLCHAIN_TOOL_VERSION") + "\nServer number: x";
            };
            Map<String, Object> attestation = new LinkedHashMap<>();
            attestation.put("schemaVersion", "1"); attestation.put("attemptId", vars.get("TOOLCHAIN_ATTEMPT_ID"));
            attestation.put("family", family); attestation.put("specHash", spec); attestation.put("recipeHash", vars.get("TOOLCHAIN_RECIPE_HASH"));
            attestation.put("materialHash", materialHash); attestation.put("materials", mats);
            attestation.put("pipelineId", String.valueOf(pipelineId)); attestation.put("jobId", String.valueOf(jobId));
            attestation.put("commitSha", COMMIT);
            Map<String, Object> image = new LinkedHashMap<>();
            image.put("repository", IMAGE_REPOSITORY); image.put("tag", tag); image.put("manifestDigest", manifest);
            image.put("configDigest", config); image.put("platform", "linux/amd64");
            attestation.put("image", image);
            attestation.put("tools", "NODE".equals(family)
                ? Map.of("encoding", "base64", "node", b64("v" + vars.get("TOOLCHAIN_JDK_VERSION")), "manager", b64(toolOut))
                : Map.of("encoding", "base64", "java", b64("openjdk version \"" + vars.get("TOOLCHAIN_JDK_VERSION") + "\" 2024-01-16\nOpenJDK Runtime"),
                    "tool", b64(toolOut)));
            tamper.accept(attestation);
            artifacts.put(jobId, new ObjectMapper().writeValueAsString(attestation));
            if (!remote.tags.containsKey(IMAGE_REPOSITORY + ":" + tag)) remote.tags.put(IMAGE_REPOSITORY + ":" + tag, manifest);
            String label = "TOMCAT_RUNTIME".equals(family) || "JAVA_RUNTIME".equals(family) ? "deploy.runtime.spec-hash" : "deploy.toolchain.spec-hash";
            remote.manifests.putIfAbsent(IMAGE_REPOSITORY + "@" + manifest, new ToolchainRemoteStore.ManifestInfo(manifest,
                "application/vnd.oci.image.manifest.v1+json", config, "linux", "amd64", Map.of(label, spec)));
        }

        /** 재조정이 쓴 updated_after 기준 시각(paging 경로 사용 확인용). */
        volatile Instant lastSince;
        @Override public List<Pipeline> pipelinesSince(long projectId, String ref, Instant since) {
            lastSince = since;
            return recentPipelines(projectId, ref);
        }
        @Override public Pipeline pipeline(long projectId, long pipelineId) { return pipelines.get(pipelineId); }
        @Override public List<Pipeline> recentPipelines(long projectId, String ref) {
            return pipelines.values().stream().sorted(Comparator.comparingLong(Pipeline::id).reversed()).toList();
        }
        @Override public Map<String, String> pipelineVariables(long projectId, long pipelineId) { return variables.getOrDefault(pipelineId, Map.of()); }
        @Override public String pipelineVariablesMinimumRole(long projectId) { return minimumRole; }
        @Override public List<Job> jobs(long projectId, long pipelineId) { return jobs.getOrDefault(pipelineId, List.of()); }
        @Override public String artifact(long projectId, long jobId, String path, int max) { return artifacts.get(jobId); }
        @Override public String readFile(long projectId, String commit, String path) {
            return projectId == FACTORY_PROJECT && COMMIT.equals(commit) ? files.get(path) : null;
        }
    }

    /** 내부 RAW·registry stub. 실제 bytes 로 SHA-256 을 계산한다. */
    static final class FakeRemote implements ToolchainRemoteStore {
        final Map<String, byte[]> raw = new ConcurrentHashMap<>();
        final Map<String, String> tags = new ConcurrentHashMap<>();
        final Map<String, ManifestInfo> manifests = new ConcurrentHashMap<>();
        final java.util.Set<String> indexes = ConcurrentHashMap.newKeySet();
        volatile boolean registryDown;

        @Override public RawReadback readRaw(String repository, String path) throws Exception {
            NexusToolchainRemoteStore.assertRawLocation(repository, path);
            byte[] bytes = raw.get(repository + "/" + path);
            return bytes == null ? null : new RawReadback(sha256(bytes), bytes.length);
        }
        @Override public void assertInternalRepository(String repository) {
            if (repository == null || !repository.startsWith(REGISTRY + "/"))
                throw new IllegalArgumentException("허용된 내부 registry(" + REGISTRY + ")의 이미지만 사용할 수 있습니다.");
        }
        @Override public String tagDigest(String repository, String tag) throws Exception {
            if (registryDown) throw new java.net.ConnectException("registry down");
            return tags.get(repository + ":" + tag);
        }
        @Override public ManifestInfo inspect(String repository, String digest) throws Exception {
            if (registryDown) throw new java.net.ConnectException("registry down");
            assertInternalRepository(repository);
            if (indexes.contains(repository + "@" + digest)) throw new MultiPlatformIndexException();
            return manifests.get(repository + "@" + digest);
        }
    }

    static final class MutableClock extends Clock {
        volatile Instant now = Instant.parse("2026-11-21T00:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
        void advanceMinutes(long minutes) { now = now.plusSeconds(minutes * 60); }
        void advanceSeconds(long seconds) { now = now.plusSeconds(seconds); }
    }
}
