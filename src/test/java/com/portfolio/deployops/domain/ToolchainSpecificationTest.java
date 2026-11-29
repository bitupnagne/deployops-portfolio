package com.portfolio.deployops.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.portfolio.deployops.domain.ToolchainSpec.Family;
import org.junit.jupiter.api.Test;

/** 빌드·실행 환경 명세의 canonical specHash 계약(spec 7.1·7.3). */
class ToolchainSpecificationTest {
    static final String A = "a".repeat(64), B = "b".repeat(64), C = "c".repeat(64), D = "d".repeat(64);
    static final String BASE = "registry.internal:5000/base/ubuntu-jammy@sha256:" + B;

    static ToolchainSpec gradle(String vendor, String jdk, String arch, String base) {
        return new ToolchainSpec(Family.GRADLE, vendor, jdk, A, "8.5", C, base, "linux", arch, D, null, null);
    }

    @Test
    void sameInputsGiveSameHashAndCanonicalJsonIsStable() {
        ToolchainSpec one = gradle("temurin", "1.8.0_402", "amd64", BASE), two = gradle("temurin", "1.8.0_402", "amd64", BASE);
        assertThat(one.specHash()).isEqualTo(two.specHash()).matches("[0-9a-f]{64}");
        assertThat(one.canonicalJson()).isEqualTo("{\"arch\":\"amd64\",\"baseImage\":\"" + BASE + "\",\"family\":\"GRADLE\","
            + "\"jdkArchiveSha256\":\"" + A + "\",\"jdkVendor\":\"temurin\",\"jdkVersion\":\"1.8.0_402\",\"kind\":\"BUILD\","
            + "\"os\":\"linux\",\"recipeRevision\":\"" + D + "\",\"schemaVersion\":\"1\",\"toolArchiveSha256\":\"" + C + "\","
            + "\"toolName\":\"gradle\",\"toolVersion\":\"8.5\"}");
        assertThat(ToolchainSpec.fromCanonicalJson(one.canonicalJson())).isEqualTo(one);
        assertThat(one.displayName()).isEqualTo("gradle8.5-jdk1.8.0_402");
    }

    @Test
    void patchVendorPlatformBaseRecipeAndToolDifferencesAreDifferentSpecs() {
        String reference = gradle("temurin", "1.8.0_402", "amd64", BASE).specHash();
        assertThat(gradle("temurin", "1.8.0_412", "amd64", BASE).specHash()).isNotEqualTo(reference);   // JDK patch
        assertThat(gradle("zulu", "1.8.0_402", "amd64", BASE).specHash()).isNotEqualTo(reference);      // vendor
        assertThat(gradle("temurin", "1.8.0_402", "arm64", BASE).specHash()).isNotEqualTo(reference);   // platform
        assertThat(gradle("temurin", "1.8.0_402", "amd64", BASE.replace(B, A)).specHash()).isNotEqualTo(reference); // base digest
        assertThat(new ToolchainSpec(Family.GRADLE, "temurin", "1.8.0_402", A, "8.5", C, BASE, "linux", "amd64", A, null, null)
            .specHash()).isNotEqualTo(reference);                                                         // recipe revision
        assertThat(new ToolchainSpec(Family.MAVEN, "temurin", "1.8.0_402", A, "3.9.9", C, BASE, "linux", "amd64", D, null, null)
            .specHash()).isNotEqualTo(reference);                                                         // family/tool
    }

    @Test
    void tomcatRuntimeFamilyReusesTask12SpecificationHashExactly() {
        var runtime = new TomcatRuntimeSpecification("temurin", "1.8.0_512", A, "9.0.124", C, BASE, "linux", "amd64", D, B);
        ToolchainSpec spec = ToolchainSpec.of(runtime);
        assertThat(spec.kind()).isEqualTo("RUNTIME");
        assertThat(spec.canonicalJson()).isEqualTo(runtime.canonicalJson());
        assertThat(spec.specHash()).isEqualTo(runtime.specHash());
        assertThat(ToolchainSpec.fromCanonicalJson(runtime.canonicalJson()).specHash()).isEqualTo(runtime.specHash());
        assertThat(spec.displayName()).isEqualTo("tomcat9.0.124-jre1.8.0_512");
    }

    @Test
    void toolRunningJvmCompatibilityIsEnforced() {
        assertThat(ToolchainSpec.javaMajor("1.8.0_402")).isEqualTo(8);
        assertThat(ToolchainSpec.javaMajor("17.0.9")).isEqualTo(17);
        assertThat(ToolchainSpec.javaMajor("21.0.2+13")).isEqualTo(21);
        assertThatThrownBy(() -> new ToolchainSpec(Family.GRADLE, "temurin", "1.8.0_402", A, "9.0.0", C, BASE, "linux", "amd64", D, null, null))
            .hasMessageContaining("실행 JVM 17");
        assertThatThrownBy(() -> new ToolchainSpec(Family.GRADLE, "temurin", "25.0.1", A, "8.5", C, BASE, "linux", "amd64", D, null, null))
            .hasMessageContaining("8~21");
        assertThatThrownBy(() -> new ToolchainSpec(Family.MAVEN, "temurin", "11.0.22", A, "4.0.0", C, BASE, "linux", "amd64", D, null, null))
            .hasMessageContaining("실행 JVM 17");
        new ToolchainSpec(Family.GRADLE, "temurin", "17.0.9", A, "9.0.0", C, BASE, "linux", "amd64", D, null, null);
        new ToolchainSpec(Family.MAVEN, "temurin", "1.8.0_402", A, "3.9.9", C, BASE, "linux", "amd64", D, null, null);
    }

    @Test
    void invalidOrUnpinnedInputsAreRejected() {
        assertThatThrownBy(() -> gradle("temurin", "1.8.0_402", "amd64", "registry.internal:5000/base/ubuntu:22.04"))
            .hasMessageContaining("base 이미지");
        assertThatThrownBy(() -> new ToolchainSpec(Family.GRADLE, "temurin", "1.8.0_402", "ABC", "8.5", C, BASE, "linux", "amd64", D, null, null))
            .hasMessageContaining("JDK 입력 SHA-256");
        assertThatThrownBy(() -> new ToolchainSpec(Family.GRADLE, "temurin", "1.8.0_402", A, "8.5", C, BASE, "windows", "amd64", D, null, null))
            .hasMessageContaining("OS");
        assertThatThrownBy(() -> new ToolchainSpec(Family.GRADLE, "temurin", "1.8.0_402", A, "8.5", C, BASE, "linux", "amd64", D, B, null))
            .hasMessageContaining("기본 설정 revision");
        String canonical = gradle("temurin", "1.8.0_402", "amd64", BASE).canonicalJson();
        assertThatThrownBy(() -> ToolchainSpec.fromCanonicalJson(canonical.replace("{\"arch\"", "{ \"arch\"")))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
