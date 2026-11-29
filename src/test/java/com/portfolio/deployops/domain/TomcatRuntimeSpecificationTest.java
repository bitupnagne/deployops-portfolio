package com.portfolio.deployops.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/** RUNTIME 조합의 specHash: 같은 재료면 재사용, JRE patch 하나만 달라도 새 spec. */
class TomcatRuntimeSpecificationTest {

    private static final String BASE = "registry.internal:5000/base/ubuntu-jammy@sha256:" + "a".repeat(64);

    static TomcatRuntimeSpecification spec(String jreVersion, String jreSha, String tomcat, String base) {
        return new TomcatRuntimeSpecification("temurin", jreVersion, jreSha, tomcat, "c".repeat(64),
            base, "linux", "amd64", "d".repeat(64), "e".repeat(64));
    }

    @Test
    void sameMaterialsGiveSameSpecHash() {
        TomcatRuntimeSpecification a = spec("1.8.0_512", "b".repeat(64), "9.0.124", BASE);
        TomcatRuntimeSpecification b = spec("1.8.0_512", "b".repeat(64), "9.0.124", BASE);
        assertThat(a.specHash()).matches("[0-9a-f]{64}").isEqualTo(b.specHash());
        assertThat(a.canonicalJson()).isEqualTo(b.canonicalJson())
            .startsWith("{\"arch\":\"amd64\",\"baseImage\":")
            .contains("\"family\":\"TOMCAT_RUNTIME\"", "\"kind\":\"RUNTIME\"", "\"schemaVersion\":\"1\"");
        assertThat(a.displayName()).isEqualTo("tomcat9.0.124-jre1.8.0_512");
        assertThat(a.tomcatMajor()).isEqualTo("9");
    }

    @Test
    void jrePatchTomcatVersionBaseAndRevisionsEachMakeNewSpec() {
        String base = spec("1.8.0_512", "b".repeat(64), "9.0.124", BASE).specHash();
        assertThat(spec("1.8.0_522", "f".repeat(64), "9.0.124", BASE).specHash()).isNotEqualTo(base);
        assertThat(spec("1.8.0_512", "f".repeat(64), "9.0.124", BASE).specHash()).isNotEqualTo(base);
        assertThat(spec("1.8.0_512", "b".repeat(64), "9.0.125", BASE).specHash()).isNotEqualTo(base);
        assertThat(spec("1.8.0_512", "b".repeat(64), "9.0.124", BASE.substring(0, BASE.length() - 64) + "1".repeat(64)).specHash()).isNotEqualTo(base);
        assertThat(new TomcatRuntimeSpecification("temurin", "1.8.0_512", "b".repeat(64), "9.0.124", "c".repeat(64),
            BASE, "linux", "amd64", "1".repeat(64), "e".repeat(64)).specHash()).isNotEqualTo(base);
        assertThat(new TomcatRuntimeSpecification("temurin", "1.8.0_512", "b".repeat(64), "9.0.124", "c".repeat(64),
            BASE, "linux", "amd64", "d".repeat(64), "1".repeat(64)).specHash()).isNotEqualTo(base);
        assertThat(spec("17.0.13", "b".repeat(64), "10.1.34", BASE).tomcatMajor()).isEqualTo("10.1");
    }

    @Test
    void rejectsTagOnlyBaseAndMissingHashes() {
        assertThatThrownBy(() -> spec("1.8.0_512", "b".repeat(64), "9.0.124", "ubuntu:jammy"))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("@sha256");
        assertThatThrownBy(() -> spec("1.8.0_512", "short", "9.0.124", BASE))
            .hasMessageContaining("JRE 입력 SHA-256");
        assertThatThrownBy(() -> spec("1.8.0_512", "b".repeat(64), "8.5.100", BASE))
            .hasMessageContaining("Tomcat");
        assertThatThrownBy(() -> spec("1.8.0 512", "b".repeat(64), "9.0.124", BASE))
            .hasMessageContaining("JRE 정확한 버전");
    }
}
