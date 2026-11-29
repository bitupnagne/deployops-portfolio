package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

class WritableDirectoriesTest {
    @Test void acceptsDeepSafeAbsolutePathsAndTrims() {
        assertThat(WritableDirectories.normalize(List.of(" /data/app/cache ", "", "/data/app/upload"))).containsExactly("/data/app/cache", "/data/app/upload");
        assertThat(WritableDirectories.normalize(null)).isEmpty();
        assertThat(WritableDirectories.parse(WritableDirectories.join(List.of("/a/b", "/c/d")))).containsExactly("/a/b", "/c/d");
    }

    @Test void capsPathAndTotalLengthSoTheColumnCannotOverflow() {
        String longName = "/data/" + "a".repeat(100) + "/" + "b".repeat(100);
        assertThatThrownBy(() -> WritableDirectories.normalize(List.of(longName))).hasMessageContaining("200자");
        // 8개 × 최대 200자 + 줄바꿈은 DB 열(2048)보다 항상 작다.
        assertThat(WritableDirectories.MAX * (WritableDirectories.MAX_PATH_LENGTH + 1)).isLessThan(2048);
        assertThat(WritableDirectories.MAX_TOTAL_LENGTH).isLessThan(2048);
    }

    @Test void rejectsShallowRelativeTraversalSystemReservedOverlappingAndDuplicatePaths() {
        for (String bad : List.of("/data", "data/app", "/data/../etc", "/data/./x", "/data/a b", "/etc/app", "/usr/local/x", "/proc/x",
            "/app/logs", "/app/logs/x", "/tmp/x", "/app/app.jar", "/opt/java/x", "/var/lib/x"))
            assertThatThrownBy(() -> WritableDirectories.normalize(List.of(bad)))
                .as(bad).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> WritableDirectories.normalize(List.of("/data/a", "/data/a/b"))).hasMessageContaining("겹치지");
        assertThatThrownBy(() -> WritableDirectories.normalize(List.of("/data/a", "/data/a"))).hasMessageContaining("중복");
        assertThatThrownBy(() -> WritableDirectories.normalize(java.util.stream.IntStream.range(0, 9).mapToObj(i -> "/data/d" + i).toList()))
            .hasMessageContaining("8개");
    }
}
