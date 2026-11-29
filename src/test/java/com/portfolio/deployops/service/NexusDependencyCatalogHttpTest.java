package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.DependencyImportHarness.*;
import static org.assertj.core.api.Assertions.*;

import com.portfolio.deployops.domain.UserRole;
import com.portfolio.deployops.service.NexusDependencyCatalogService.CatalogQuery;
import java.nio.file.Path;
import java.util.ArrayList;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

/** Task 9: Nexus 정본 목록·상세, cursor 결속, 반입 이력 분리, 외부 변경 반영, 확인 불가 값 표시. */
class NexusDependencyCatalogHttpTest {
    @TempDir Path temp;
    DependencyImportHarness h;

    @BeforeEach void setup() throws Exception { h = new DependencyImportHarness(temp); }
    @AfterEach void close() { h.close(); }

    static int status(Throwable e) { return ((ResponseStatusException) e).getStatusCode().value(); }

    @Test void listingFollowsNexusAcrossPagesAndReflectsExternalChanges() throws Exception {
        var viewer = h.operator(10);
        for (int i = 0; i < 7; i++) h.nexus.put("com/ext/lib" + i + "/1.0/lib" + i + "-1.0.pom", ("<project>" + i + "</project>").getBytes());
        h.nexus.pageSize = 3;   // Nexus page size differs from our limit
        var seen = new ArrayList<String>();
        var page = h.catalog.list(PROJECT, new CatalogQuery(null, null, null, 2), viewer);
        assertThat(page.items()).hasSize(2);
        while (true) {
            page.items().forEach(c -> seen.add(c.artifactId()));
            if (page.nextCursor() == null) break;
            page = h.catalog.list(PROJECT, new CatalogQuery("dep-hosted", null, page.nextCursor(), 2), viewer);
        }
        assertThat(seen).containsExactly("lib0", "lib1", "lib2", "lib3", "lib4", "lib5", "lib6");
        assertThat(page.source()).isEqualTo("NEXUS");
        assertThat(page.observedAt()).isNotNull();
        // an external CLI/console deletion is visible on the next read (no DB copy is the source of truth)
        h.nexus.assets.remove("com/ext/lib3/1.0/lib3-1.0.pom");
        var again = h.catalog.list(PROJECT, new CatalogQuery(null, null, null, 100), viewer);
        assertThat(again.items()).extracting(NexusDependencyCatalogService.ComponentView::artifactId).doesNotContain("lib3").hasSize(6);
    }

    @Test void cursorIsBoundToProjectRepositoryAndQueryAndLimitIsCapped() throws Exception {
        var viewer = h.operator(10);
        h.grants.add("10:2:PROJECT_VIEW");
        for (int i = 0; i < 4; i++) h.nexus.put("com/ext/lib" + i + "/1.0/lib" + i + "-1.0.pom", "x".getBytes());
        var page = h.catalog.list(PROJECT, new CatalogQuery(null, null, null, 1), viewer);
        String cursor = page.nextCursor();
        assertThat(status(catchThrowable(() -> h.catalog.list(OTHER_PROJECT, new CatalogQuery(null, null, cursor, 1), viewer)))).isEqualTo(400);
        assertThat(status(catchThrowable(() -> h.catalog.list(PROJECT, new CatalogQuery(null, "lib1", cursor, 1), viewer)))).isEqualTo(400);
        assertThat(status(catchThrowable(() -> h.catalog.list(PROJECT, new CatalogQuery(null, null, "garbage!", 1), viewer)))).isEqualTo(400);
        assertThat(status(catchThrowable(() -> h.catalog.list(PROJECT, new CatalogQuery(null, null, null, 101), viewer)))).isEqualTo(400);
        assertThat(h.catalog.list(PROJECT, new CatalogQuery(null, null, null, null), viewer).limit()).isEqualTo(50);
        // arbitrary repository names never widen the scope
        assertThat(status(catchThrowable(() -> h.catalog.list(PROJECT, new CatalogQuery("maven-central", null, null, 10), viewer)))).isEqualTo(403);
        // a user without PROJECT_VIEW on the project is refused
        assertThat(status(catchThrowable(() -> h.catalog.list(PROJECT, new CatalogQuery(null, null, null, 10), user(99, UserRole.OPERATOR))))).isEqualTo(403);
    }

    @Test void coordinateSearchMapsToNexusFieldsAndFailureIsNotAnEmptyResult() throws Exception {
        var viewer = h.operator(10);
        h.nexus.put("com/ext/alpha/1.0/alpha-1.0.pom", "a".getBytes());
        h.nexus.put("com/ext/beta/2.0/beta-2.0.pom", "b".getBytes());
        assertThat(h.catalog.list(PROJECT, new CatalogQuery(null, "com.ext:beta", null, 10), viewer).items())
            .singleElement().satisfies(c -> assertThat(c.version()).isEqualTo("2.0"));
        assertThat(h.catalog.list(PROJECT, new CatalogQuery(null, "alpha", null, 10), viewer).items()).hasSize(1);
        assertThat(status(catchThrowable(() -> h.catalog.list(PROJECT, new CatalogQuery(null, "a b", null, 10), viewer)))).isEqualTo(400);
        h.nexus.pageSize = -1;   // Nexus answers 500 for the page: the caller sees an error, not "no dependencies"
        assertThatThrownBy(() -> h.catalog.list(PROJECT, new CatalogQuery(null, null, null, 10), viewer))
            .hasMessageContaining("HTTP 500");
    }

    @Test void detailSeparatesCurrentNexusContentFromDeployImportHistoryAndGradleEvidence() throws Exception {
        var view = h.approved("complete", h.operator(10), h.approver(20));
        h.executor.executeApproved(view.batchId());
        var viewer = h.operator(10);
        var gradle = h.catalog.list(PROJECT, new CatalogQuery(null, "io.sample:gmod", null, 10), viewer).items().getFirst();
        var detail = h.catalog.detail(PROJECT, "dep-hosted", gradle.componentId(), viewer);
        assertThat(detail.component().assets()).extracting(NexusDependencyCatalogService.AssetView::path)
            .contains("io/sample/gmod/3.0/gmod-3.0.jar", "io/sample/gmod/3.0/gmod-3.0.jar.sha1");
        assertThat(detail.importHistory()).extracting(r -> r.getPath()).contains("io/sample/gmod/3.0/gmod-3.0.jar");
        assertThat(detail.gradleEvidence()).isTrue();
        assertThat(detail.usageNotice()).contains("미사용").contains("뜻하지 않습니다");
        assertThat(detail.linkedProjects()).extracting(NexusDependencyCatalogService.LinkedProject::projectId).containsExactly(PROJECT, OTHER_PROJECT);
        // Maven-only component: no Gradle label without collector evidence
        var maven = h.catalog.list(PROJECT, new CatalogQuery(null, "org.example:util", null, 10), viewer).items().getFirst();
        assertThat(h.catalog.detail(PROJECT, "dep-hosted", maven.componentId(), viewer).gradleEvidence()).isFalse();
        // content replaced outside Deploy: history no longer linked to the current file (no guessing)
        h.nexus.assets.put("org/example/util/2.1/util-2.1.jar", "replaced".getBytes());
        assertThat(h.catalog.detail(PROJECT, "dep-hosted", maven.componentId(), viewer).importHistory())
            .extracting(r -> r.getPath()).doesNotContain("org/example/util/2.1/util-2.1.jar").contains("org/example/util/2.1/util-2.1.pom");
        // an externally added component has no Deploy history at all
        h.nexus.put("com/outside/x/1/x-1.pom", "o".getBytes());
        var outside = h.catalog.list(PROJECT, new CatalogQuery(null, "com.outside:x", null, 10), viewer).items().getFirst();
        assertThat(h.catalog.detail(PROJECT, "dep-hosted", outside.componentId(), viewer).importHistory()).isEmpty();
    }

    @Test void missingSizeOrChecksumIsReportedAsUnknownNotVerified() {
        var raw = new java.util.LinkedHashMap<String, Object>();
        raw.put("id", "abc"); raw.put("repository", "dep-hosted"); raw.put("group", "g"); raw.put("name", "a"); raw.put("version", "1");
        raw.put("assets", java.util.List.of(java.util.Map.of("id", "x1", "path", "/g/a/1/a-1.jar")));
        var view = NexusDependencyCatalogService.component(raw);
        assertThat(view.assets()).singleElement().satisfies(a -> {
            assertThat(a.sizeKnown()).isFalse(); assertThat(a.checksumKnown()).isFalse(); assertThat(a.size()).isNull();
        });
    }
}
