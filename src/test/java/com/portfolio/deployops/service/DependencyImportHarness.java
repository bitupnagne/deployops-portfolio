package com.portfolio.deployops.service;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.repository.ProjectRepository;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.ObjectMapper;

/** 실제 서비스(H2·MyBatis·FakeNexus HTTP) 조합. 권한·감사·설정만 대역이다. */
final class DependencyImportHarness implements AutoCloseable {
    static final Path PACKAGES = Path.of("src", "test", "resources", "dependency-package");
    /** 실제 Nexus 를 쓸 때 연결 정보. 비밀번호는 코드에 두지 않고 실행 시 파일에서 읽는다. */
    record External(String url, String user, String password, String repository, Path packages) {}
    final Path packages;
    static final long PROJECT = 1L, OTHER_PROJECT = 2L;
    final DependencyImportTestDb db;
    final FakeNexus nexus;
    final Map<String, String> settings = new ConcurrentHashMap<>();
    final Set<String> grants = ConcurrentHashMap.newKeySet();   // "userId:projectId:PERMISSION"
    final SystemSettingService settingService = mock(SystemSettingService.class);
    final AuditLogService audit = mock(AuditLogService.class);
    final ProjectPermissionService permissions = mock(ProjectPermissionService.class);
    final NexusMetadataService metadata;
    final NexusDependencyUploadService uploads;
    final NexusDependencyManifestService manifests = new NexusDependencyManifestService();
    final NexusDependencyImportPreflightService preflight;
    final NexusDependencyImportExecutor executor;
    final NexusDependencyImportReconciler reconciler;
    final NexusDependencyImportService service;
    final NexusDependencyCatalogService catalog;
    final NexusDependencyDeleteService deletes;

    DependencyImportHarness(Path temp) throws Exception { this(temp, null); }

    DependencyImportHarness(Path temp, External external) throws Exception {
        db = new DependencyImportTestDb("dep_import");
        nexus = external == null ? new FakeNexus("dep-hosted") : null;
        packages = external == null ? PACKAGES : external.packages();
        String repository = external == null ? "dep-hosted" : external.repository();
        settings.put("nexus.url", external == null ? nexus.base() : external.url());
        settings.put("nexus.user", external == null ? "" : external.user());
        settings.put("nexus.pass", external == null ? "" : external.password());
        settings.put("nexus.transfer.idle-seconds", "30");
        for (long project : new long[]{PROJECT, OTHER_PROJECT}) {
            settings.put("nexus.dependency." + project + ".repository", repository);
            settings.put("nexus.dependency." + project + ".format", "maven2");
            settings.put("nexus.dependency." + project + ".namespace", "");
        }
        when(settingService.get(anyString(), anyString())).thenAnswer(i -> settings.getOrDefault(i.getArgument(0), i.getArgument(1)));
        when(permissions.hasPermission(any(), anyLong(), any(ProjectPermissionType.class))).thenAnswer(i -> {
            SecurityUserDetails user = i.getArgument(0);
            return user != null && ("SUPER_ADMIN".equals(user.getRole())
                || grants.contains(user.getId() + ":" + i.getArgument(1) + ":" + i.getArgument(2)));
        });
        // 명시 권한: 역할(SUPER_ADMIN 포함)로 암묵 부여하지 않는다.
        when(permissions.hasExplicitPermission(any(), anyLong(), any(ProjectPermissionType.class))).thenAnswer(i -> {
            SecurityUserDetails user = i.getArgument(0);
            return user != null && grants.contains(user.getId() + ":" + i.getArgument(1) + ":" + i.getArgument(2));
        });
        doAnswer(i -> {
            SecurityUserDetails user = i.getArgument(0);
            if (!("SUPER_ADMIN".equals(user.getRole()) || grants.contains(user.getId() + ":" + i.getArgument(1) + ":" + i.getArgument(2))))
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN, "denied");
            return null;
        }).when(permissions).assertPermission(any(), anyLong(), any(ProjectPermissionType.class));
        var projects = mock(ProjectRepository.class);
        when(projects.findById(anyLong())).thenAnswer(i -> Optional.of(Project.builder().id(i.getArgument(0)).build()));
        when(projects.findAll()).thenReturn(List.of(Project.builder().id(PROJECT).name("project-a").build(),
            Project.builder().id(OTHER_PROJECT).name("project-b").build()));
        when(settingService.getCategory("nexus-project-repositories")).thenAnswer(i -> {
            Map<String, String> out = new TreeMap<>();
            settings.forEach((k, v) -> { if (k.startsWith("nexus.dependency.") && k.endsWith(".repository")) out.put(k, v); });
            return out;
        });
        metadata = new NexusMetadataService(new ObjectMapper(), settingService);
        uploads = new NexusDependencyUploadService(db.uploads, db.guard, projects, metadata, settingService, db.transaction,
            temp.resolve("uploads").toString());
        preflight = new NexusDependencyImportPreflightService(db.imports, metadata);
        executor = new NexusDependencyImportExecutor(db.imports, db.uploads, uploads, preflight, db.guard, db.transaction, audit);
        reconciler = new NexusDependencyImportReconciler(db.imports, preflight, metadata, executor, db.transaction, audit);
        service = new NexusDependencyImportService(db.imports, db.uploads, uploads, manifests, preflight, executor, permissions,
            db.guard, settingService, db.transaction, audit);
        catalog = new NexusDependencyCatalogService(metadata, uploads, db.imports, permissions, projects, settingService);
        deletes = new NexusDependencyDeleteService(db.deletes, db.imports, db.uploads, catalog, metadata, permissions, db.guard,
            settingService, db.transaction, audit);
    }

    static SecurityUserDetails user(long id, UserRole role) {
        var user = new User();
        user.setId(id); user.setLoginId("qa-" + id); user.setName("QA" + id); user.setRole(role); user.setActive(true);
        user.setPassword("TEST_HASH_ONLY");
        return new SecurityUserDetails(user);
    }

    SecurityUserDetails operator(long id) {
        grants.add(id + ":" + PROJECT + ":CI_VARIABLE_MANAGE"); grants.add(id + ":" + PROJECT + ":PROJECT_VIEW");
        return user(id, UserRole.OPERATOR);
    }
    SecurityUserDetails approver(long id) {
        grants.add(id + ":" + PROJECT + ":DEPENDENCY_IMPORT_APPROVE"); grants.add(id + ":" + PROJECT + ":PROJECT_VIEW");
        grants.add(id + ":" + PROJECT + ":DEPENDENCY_DELETE_APPROVE");
        return user(id, UserRole.APPROVER);
    }

    static String manifest(String name) throws Exception { return Files.readString(PACKAGES.resolve(name).resolve("manifest.json")); }
    String manifestOf(String name) throws Exception { return Files.readString(packages.resolve(name).resolve("manifest.json")); }

    /** 브라우저가 하는 일: item 마다 세션을 열고 패키지 repository/ 아래 원본 bytes 를 청크로 보낸다. */
    void receive(String batchId, String packageName, SecurityUserDetails actor) throws Exception {
        for (var item : db.imports.items(batchId)) {
            var session = service.itemUpload(PROJECT, batchId, item.getId(), actor);
            byte[] bytes = Files.readAllBytes(packages.resolve(packageName).resolve("repository").resolve(item.getTargetPath()));
            uploads.chunk(session.getId(), PROJECT, actor.getId(), 0, bytes.length, new ByteArrayInputStream(bytes));
        }
    }

    /** 수신·분석·승인 요청·다른 승인자 승인까지. 실행은 호출자가 동기 executeApproved 로 한다. */
    NexusDependencyImportService.ImportView approved(String packageName, SecurityUserDetails requester, SecurityUserDetails approver) throws Exception {
        var view = service.create(PROJECT, manifestOf(packageName), requester);
        receive(view.batchId(), packageName, requester);
        var report = service.finalizeReception(PROJECT, view.batchId(), requester);
        if (!"READY_FOR_APPROVAL".equals(report.batch().status()))
            throw new AssertionError("expected READY_FOR_APPROVAL but " + report.batch().status() + " " + report.batch().message());
        service.requestApproval(PROJECT, view.batchId(), report.batch().manifestHash(), "QA 반입", requester);
        approveWithoutRunning(view.batchId(), approver);
        return service.get(PROJECT, view.batchId(), requester);
    }

    /** 승인 후 백그라운드 실행 대신 시험이 executeApproved 를 동기로 부르도록 실행기를 잠시 멈춘다. */
    void approveWithoutRunning(String batchId, SecurityUserDetails approver) throws Exception {
        var batch = db.imports.findBatch(batchId);
        var blocker = new java.util.concurrent.CountDownLatch(1);
        executor.submitTask("block:" + batchId, () -> { try { blocker.await(); } catch (InterruptedException ignored) { } });
        try { service.approve(PROJECT, batchId, batch.getPreflightHash(), approver); }
        finally {
            // remove the queued background run: the test drives the executor synchronously
            cancelQueued(batchId);
            blocker.countDown();
            awaitIdle("block:" + batchId);
        }
    }

    @SuppressWarnings("unchecked")
    private void cancelQueued(String key) {
        var tasks = (Map<String, java.util.concurrent.Future<?>>) org.springframework.test.util.ReflectionTestUtils.getField(executor, "tasks");
        var future = tasks.remove(key);
        if (future != null) future.cancel(false);
    }

    void awaitIdle(String key) throws InterruptedException {
        for (int i = 0; i < 500 && executor.running(key); i++) Thread.sleep(10);
    }

    /** 백그라운드 실행(승인 후 submit·재시도·재개)이 끝날 때까지 기다린다. */
    void awaitBatch(String batchId) throws InterruptedException {
        for (int i = 0; i < 1000; i++) {
            String status = db.batchStatus(batchId);
            if (!executor.running(batchId) && !"APPROVED".equals(status) && !"PUBLISHING".equals(status)) return;
            Thread.sleep(10);
        }
        throw new AssertionError("batch did not settle: " + db.batchStatus(batchId));
    }

    @Override public void close() { executor.stop(); uploads.stop(); if (nexus != null) nexus.close(); }
}
