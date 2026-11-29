package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.deployops.domain.UserRole;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** 재료 등록·승인 계약과 factory 관리 설정 권한(spec 7.1 재료 등록, 7.4). */
class ToolchainMaterialServiceTest {
    ToolchainHarness h;

    @BeforeEach
    void setUp() throws Exception { h = new ToolchainHarness(); }

    ToolchainMaterialService.MaterialForm raw(String path, String sha) {
        return new ToolchainMaterialService.MaterialForm("JDK", "temurin", "1.8.0_402", "linux", "amd64", "toolchain-raw", path, null, sha, "반입");
    }

    @Test
    void serverVerifiesBytesAndOnlyInternalLocationsAreAccepted() throws Exception {
        byte[] bytes = "jdk bytes".getBytes();
        h.remote.raw.put("toolchain-raw/jdk/a.tar.gz", bytes);
        var operator = h.operator(10);
        assertThatThrownBy(() -> h.materials.register(raw("jdk/a.tar.gz", "0".repeat(64)), operator)).hasMessageContaining("HASH_MISMATCH");
        assertThatThrownBy(() -> h.materials.register(raw("jdk/missing.tar.gz", ToolchainHarness.sha256(bytes)), operator))
            .hasMessageContaining("NOT_FOUND");
        assertThatThrownBy(() -> h.materials.register(raw("https://evil.example/jdk.tar.gz", ToolchainHarness.sha256(bytes)), operator))
            .hasMessageContaining("상대경로");
        assertThatThrownBy(() -> h.materials.register(raw("../etc/passwd", ToolchainHarness.sha256(bytes)), operator))
            .hasMessageContaining("상대경로");
        assertThatThrownBy(() -> h.materials.register(new ToolchainMaterialService.MaterialForm("JDK", "temurin", "1.8.0_402", "linux",
            "amd64", "raw-proxy", "jdk/a.tar.gz", null, ToolchainHarness.sha256(bytes), "반입"), operator)).hasMessageContaining("RAW hosted");
        assertThatThrownBy(() -> h.materials.register(new ToolchainMaterialService.MaterialForm("BASE_IMAGE", "ubuntu", "22.04", "linux",
            "amd64", null, null, "docker.io/library/ubuntu@sha256:" + "b".repeat(64), null, "반입"), operator))
            .hasMessageContaining("내부 registry");
        assertThatThrownBy(() -> h.materials.register(new ToolchainMaterialService.MaterialForm("BASE_IMAGE", "ubuntu", "22.04", "linux",
            "amd64", null, null, ToolchainHarness.REGISTRY + "/base/ubuntu:22.04", null, "반입"), operator))
            .hasMessageContaining("repository@sha256");
        assertThatThrownBy(() -> h.materials.register(new ToolchainMaterialService.MaterialForm("JDK", "temurin", "1.8.0_402", "windows",
            "amd64", "toolchain-raw", "jdk/a.tar.gz", null, ToolchainHarness.sha256(bytes), "반입"), operator)).hasMessageContaining("Linux");
        var view = h.materials.register(raw("jdk/a.tar.gz", ToolchainHarness.sha256(bytes)), operator);
        assertThat(view.status()).isEqualTo("PENDING_APPROVAL");
        assertThat(view.sizeBytes()).isEqualTo(bytes.length);
        assertThat(h.catalog.options(h.operator(19)).get("materials").toString()).doesNotContain("jdk/a.tar.gz");   // 승인 전에는 옵션에 없음
    }

    @Test
    void aMultiPlatformIndexIsA400WithHowToFixNotAServerError() throws Exception {
        // r19 R14: buildx 기본 push(attestation 포함 index)의 digest 를 넣으면 500 이 아니라 이유·고치는 법.
        String ref = ToolchainHarness.REGISTRY + "/base/rocky@sha256:" + "c".repeat(64);
        h.remote.indexes.add(ref);
        var form = new ToolchainMaterialService.MaterialForm("BASE_IMAGE", "rocky", "8.10", "linux", "amd64", null, null, ref, null, "반입");
        assertThatThrownBy(() -> h.materials.register(form, h.operator(10)))
            .isInstanceOfSatisfying(org.springframework.web.server.ResponseStatusException.class, e -> {
                assertThat(e.getStatusCode().value()).isEqualTo(400);
                assertThat(e.getReason()).contains("MULTI_PLATFORM_INDEX").contains("단일 플랫폼 manifest digest")
                    .contains("--provenance=false").contains("imagetools inspect");
            });
    }

    @Test
    void approvalNeedsADifferentApproverRoleAndRechecksRemoteBytes() throws Exception {
        byte[] bytes = "jdk bytes".getBytes();
        h.remote.raw.put("toolchain-raw/jdk/a.tar.gz", bytes);
        var superAdmin = ToolchainHarness.user(11, UserRole.SUPER_ADMIN);
        var view = h.materials.register(raw("jdk/a.tar.gz", ToolchainHarness.sha256(bytes)), superAdmin);
        assertThatThrownBy(() -> h.materials.approve(view.id(), "자기 승인", superAdmin)).hasMessageContaining("자기가 등록한");
        assertThatThrownBy(() -> h.materials.approve(view.id(), "운영자 승인", h.operator(12))).hasMessageContaining("승인자");
        h.remote.raw.put("toolchain-raw/jdk/a.tar.gz", "changed".getBytes());
        assertThatThrownBy(() -> h.materials.approve(view.id(), "바뀐 파일", h.approver(20))).hasMessageContaining("등록 시점과 다릅니다");
        h.remote.raw.put("toolchain-raw/jdk/a.tar.gz", bytes);
        var approved = h.materials.approve(view.id(), "검토 완료", h.approver(20));
        assertThat(approved.status()).isEqualTo("APPROVED");
        assertThat(approved.approverId()).isEqualTo(20L);
        assertThat(h.catalog.options(h.operator(19)).get("materials").toString()).contains("jdk/a.tar.gz");
    }

    @Test
    void approvedRecordsAreImmutableAndChangedInputIsANewRevision() throws Exception {
        long first = h.approvedRaw("JDK", "temurin", "1.8.0_402", "jdk/a.tar.gz", "v1".getBytes());
        assertThatThrownBy(() -> h.materials.approve(first, "다시", h.approver(21))).hasMessageContaining("새 revision");
        assertThatThrownBy(() -> h.materials.reject(first, "취소", h.approver(21))).hasMessageContaining("승인 대기 상태가 아니어서");
        assertThatThrownBy(() -> h.approvedRaw("JDK", "temurin", "1.8.0_402", "jdk/a-copy.tar.gz", "v1".getBytes()))
            .hasMessageContaining("같은 내용의 재료");
        long second = h.approvedRaw("JDK", "temurin", "1.8.0_402", "jdk/a-rebuilt.tar.gz", "v2".getBytes());
        assertThat(h.jdbc.queryForObject("SELECT revision FROM toolchain_material WHERE id=?", Integer.class, second)).isEqualTo(2);
        assertThat(h.jdbc.queryForObject("SELECT sha256 FROM toolchain_material WHERE id=?", String.class, first))
            .isEqualTo(ToolchainHarness.sha256("v1".getBytes()));
    }

    @Test
    void rejectedMaterialNeverAppearsAndRegistrationNeedsOperatorRole() throws Exception {
        h.remote.raw.put("toolchain-raw/jdk/r.tar.gz", "r".getBytes());
        assertThatThrownBy(() -> h.materials.register(raw("jdk/r.tar.gz", ToolchainHarness.sha256("r".getBytes())), h.approver(20)))
            .hasMessageContaining("운영자");
        var view = h.materials.register(raw("jdk/r.tar.gz", ToolchainHarness.sha256("r".getBytes())), h.operator(10));
        assertThatThrownBy(() -> h.materials.reject(view.id(), " ", h.approver(20))).hasMessageContaining("사유");
        assertThat(h.materials.reject(view.id(), "출처 불명", h.approver(20)).status()).isEqualTo("REJECTED");
        assertThat(h.catalog.options(h.operator(19)).get("materials").toString()).doesNotContain("jdk/r.tar.gz");
        assertThatThrownBy(() -> h.materials.list(ToolchainHarness.user(60, UserRole.DEVELOPER))).hasMessageContaining("운영자");
    }

    @Test
    void factoryManagementSettingsAreSuperAdminOnlyAndValidated() {
        Map<String, String> config = Map.of("projectId", "77", "ref", "main", "commit", "a".repeat(40), "jobName", "toolchain-build",
            "imageRepository", ToolchainHarness.IMAGE_REPOSITORY);
        assertThatThrownBy(() -> h.templates.updateConfig(config, h.operator(10))).hasMessageContaining("최고 관리자");
        assertThatThrownBy(() -> h.templates.updateConfig(config, h.approver(20))).hasMessageContaining("최고 관리자");
        var admin = ToolchainHarness.user(1, UserRole.SUPER_ADMIN);
        assertThatThrownBy(() -> h.templates.updateConfig(Map.of("projectId", "77", "ref", "main", "commit", "short",
            "imageRepository", ToolchainHarness.IMAGE_REPOSITORY), admin)).hasMessageContaining("40자리");
        assertThatThrownBy(() -> h.templates.updateConfig(Map.of("projectId", "77", "ref", "main", "commit", "a".repeat(40),
            "imageRepository", "docker.io/evil/repo"), admin)).hasMessageContaining("내부 registry");
        org.mockito.Mockito.verify(h.settingService, org.mockito.Mockito.never()).saveAll(org.mockito.ArgumentMatchers.anyString(),
            org.mockito.ArgumentMatchers.anyMap());
        h.templates.updateConfig(config, admin);
        org.mockito.Mockito.verify(h.settingService).saveAll(org.mockito.ArgumentMatchers.eq("toolchain"),
            org.mockito.ArgumentMatchers.argThat(map -> ("a".repeat(40)).equals(map.get("toolchain.factory.commit"))));
    }
}
