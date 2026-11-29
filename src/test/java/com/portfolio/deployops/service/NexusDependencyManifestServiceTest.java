package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;

import com.portfolio.deployops.service.NexusDependencyManifestService.Limits;
import com.portfolio.deployops.service.NexusDependencyManifestService.ManifestException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

/** Fixtures are real outputs of tools/dependency-package (collect) so hash parity is checked against Python bytes. */
class NexusDependencyManifestServiceTest {
    static final Path FIXTURES = Path.of("src", "test", "resources", "dependency-package");
    final NexusDependencyManifestService service = new NexusDependencyManifestService();
    final ObjectMapper json = new ObjectMapper();

    static String fixture(String name) throws Exception { return Files.readString(FIXTURES.resolve(name)); }

    @SuppressWarnings("unchecked")
    String edit(String name, Consumer<Map<String, Object>> change) throws Exception {
        Map<String, Object> data = json.readValue(fixture(name), LinkedHashMap.class);
        change.accept(data);
        return json.writeValueAsString(data);
    }
    @SuppressWarnings("unchecked")
    static Map<String, Object> firstItem(Map<String, Object> data) { return (Map<String, Object>) ((List<Object>) data.get("inventory")).getFirst(); }

    ManifestException rejected(String manifest) {
        return catchThrowableOfType(ManifestException.class, () -> service.parse(manifest, Limits.defaults()));
    }

    @Test void pythonCanonicalHashIsReproducedByteForByteAndGradleOriginIsKept() throws Exception {
        var parsed = service.parse(fixture("complete/manifest.json"), Limits.defaults());
        assertThat(parsed.manifestHash()).isEqualTo("cdd841c2951f8dc71b0aff64c4e307eceb9fc43eb78ab40573c896ee202119d0");
        assertThat(parsed.serverStatus()).isEqualTo("COMPLETE");
        assertThat(parsed.inventory()).hasSize(8);
        assertThat(parsed.inventory()).extracting(NexusDependencyManifestService.InventoryItem::path).isSorted();
        assertThat(parsed.inventory()).filteredOn(i -> i.path().startsWith("io/sample/gmod/"))
            .allSatisfy(i -> assertThat(i.origins()).containsExactly("gradle"));
        assertThat(parsed.inventory()).filteredOn(i -> i.path().endsWith("parent-1.0.0.pom"))
            .singleElement().satisfies(i -> assertThat(i.role()).isEqualTo("POM"));
        assertThat(parsed.inventory()).filteredOn(i -> i.path().endsWith("-sources.jar"))
            .singleElement().satisfies(i -> assertThat(i.coordinates().classifier()).isEqualTo("sources"));
    }

    @Test void koreanReportTextAndReferencesAreBoundByReportHash() throws Exception {
        var parsed = service.parse(fixture("conflict/manifest.json"), Limits.defaults());
        assertThat(parsed.unresolvedReferences()).isEqualTo(1);
        assertThat(parsed.manifestHash()).isEqualTo("4bfb52178ec4765bb936a6dedf276f37ab1ee99b75a9fd12befd437d070e2b80");
        assertThat(rejected(edit("conflict/manifest.json", d -> d.put("status", "INCOMPLETE"))).code())
            .isEqualTo("REPORT_HASH_MISMATCH");
    }

    @Test void jarOnlyIsIncompleteEvenWhenClientClaimsComplete() throws Exception {
        var parsed = service.parse(fixture("incomplete/manifest.json"), Limits.defaults());
        assertThat(parsed.serverStatus()).isEqualTo("INCOMPLETE");
        assertThat(parsed.missingMetadata()).singleElement()
            .satisfies(m -> assertThat(m.get("directory")).isEqualTo("net/jaronly/thing/0.9"));
        // A client that edits status/missingMetadata AND recomputes reportHash is still re-derived by the server.
        String forged = edit("incomplete/manifest.json", d -> {
            d.put("status", "COMPLETE"); d.put("missingMetadata", List.of());
            @SuppressWarnings("unchecked") Map<String, Object> counts = (Map<String, Object>) d.get("counts");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("manifestHash", d.get("manifestHash")); body.put("status", "COMPLETE");
            body.put("missingMetadata", List.of()); body.put("omissions", d.get("omissions"));
            body.put("omissionsByReason", counts.get("omissionsByReason"));
            body.put("omissionsTruncated", counts.get("omissionsTruncated"));
            body.put("unresolvedReferences", d.get("unresolvedReferences"));
            body.put("unresolvedReferencesTotal", counts.get("unresolvedReferences"));
            d.put("reportHash", NexusDependencyManifestService.sha256(NexusDependencyManifestService.pythonJson(body)));
        });
        var reparsed = service.parse(forged, Limits.defaults());
        assertThat(reparsed.serverStatus()).isEqualTo("INCOMPLETE");
        assertThat(reparsed.clientStatusDisagrees()).isTrue();
        assertThat(reparsed.missingMetadata()).hasSize(1);
    }

    @Test void changedInventoryBytesAreRejectedByCanonicalHash() throws Exception {
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("sha256", "0".repeat(64)))).code())
            .isEqualTo("MANIFEST_HASH_MISMATCH");
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("size", 12345))).code())
            .isEqualTo("MANIFEST_HASH_MISMATCH");
    }

    @Test void strictTypesMirrorTheToolVerifier() throws Exception {
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("size", true))).code()).isEqualTo("VERIFY_SCHEMA");
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("size", "1024"))).code()).isEqualTo("VERIFY_SCHEMA");
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("size", 1.5))).code()).isEqualTo("VERIFY_SCHEMA");
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("role", List.of("POM")))).code()).isEqualTo("VERIFY_SCHEMA");
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("extra", "x"))).code()).isEqualTo("VERIFY_SCHEMA");
        assertThat(rejected(edit("complete/manifest.json", d -> d.put("schemaVersion", true))).code()).isEqualTo("UNSUPPORTED_SCHEMA");
        assertThat(rejected(edit("complete/manifest.json", d -> d.put("schemaVersion", 2))).code()).isEqualTo("UNSUPPORTED_SCHEMA");
        assertThat(rejected(edit("complete/manifest.json", d -> d.put("format", "npm"))).code()).isEqualTo("UNSUPPORTED_SCHEMA");
        assertThat(rejected("{\"schemaVersion\":1,\"schemaVersion\":1}").code()).isEqualTo("MANIFEST_PARSE");
        assertThat(rejected("[]").code()).isEqualTo("VERIFY_SCHEMA");
    }

    @SuppressWarnings("unchecked")
    @Test void pathAndFilenameRulesMatchTheCollector() throws Exception {
        Consumer<Map<String, Object>> traversal = d -> firstItem(d).put("path", "com/acme/../x/1/x-1.jar");
        assertThat(rejected(edit("complete/manifest.json", traversal)).code()).isEqualTo("UNSUPPORTED_PATH");
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("path", "com/acme/lib a/1/x.jar"))).code())
            .isEqualTo("UNSUPPORTED_PATH");
        // Sidecars, local metadata and dotted group directories are never accepted as inventory.
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("path", "com/acme/lib-a/1.0.0/lib-a-1.0.0.jar.sha1"))).code())
            .isEqualTo("UNSUPPORTED_FILE");
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("path", "com/acme/lib-a/1.0.0/maven-metadata.xml"))).code())
            .isEqualTo("UNSUPPORTED_FILE");
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("path", "com.acme/lib-a/1.0.0/lib-a-1.0.0-sources.jar"))).code())
            .isEqualTo("UNSUPPORTED_FILE");
        // foo-1.0.1.jar under version 1.0 has an extra dot without classifier.
        assertThat(rejected(edit("complete/manifest.json", d -> {
            var item = firstItem(d); item.put("path", "com/acme/lib-a/1.0/lib-a-1.0.1.jar");
            ((Map<String, Object>) item.get("coordinates")).put("version", "1.0");
        })).code()).isEqualTo("UNSUPPORTED_FILE");
        // Coordinates or role that disagree with the path.
        assertThat(rejected(edit("complete/manifest.json", d ->
            ((Map<String, Object>) firstItem(d).get("coordinates")).put("classifier", "javadoc"))).code()).isEqualTo("COORDINATE_MISMATCH");
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("role", "ARTIFACT"))).code()).isEqualTo("COORDINATE_MISMATCH");
        assertThat(rejected(edit("complete/manifest.json", d -> {
            var item = firstItem(d); item.put("path", "com/acme/lib-a/1.0-SNAPSHOT/lib-a-1.0-SNAPSHOT-sources.jar");
            ((Map<String, Object>) item.get("coordinates")).put("version", "1.0-SNAPSHOT");
        })).code()).isEqualTo("SNAPSHOT_NOT_SUPPORTED");
        // classifier may contain dots (jdk1.8) exactly like the collector
        var classified = NexusDependencyManifestService.classifyPath("com/acme/x/1.0/x-1.0-jdk1.8.jar");
        assertThat(classified.coordinates().classifier()).isEqualTo("jdk1.8");
        assertThat(NexusDependencyManifestService.classifyPath("com/acme/x/1.0/x-1.0.tar.gz").coordinates().extension()).isEqualTo("tar.gz");
        assertThat(NexusDependencyManifestService.classifyPath("com/acme/x/1.0/x-1.0.jar.asc").role()).isEqualTo("SIGNATURE");
        assertThat(NexusDependencyManifestService.classifyPath("com/acme/x/1.0/settings.xml").coordinates()).isNull();
    }

    @SuppressWarnings("unchecked")
    @Test void duplicateAndCaseOnlyDifferentTargetsAreRejected() throws Exception {
        assertThat(rejected(edit("complete/manifest.json", d -> {
            var items = (List<Object>) d.get("inventory"); items.add(new LinkedHashMap<>((Map<String, Object>) items.getFirst()));
        })).code()).isEqualTo("DUPLICATE_PATH");
        assertThat(rejected(edit("complete/manifest.json", d -> {
            var items = (List<Object>) d.get("inventory");
            var copy = new LinkedHashMap<>((Map<String, Object>) items.get(1));
            copy.put("path", "com/acme/Lib-a/1.0.0/Lib-a-1.0.0.jar");
            copy.put("coordinates", new LinkedHashMap<>(Map.of("groupId", "com.acme", "artifactId", "Lib-a", "version", "1.0.0", "classifier", "", "extension", "jar")));
            copy.put("role", "ARTIFACT");
            items.add(copy);
        })).code()).isEqualTo("CASE_CONFLICT");
    }

    @Test void limitsAreEnforcedAtTheBoundaryAndEmptyFilesAreRefused() throws Exception {
        String manifest = fixture("complete/manifest.json");
        assertThat(service.parse(manifest, new Limits(8, 8728, 4106)).inventory()).hasSize(8);
        assertThat(catchThrowableOfType(ManifestException.class, () -> service.parse(manifest, new Limits(7, 10L << 30, 2L << 30))).code())
            .isEqualTo("LIMIT_FILES");
        assertThat(catchThrowableOfType(ManifestException.class, () -> service.parse(manifest, new Limits(100, 8727, 2L << 30))).code())
            .isEqualTo("LIMIT_TOTAL_BYTES");
        assertThat(catchThrowableOfType(ManifestException.class, () -> service.parse(manifest, new Limits(100, 10L << 30, 4105))).code())
            .isEqualTo("LIMIT_FILE_BYTES");
        assertThat(rejected(edit("complete/manifest.json", d -> firstItem(d).put("size", 0))).code()).isEqualTo("EMPTY_FILE_NOT_SUPPORTED");
    }

    @Test void pythonJsonEscapingMatchesEnsureAscii() {
        assertThat(NexusDependencyManifestService.pythonJson(Map.of("b", List.of(1, true, "가\"\\\n\u007f"), "a", Map.of())))
            .isEqualTo("{\"a\":{},\"b\":[1,true,\"\\uac00\\\"\\\\\\n\\u007f\"]}");
    }
}
