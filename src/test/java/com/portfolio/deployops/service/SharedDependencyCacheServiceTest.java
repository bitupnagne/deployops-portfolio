package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.repository.*;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

class SharedDependencyCacheServiceTest {
    final NexusDependencyImportRepository imports = mock(NexusDependencyImportRepository.class);
    final NexusDependencyUploadService uploads = mock(NexusDependencyUploadService.class);
    final NexusMetadataService nexus = mock(NexusMetadataService.class);
    final ProjectPermissionService permissions = mock(ProjectPermissionService.class);
    final ToolchainCatalogRepository toolchains = mock(ToolchainCatalogRepository.class);
    final ExecutionGuardRepository guard = mock(ExecutionGuardRepository.class);
    final SystemSettingService settings = mock(SystemSettingService.class);
    final AuditLogService audit = mock(AuditLogService.class);
    final SharedDependencyOciStore store = mock(SharedDependencyOciStore.class);
    final String builder = "registry.internal:5000/builders@sha256:" + "a".repeat(64);
    final SecurityUserDetails admin = ToolchainHarness.user(10, UserRole.SUPER_ADMIN);
    final AtomicInteger publications = new AtomicInteger();
    final AtomicBoolean published = new AtomicBoolean();
    final Map<String, byte[]> payloads = new HashMap<>();
    SharedDependencyCacheRepository repository;
    JdbcTemplate jdbc;
    SharedDependencyCacheService service;
    NexusDependencyImportBatch batch;
    List<NexusDependencyImportItem> items;

    @BeforeEach void setup() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:shared-cache-" + System.nanoTime()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "");
        try (var connection = source.getConnection()) {
            ScriptUtils.executeSqlScript(connection, new FileSystemResource("src/main/resources/db/migration/V62__shared_dependency_oci_cache.sql"));
        }
        jdbc = new JdbcTemplate(source);
        repository = new SharedDependencyCacheRepository(jdbc);
        when(settings.get(anyString(), anyString())).thenAnswer(i -> i.getArgument(1));
        when(guard.lockSingleton()).thenReturn(1);
        when(nexus.dependencyBaseUrl()).thenReturn("http://nexus.internal:8081");
        when(nexus.runnerMavenBaseUrl()).thenReturn("http://nexus.internal:8081");
        when(uploads.importBinding(anyLong(), eq("maven2"))).thenReturn(new NexusDependencyUploadService.Binding("common", "maven2", ""));
        when(uploads.importBindingGeneration(anyLong(), eq("maven2"))).thenAnswer(i -> ToolchainSpec.sha256("binding-" + i.getArgument(0)));
        var image = new ToolchainImage();
        image.setImageRepository("registry.internal:5000/builders"); image.setManifestDigest("sha256:" + "a".repeat(64));
        image.setPlatform("linux/amd64"); image.setFamily("GRADLE");
        when(toolchains.images()).thenReturn(List.of(image));
        when(store.writerConfig()).thenReturn(new SharedDependencyOciStore.WriterConfig(true, true,
            "registry.internal:5000/cache", "cache-hosted", true, true));
        when(store.repository(anyString())).thenAnswer(i -> "registry.internal:5000/cache/s-" + ToolchainSpec.sha256(i.getArgument(0)).substring(0,24));
        doCallRealMethod().when(store).descriptor(any(),anyString(),any());
        doAnswer(i -> { var item=(NexusDependencyImportItem)i.getArgument(1); Files.write((Path)i.getArgument(2),payloads.get(item.getTargetPath()));return null; })
            .when(store).download(any(),any(),any(),any());
        doAnswer(i -> {publications.incrementAndGet();published.set(true);return null;}).when(store).publishManifest(anyString(),anyString(),any(),any());
        when(store.verify(any(),anyBoolean(),any())).thenAnswer(i -> published.get());
        service = new SharedDependencyCacheService(repository,imports,uploads,nexus,permissions,mock(DeployComponentRepository.class),
            toolchains,guard,settings,audit,new TransactionTemplate(new DataSourceTransactionManager(source)),store);
        items = new ArrayList<>();
        for (String extension : List.of("jar","pom")) {
            var item = new NexusDependencyImportItem();
            item.setTargetPath("com/acme/demo/1.0/demo-1.0." + extension);
            byte[] bytes=(extension.equals("jar")?"original approved jar":"<project>original POM</project>").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            payloads.put(item.getTargetPath(),bytes);
            item.setSizeBytes(bytes.length); item.setSha256(SharedDependencyPack.digest(bytes)); item.setRemoteSha256(item.getSha256());
            item.setStatus("COMPLETED"); item.setChecksumStatus("VERIFIED"); item.setCoordGroup("com.acme");
            item.setCoordArtifact("demo"); item.setCoordVersion("1.0"); item.setCoordClassifier(""); item.setCoordExtension(extension);
            item.setItemRole(extension.equals("pom")?"POM":"ARTIFACT"); item.setOrigins("m2"); items.add(item);
        }
        batch = new NexusDependencyImportBatch();
        batch.setId("approved-batch"); batch.setProjectId(1L); batch.setCreatedById(1L); batch.setRequesterId(1L); batch.setApproverId(2L);
        batch.setApprovedAt(LocalDateTime.now()); batch.setApprovedPreflightHash("b".repeat(64)); batch.setStatus("COMPLETED");
        batch.setServerStatus("COMPLETE"); batch.setRepositoryFormat("maven2"); batch.setRepositoryName("common");
        batch.setNexusBaseUrl("http://nexus.internal:8081"); batch.setPathNamespace(""); batch.setFileCount(items.size());
        batch.setTotalBytes(items.stream().mapToLong(NexusDependencyImportItem::getSizeBytes).sum());
        batch.setManifestHash(NexusDependencyManifestService.manifestHash(items.stream().map(i -> new NexusDependencyManifestService.InventoryItem(
            i.getTargetPath(),i.getSizeBytes(),i.getSha256(),new NexusDependencyManifestService.Coordinates(i.getCoordGroup(),i.getCoordArtifact(),i.getCoordVersion(),i.getCoordClassifier(),i.getCoordExtension()),i.getItemRole(),List.of("m2"))).toList()));
        when(imports.findBatch(batch.getId())).thenReturn(batch); when(imports.items(batch.getId())).thenReturn(items);
    }
    @AfterEach void stop() { service.stop(); }

    void sharedScope() {
        service.configureScope(new SharedDependencyCacheService.ScopeForm("approved-common","common",
            "http://nexus.internal:8081/repository/common/",List.of(1L,2L),"explicit common read authority"),admin);
    }
    void select(long project,String scope) {
        service.bind(project,new SharedDependencyCacheService.BindingForm(null,batch.getId(),scope,"select successful approved receipt"),admin);
    }
    SharedDependencyCacheService.CachePlan plan(long project) { return service.plan(project,null,builder,"linux/amd64"); }
    void ready(String key) throws Exception {
        awaitState(key, "READY", false);
    }

    void awaitState(String key, String status, boolean released) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(System.nanoTime()<deadline) {
            var value=repository.entry(key);
            if(value!=null&&status.equals(value.state())&&(!released||value.leaseOwner()==null))return;
            Thread.sleep(20);
        }
        var value=repository.entry(key);
        assertThat(value).as("cache state after publication").extracting(SharedDependencyCacheRepository.Entry::state).isEqualTo(status);
        if(released)assertThat(value.leaseOwner()).isNull();
    }

    @Test void explicitCommonMembersReuseOneContentKeyAcrossProjectsAndPublishOnce() throws Exception {
        sharedScope(); select(1,"approved-common"); select(2,"approved-common");
        var first=plan(1); var second=plan(2);
        assertThat(first.cacheKey()).isEqualTo(second.cacheKey()); assertThat(first.state()).isEqualTo("MISS");
        var pool=Executors.newFixedThreadPool(6);
        try { var tasks=new ArrayList<Future<?>>(); for(int n=0;n<12;n++)tasks.add(pool.submit(()->service.request(first)));for(var task:tasks)task.get(10,TimeUnit.SECONDS); }
        finally { pool.shutdownNow(); }
        ready(first.cacheKey());
        assertThat(plan(2).state()).isEqualTo("HIT"); assertThat(plan(2).descriptor().reference()).contains("@sha256:");
        assertThat(publications).hasValue(1);
    }

    @Test void aWrongReadEndpointNamesTheExpectedAddress() {
        // r19 O-e: 거절 문구에 넣어야 할 읽기 주소를 보여 준다.
        assertThatThrownBy(() -> service.configureScope(new SharedDependencyCacheService.ScopeForm("approved-common","common",
            "http://nexus.internal:8081/repository/other/",List.of(1L,2L),"explicit common read authority"),admin))
            .hasMessageContaining("http://nexus.internal:8081/repository/common/ 를 넣으세요")
            .hasMessageContaining("입력: http://nexus.internal:8081/repository/other/");
    }
    @Test void cacheLargerThanTheDefaultGitlabArtifactLimitIsFlaggedInThePlan() {
        sharedScope(); select(1,"approved-common");
        assertThat(plan(1).message()).doesNotContain("artifact");
        batch.setTotalBytes(150L*1024*1024);
        var large=plan(1);
        assertThat(large.state()).isEqualTo("MISS");
        assertThat(large.message()).contains("GitLab artifact").contains("100");
    }

    @Test void nonMemberAndUnapprovedOrChangedReceiptCannotSelectOrUseCache() {
        sharedScope();
        assertThatThrownBy(()->select(3,"approved-common")).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        batch.setStatus("PARTIAL"); assertThatThrownBy(()->select(1,"approved-common")).isInstanceOf(RuntimeException.class);
        batch.setStatus("COMPLETED"); select(1,"approved-common");
        items.getFirst().setSha256("f".repeat(64)); items.getFirst().setRemoteSha256("f".repeat(64));
        assertThat(plan(1).cacheKey()).isNull(); assertThat(plan(1).descriptor()).isNull();
        assertThat(publications).hasValue(0);
    }

    @Test void liveCacheProtectsDeletionUntilExplicitScopeInvalidation() throws Exception {
        sharedScope(); select(1,"approved-common");var planned=plan(1);service.request(planned);ready(planned.cacheKey());
        assertThatThrownBy(()->service.assertDeletionAllowed("common",List.of(items.getFirst().getTargetPath())))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        service.invalidate("approved-common","approved deletion requires invalidating retained cache",admin);
        assertThatCode(()->service.assertDeletionAllowed("common",List.of(items.getFirst().getTargetPath()))).doesNotThrowAnyException();
        assertThat(plan(1).descriptor()).isNull();assertThat(plan(1).cacheKey()).isNull();
    }

    @Test void deletionAlreadyDispatchedBlocksNewCacheReference() {
        sharedScope();select(1,"approved-common");var planned=plan(1);
        when(guard.dependencyWritesInProgress()).thenReturn(1L);
        assertThatThrownBy(()->service.request(planned)).isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(repository.entry(planned.cacheKey())).isNull();assertThat(publications).hasValue(0);
    }

    @Test void lostManifestResponseIsVerifiedWithoutPublishingAgain() throws Exception {
        sharedScope();select(1,"approved-common");
        doAnswer(i->{publications.incrementAndGet();published.set(true);throw new java.io.IOException("lost response");})
            .when(store).publishManifest(anyString(),anyString(),any(),any());
        var planned=plan(1);service.request(planned);
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while(System.nanoTime()<deadline&& (repository.entry(planned.cacheKey())==null||!"VERIFY_REQUIRED".equals(repository.entry(planned.cacheKey()).state())))Thread.sleep(20);
        service.reconcile(planned.cacheKey());ready(planned.cacheKey());assertThat(publications).hasValue(1);
    }

    @Test void changedMemberRepositoryBindingRevokesReuseWithoutTrustingScopeNameClaim() {
        sharedScope();select(1,"approved-common");
        when(uploads.importBindingGeneration(1L,"maven2")).thenReturn("changed-generation");
        assertThat(plan(1).cacheKey()).isNull();assertThat(plan(1).descriptor()).isNull();
    }

    @Test void absentManifestClearsUncertaintyWithoutRepeatingAPut() throws Exception {
        sharedScope(); select(1,"approved-common");
        doThrow(new java.io.IOException("fixture lost connection before manifest commit"))
            .when(store).publishManifest(anyString(),anyString(),any(),any());
        var planned=plan(1);
        service.request(planned);
        awaitState(planned.cacheKey(),"VERIFY_REQUIRED",true);
        service.reconcile(planned.cacheKey());
        assertThat(repository.entry(planned.cacheKey()).state()).isEqualTo("VERIFY_REQUIRED");
        jdbc.update("UPDATE dependency_cache_entry SET updated_at=? WHERE cache_key=?",LocalDateTime.now().minusMinutes(3),planned.cacheKey());
        service.reconcile(planned.cacheKey());
        assertThat(repository.entry(planned.cacheKey()).state()).isEqualTo("FAILED");
        assertThat(repository.uncertainWrites("approved-common")).isZero();
        verify(store,times(1)).publishManifest(anyString(),anyString(),any(),any());
    }

    @Test void inconclusiveRegistryReadCannotStartPublication() throws Exception {
        sharedScope(); select(1,"approved-common");
        when(store.verify(any(),anyBoolean(),any())).thenThrow(new java.io.IOException("fixture proxy 404"));
        var planned=plan(1);
        service.request(planned);
        awaitState(planned.cacheKey(),"FAILED",true);
        verify(store,never()).uploadBlobs(anyString(),any(),any());
        verify(store,never()).publishManifest(anyString(),anyString(),any(),any());
        assertThat(repository.uncertainWrites("approved-common")).isZero();
    }

    @Test void nextApprovedBuildCanRequeueFailedCacheAfterCooldown() throws Exception {
        sharedScope(); select(1,"approved-common");
        doThrow(new java.io.IOException("fixture preflight failure")).doNothing().when(store).assertWriterPolicy();
        var planned=plan(1);
        service.request(planned);
        awaitState(planned.cacheKey(),"FAILED",true);
        assertThat(service.request(plan(1)).state()).isEqualTo("FAILED");
        jdbc.update("UPDATE dependency_cache_entry SET updated_at=? WHERE cache_key=?",LocalDateTime.now().minusMinutes(3),planned.cacheKey());
        service.request(plan(1));
        ready(planned.cacheKey());
        assertThat(publications).hasValue(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM dependency_cache_asset_ref WHERE cache_key=?",Integer.class,planned.cacheKey()))
            .isEqualTo(items.size());
    }

    @Test void reselectingPrivateScopeAfterBindingChangeAdvancesGeneration() {
        select(1,null);
        var before=plan(1);
        when(uploads.importBindingGeneration(1L,"maven2")).thenReturn("changed-generation");
        assertThat(plan(1).cacheKey()).isNull();
        select(1,null);
        var after=plan(1);
        assertThat(after.scopeId()).isEqualTo(before.scopeId());
        assertThat(after.scopeGeneration()).isEqualTo(before.scopeGeneration()+1);
        assertThat(after.cacheKey()).isNotNull().isNotEqualTo(before.cacheKey());
    }

    @Test void invalidationCannotDropTheMaintenanceFenceDuringAnInFlightRegistryWrite() throws Exception {
        sharedScope();select(1,"approved-common");
        var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        doAnswer(i->{entered.countDown();if(!release.await(5,TimeUnit.SECONDS))throw new java.io.IOException("test bound");return null;})
            .when(store).uploadBlobs(anyString(),any(),any());
        var planned=plan(1);service.request(planned);
        assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
        try {
            assertThat(repository.entry(planned.cacheKey()).state()).isEqualTo("PUBLISHING");
            assertThatThrownBy(()->service.invalidate("approved-common","must wait for writer acknowledgement",admin))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        } finally {release.countDown();}
        ready(planned.cacheKey());
    }
}
