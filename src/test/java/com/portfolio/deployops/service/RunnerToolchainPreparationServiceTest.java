package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.repository.*;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

class RunnerToolchainPreparationServiceTest {
    private final ProjectRepository projects = mock(ProjectRepository.class);
    private final ServerRepository servers = mock(ServerRepository.class);
    private final GitlabService gitlab = mock(GitlabService.class);
    private final AgentDispatchService dispatch = mock(AgentDispatchService.class);
    private final AgentQueueService queue = mock(AgentQueueService.class);
    private final SystemSettingService settings = mock(SystemSettingService.class);
    private final AuditLogService audit = mock(AuditLogService.class);
    private final RunnerToolchainAvailabilityRepository evidence = mock(RunnerToolchainAvailabilityRepository.class);
    private final ObjectMapper json = new ObjectMapper();
    private RunnerToolchainPreparationService service;
    private final ToolchainVerificationService.VerifiedToolchain image = new ToolchainVerificationService.VerifiedToolchain(
        "a".repeat(64), "GRADLE", "registry.internal:5000/builders", "spec-tag", "sha256:" + "b".repeat(64),
        "sha256:" + "c".repeat(64), "linux/amd64", "d".repeat(64), "e".repeat(64), Map.of(), 1, 2, "f".repeat(40));

    @BeforeEach void setup() throws Exception {
        service = new RunnerToolchainPreparationService(projects, servers, gitlab, dispatch, queue, settings, audit, evidence);
        when(projects.findById(1L)).thenReturn(Optional.of(Project.builder().id(1L).gitlabProjectId(100L).active(true).build()));
        when(gitlab.resolveAccessToken(null, AutomaticDispatchService.SYSTEM_ACTOR)).thenReturn("test-bot-token");
        when(gitlab.getProjectRunners("test-bot-token", null, 100L, GitlabCiContract.runnerTag())).thenReturn(List.of(runner(7), runner(8)));
        for (long id : List.of(7L, 8L)) {
            when(gitlab.getRunnerDetails("test-bot-token", null, id)).thenReturn(runner(id));
            when(gitlab.getRunnerManagers("test-bot-token", null, id)).thenReturn(List.of(Map.of("system_id", "s_managerA", "status", "online")));
            when(servers.findById(id + 10)).thenReturn(Optional.of(Server.builder().id(id + 10).name("host")
                .serverType(ServerType.RUNNER).agentBindingId("binding-" + id).build()));
            when(queue.status(id + 10)).thenReturn(Map.of("connected", true, "registrationState", "ACTIVE"));
        }
        when(settings.get("toolchain.runner.bindings", "[]")).thenReturn("[{\"runnerId\":7,\"serverId\":17,\"agentBindingId\":\"binding-7\"},{\"runnerId\":8,\"serverId\":18,\"agentBindingId\":\"binding-8\"}]");
        when(dispatch.execute(any(), anyList(), any(), eq(false), anyInt())).thenAnswer(i -> response(i.getArgument(2), true));
    }

    private Map<String, Object> runner(long id) {
        return Map.of("id", id, "online", true, "paused", false, "accessLevel", "ref_protected",
            "tagList", List.of(GitlabCiContract.runnerTag()));
    }

    private RemoteCommandResult response(byte[] body, boolean valid) {
        var request = json.readTree(body);
        String out = json.writeValueAsString(Map.ofEntries(Map.entry("schemaVersion", 1), Map.entry("ready", true),
            Map.entry("runnerId", request.path("runnerId").asLong()), Map.entry("reference", image.reference()),
            Map.entry("configDigest", valid ? image.configDigest() : "sha256:" + "9".repeat(64)),
            Map.entry("platform", image.platform()), Map.entry("daemonId", "daemon-A"),
            Map.entry("runnerConfigHash", "0".repeat(64)), Map.entry("pullPolicy", "never"),
            Map.entry("probePullPolicy", "never"), Map.entry("managerSystemId", "s_managerA"), Map.entry("nonce", request.path("nonce").asText())));
        return new RemoteCommandResult(0, out, "", "agent", LocalDateTime.now(), LocalDateTime.now(), 1);
    }

    @Test void everyRunnableRunnerNeedsRealAgentProofAndEvidence() {
        assertThat(service.prepare(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PREPARED);
        var captured = ArgumentCaptor.forClass(RunnerToolchainAvailability.class);
        verify(evidence, times(2)).save(captured.capture());
        assertThat(captured.getAllValues()).extracting(RunnerToolchainAvailability::runnerId).containsExactly(7L, 8L);
        assertThat(captured.getAllValues()).allSatisfy(e -> {
            assertThat(e.daemonId()).isEqualTo("daemon-A");
            assertThat(e.reference()).isEqualTo(image.reference());
            assertThat(e.agentBindingId()).startsWith("binding-");
        });
    }

    @Test void oneUnmappedRunnableRunnerBlocksReadiness() {
        when(settings.get("toolchain.runner.bindings", "[]")).thenReturn("[{\"runnerId\":7,\"serverId\":17,\"agentBindingId\":\"binding-7\"}]");
        assertThat(service.prepare(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PENDING);
    }

    @Test void tagOnlyWrongConfigOrAgentFailureCannotProduceReady() {
        doAnswer(i -> response(i.getArgument(2), false)).when(dispatch).execute(any(), anyList(), any(), eq(false), anyInt());
        assertThat(service.prepare(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PENDING);
        verify(evidence, never()).save(any());
    }

    @Test void reenrolledAgentAndEmptyEligiblePoolFailClosed() throws Exception {
        when(queue.status(17L)).thenReturn(Map.of("connected", false, "registrationState", "ACTIVE"));
        assertThat(service.prepare(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PENDING);
        when(gitlab.getProjectRunners("test-bot-token", null, 100L, GitlabCiContract.runnerTag())).thenReturn(List.of());
        assertThat(service.prepare(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PENDING);
    }

    @Test void useTimeCheckNeverPullsAndCannotRelyOnOldStoredEvidence() {
        assertThat(service.verifyReady(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PREPARED);
        var payloads = ArgumentCaptor.forClass(byte[].class);
        verify(dispatch, times(2)).execute(any(), anyList(), payloads.capture(), eq(false), anyInt());
        assertThat(payloads.getAllValues()).allSatisfy(p -> assertThat(json.readTree(p).path("pull").asBoolean()).isFalse());
        doThrow(new AgentOutcomeUnknownException("unknown")).when(dispatch).execute(any(), anyList(), any(), eq(false), anyInt());
        assertThat(service.verifyReady(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PENDING);
    }

    @Test void multipleManagersUnderOneRunnerIdCannotBeCoveredByOneHost() throws Exception {
        when(gitlab.getRunnerManagers("test-bot-token", null, 7L)).thenReturn(List.of(
            Map.of("system_id", "s_managerA", "status", "online"), Map.of("system_id", "s_managerB", "status", "online")));
        assertThat(service.prepare(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PENDING);
        verifyNoInteractions(dispatch);
    }

    @Test void botTokenAndRemoteErrorDetailsNeverReachAgentPayloadEvidenceOrUserMessage() {
        assertThat(service.prepare(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PREPARED);
        var payloads = ArgumentCaptor.forClass(byte[].class);
        verify(dispatch, times(2)).execute(any(), anyList(), payloads.capture(), eq(false), anyInt());
        assertThat(payloads.getAllValues()).allSatisfy(p -> assertThat(new String(p, java.nio.charset.StandardCharsets.UTF_8))
            .doesNotContain("test-bot-token").doesNotContainIgnoringCase("password"));
        var saved = ArgumentCaptor.forClass(RunnerToolchainAvailability.class);
        verify(evidence, times(2)).save(saved.capture());
        assertThat(saved.getAllValues().toString()).doesNotContain("test-bot-token");

        doThrow(new IllegalStateException("registry login failed for token test-bot-token: secret-body"))
            .when(dispatch).execute(any(), anyList(), any(), eq(false), anyInt());
        var failed = service.prepare(image, 1L);
        assertThat(failed.status()).isEqualTo(RunnerToolchainPreparation.Status.PENDING);
        assertThat(failed.note()).doesNotContain("test-bot-token").doesNotContain("secret-body");
    }

    @Test void runnerBindingsAreSuperAdminOnly() {
        var operator = new com.portfolio.deployops.config.SecurityUserDetails(com.portfolio.deployops.domain.User.builder()
            .id(3L).loginId("op").name("op").password("TEST_HASH_ONLY").role(UserRole.OPERATOR).active(true).build());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.bindings(operator))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.updateBindings(List.of(), operator))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verify(settings, never()).saveAll(any(), any());
    }

    @Test void staleOrOfflineManagersAreIgnoredButTwoOnlineManagersStillBlock() throws Exception {
        when(gitlab.getRunnerManagers("test-bot-token", null, 7L)).thenReturn(List.of(
            Map.of("system_id", "s_managerA", "status", "online"), Map.of("system_id", "s_oldhost1", "status", "stale"),
            Map.of("system_id", "s_offline1", "status", "offline")));
        assertThat(service.prepare(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PREPARED);
        when(gitlab.getRunnerManagers("test-bot-token", null, 7L)).thenReturn(List.of(
            Map.of("system_id", "s_managerA", "status", "online"), Map.of("system_id", "s_managerB", "status", "online")));
        assertThat(service.prepare(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PENDING);
    }

    @Test void runnerInventoryIsFilteredByDeployTagSoAnUntaggedSharedRunnerIsNeverInspected() throws Exception {
        when(gitlab.getRunnerDetails("test-bot-token", null, 99L)).thenThrow(new IllegalArgumentException("HTTP 403"));
        assertThat(service.prepare(image, 1L).status()).isEqualTo(RunnerToolchainPreparation.Status.PREPARED);
        verify(gitlab, never()).getProjectRunners(anyString(), any(), anyLong());
        verify(gitlab, never()).getRunnerDetails(anyString(), any(), eq(99L));
    }

    @Test void missingHostRegistryAllowlistTellsTheAdministratorWhatToConfigure() throws Exception {
        doReturn(new RemoteCommandResult(0, "{\"ok\":false,\"error\":\"TOOLCHAIN_REGISTRY_ALLOWLIST_MISSING\"}", "", "agent",
            LocalDateTime.now(), LocalDateTime.now(), 1)).when(dispatch).execute(any(), anyList(), any(), eq(false), anyInt());
        var result = service.prepare(image, 1L);
        assertThat(result.status()).isEqualTo(RunnerToolchainPreparation.Status.PENDING);
        assertThat(result.note()).contains("toolchainRegistries").contains("Runner #7");
        verify(evidence, never()).save(any());
    }

    @Test void hostRefusalCodeIsShownEvenWhenHelperExitsNonZero() {
        // r17 D5: 실제 도우미는 실패 시 종료 코드 1 + {"ok":false,"error":CODE}. 예전에는 종료 코드만 보고 원인을 숨겼다.
        doReturn(new RemoteCommandResult(1, "{\"ok\": false, \"error\": \"TOOLCHAIN_PROBE_FAILED\"}\n", "", "agent",
            LocalDateTime.now(), LocalDateTime.now(), 1)).when(dispatch).execute(any(), anyList(), any(), eq(false), anyInt());
        var pending = service.prepare(image, 1L);
        assertThat(pending.status()).isEqualTo(RunnerToolchainPreparation.Status.PENDING);
        assertThat(pending.note()).contains("Runner #7", "TOOLCHAIN_PROBE_FAILED", "실행 확인");

        doReturn(new RemoteCommandResult(1, "{\"ok\": false, \"error\": \"TOOLCHAIN_FAMILY_UNSUPPORTED\"}", "", "agent",
            LocalDateTime.now(), LocalDateTime.now(), 1)).when(dispatch).execute(any(), anyList(), any(), eq(false), anyInt());
        var failed = service.prepare(image, 1L);
        assertThat(failed.status()).isEqualTo(RunnerToolchainPreparation.Status.FAILED);
        assertThat(failed.note()).contains("TOOLCHAIN_FAMILY_UNSUPPORTED", "갱신");

        doReturn(new RemoteCommandResult(1, "{\"ok\": false, \"error\": \"INFRASTRUCTURE_OPERATION_FAILED\"}", "", "agent",
            LocalDateTime.now(), LocalDateTime.now(), 1)).when(dispatch).execute(any(), anyList(), any(), eq(false), anyInt());
        assertThat(service.prepare(image, 1L).note()).contains("INFRASTRUCTURE_OPERATION_FAILED");
        verify(evidence, never()).save(any());
    }


    @Test void observationsAreReadableBySuperAdminOnly() {
        var row = new RunnerToolchainAvailability(1L, image.specHash(), 7L, 17L, "binding-7", "s_managerA", "daemon-A",
            image.reference(), image.configDigest(), image.platform(), "0".repeat(64), LocalDateTime.now());
        when(evidence.observations(1L, image.specHash())).thenReturn(List.of(row));
        var admin = new com.portfolio.deployops.config.SecurityUserDetails(com.portfolio.deployops.domain.User.builder()
            .id(1L).loginId("admin").name("admin").password("TEST_HASH_ONLY").role(UserRole.SUPER_ADMIN).active(true).build());
        assertThat(service.observations(1L, image.specHash(), admin)).containsExactly(row);
        var operator = new com.portfolio.deployops.config.SecurityUserDetails(com.portfolio.deployops.domain.User.builder()
            .id(3L).loginId("op").name("op").password("TEST_HASH_ONLY").role(UserRole.OPERATOR).active(true).build());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.observations(1L, image.specHash(), operator))
            .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test void durableObservationMigrationAndMapperRoundTripKeepManagerAndDaemonIdentity() throws Exception {
        var source = new org.springframework.jdbc.datasource.DriverManagerDataSource(
            "jdbc:h2:mem:runner-proof-" + System.nanoTime() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        try (var connection = source.getConnection()) {
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                new org.springframework.core.io.FileSystemResource("src/main/resources/db/migration/V61__runner_toolchain_availability.sql"));
        }
        var factory = new org.mybatis.spring.SqlSessionFactoryBean();
        factory.setDataSource(source);
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        factory.setConfiguration(configuration);
        var sessions = factory.getObject();
        sessions.getConfiguration().addMapper(RunnerToolchainAvailabilityRepository.class);
        var repository = new org.mybatis.spring.SqlSessionTemplate(sessions).getMapper(RunnerToolchainAvailabilityRepository.class);
        repository.save(new RunnerToolchainAvailability(1L, image.specHash(), 7L, 17L, "binding-7", "s_managerA",
            "daemon-A", image.reference(), image.configDigest(), image.platform(), "0".repeat(64), LocalDateTime.now()));
        repository.save(new RunnerToolchainAvailability(1L, image.specHash(), 7L, 17L, "binding-7", "s_managerB",
            "daemon-B", image.reference(), image.configDigest(), image.platform(), "1".repeat(64), LocalDateTime.now()));
        assertThat(repository.observations(1L, image.specHash())).singleElement().satisfies(observed -> {
            assertThat(observed.managerSystemId()).isEqualTo("s_managerB");
            assertThat(observed.daemonId()).isEqualTo("daemon-B");
            assertThat(observed.reference()).isEqualTo(image.reference());
        });
    }
}
