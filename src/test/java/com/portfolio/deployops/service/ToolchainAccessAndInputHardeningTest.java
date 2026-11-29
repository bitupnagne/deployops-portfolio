package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.deployops.domain.ToolchainMaterial;
import com.portfolio.deployops.domain.UserRole;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.dao.DuplicateKeyException;

/** 독립 review 반영: 입력 경로 조각·노출 범위·재확인 권한/빈도·재료 동시 등록(DB UNIQUE). */
class ToolchainAccessAndInputHardeningTest {

    @Test
    void dotSegmentsAreRejectedInRawRepositoryPathAndImageRepository() {
        for (String repository : List.of(".", "..", ".hidden"))
            assertThatThrownBy(() -> NexusToolchainRemoteStore.assertRawLocation(repository, "jdk/a.tar.gz"))
                .hasMessageContaining("RAW 저장소");
        for (String path : List.of("../x", "a/./b", "a/../b", "/abs"))
            assertThatThrownBy(() -> NexusToolchainRemoteStore.assertRawLocation("toolchain-raw", path)).hasMessageContaining("상대경로");
        var settings = Mockito.mock(SystemSettingService.class);
        Mockito.when(settings.get(Mockito.anyString(), Mockito.anyString())).thenAnswer(i ->
            "nexus.registry".equals(i.getArgument(0)) ? "registry.internal:5000" : i.getArgument(1));
        var store = new NexusToolchainRemoteStore(settings);
        for (String repository : List.of("registry.internal:5000/../base", "registry.internal:5000/./base", "registry.internal:5000/.x",
                "registry..internal:5000/base", "other.internal:5000/base"))
            assertThatThrownBy(() -> store.assertInternalRepository(repository)).isInstanceOf(IllegalArgumentException.class);
        store.assertInternalRepository("registry.internal:5000/deploy-toolchains/builders");
    }

    @Test
    void optionsHideMaterialLocationsAndFactoryCommitFromOrdinaryUsers() throws Exception {
        var h = new ToolchainHarness();
        h.gradleMaterials("1.8.0_402");
        String developer = h.catalog.options(ToolchainHarness.user(70, UserRole.DEVELOPER)).get("materials").toString();
        assertThat(developer).doesNotContain("toolchain-raw", "jdk/jdk-1.8.0_402.tar.gz", "/base/ubuntu-jammy@")
            .contains("1.8.0_402");
        assertThat(h.catalog.options(null).get("materials").toString()).doesNotContain("toolchain-raw");
        assertThat(h.catalog.options(h.operator(71)).get("materials").toString()).contains("toolchain-raw/jdk/jdk-1.8.0_402.tar.gz");
        assertThat(ToolchainCatalogService.canSeeLocations(ToolchainHarness.user(72, UserRole.DEVELOPER))).isFalse();
        assertThat(ToolchainCatalogService.canSeeLocations(h.approver(73))).isTrue();
        // GET /toolchains/factory-config 는 같은 기준으로 막는다.
        var controller = new com.portfolio.deployops.controller.ToolchainApiController(h.catalog, h.provisioning,
            new ToolchainReconciliationService(h.catalogRepository, h.provisioning), h.templates);
        assertThatThrownBy(() -> controller.factoryConfig(ToolchainHarness.user(74, UserRole.DEVELOPER))).hasMessageContaining("운영자");
        assertThat(controller.factoryConfig(h.approver(75)).getData().toString()).contains(ToolchainHarness.COMMIT);
    }

    @Test
    void reconcileNeedsCiManagePermissionIsRateLimitedAndRunsAsynchronously() throws Exception {
        var h = new ToolchainHarness();
        var m = h.gradleMaterials("1.8.0_402");
        h.factory.pipelineStatus = "running";
        var operator = h.operator(30);
        var view = h.request(ToolchainHarness.PROJECT, h.selection("GRADLE", m), "req-reconcile-1", operator);
        var reconciliation = new ToolchainReconciliationService(h.catalogRepository, h.provisioning);
        List<Runnable> queued = new ArrayList<>();
        reconciliation.setAsync(queued::add);
        var clock = new ToolchainHarness.MutableClock();
        reconciliation.setClock(clock);
        // 조회만 가능한 사용자(PROJECT_VIEW)는 재확인을 요청할 수 없다.
        var viewer = ToolchainHarness.user(40, UserRole.DEVELOPER);
        h.grants.add("40:1:PROJECT_VIEW");
        assertThatThrownBy(() -> reconciliation.reconcile(view.requestId(), viewer)).hasMessageContaining("CI_VARIABLE_MANAGE");
        // 다른 프로젝트 사용자는 존재도 모른다.
        assertThatThrownBy(() -> reconciliation.reconcile(view.requestId(), h.operator(41, ToolchainHarness.OTHER_PROJECT)))
            .hasMessageContaining("찾을 수 없습니다");
        var accepted = reconciliation.reconcile(view.requestId(), operator);
        assertThat(accepted.requestId()).isEqualTo(view.requestId());
        assertThat(queued).hasSize(1);
        assertThat(h.factory.triggers.get()).as("요청 스레드에서는 GitLab 을 부르지 않는다").isZero();
        assertThatThrownBy(() -> reconciliation.reconcile(view.requestId(), operator)).hasMessageContaining("초 뒤에");
        clock.now = clock.now.plusSeconds(ToolchainReconciliationService.RECONCILE_INTERVAL_SECONDS + 1);
        reconciliation.reconcile(view.requestId(), operator);
        assertThat(queued).hasSize(2);
        queued.get(0).run();
        assertThat(h.factory.triggers.get()).isEqualTo(1);
    }

    @Test
    void sameMaterialContentCannotBeRegisteredTwiceEvenConcurrentlyButCanAfterRejection() throws Exception {
        var h = new ToolchainHarness();
        ToolchainMaterial first = row("JDK:" + "a".repeat(64), 1), second = row("JDK:" + "a".repeat(64), 2);
        h.materialRepository.insert(first);
        // 애플리케이션 검사(findLiveBySha)를 건너뛴 동시 등록도 DB UNIQUE(live_key)가 막는다.
        assertThatThrownBy(() -> h.materialRepository.insert(second)).isInstanceOf(DuplicateKeyException.class);
        assertThat(h.materialRepository.reject(first.getId(), 20L, "잘못된 재료", java.time.LocalDateTime.now())).isEqualTo(1);
        h.materialRepository.insert(second);   // 반려되면 live_key 가 비워져 같은 내용 재등록 가능
        assertThat(h.jdbc.queryForObject("SELECT COUNT(*) FROM toolchain_material WHERE live_key IS NOT NULL", Integer.class)).isEqualTo(1);
    }

    static ToolchainMaterial row(String liveKey, int revision) {
        ToolchainMaterial m = new ToolchainMaterial();
        m.setMaterialKey("JDK:temurin:1.8.0_402:linux:amd64"); m.setRevision(revision); m.setMaterialType("JDK");
        m.setVendor("temurin"); m.setVersion("1.8.0_402"); m.setOs("linux"); m.setArch("amd64"); m.setSourceKind("RAW");
        m.setRawRepository("toolchain-raw"); m.setRawPath("jdk/a.tar.gz"); m.setSha256("a".repeat(64)); m.setLiveKey(liveKey);
        m.setStatus("PENDING_APPROVAL"); m.setRequesterId(10L); m.setReason("동시 등록");
        return m;
    }
}
