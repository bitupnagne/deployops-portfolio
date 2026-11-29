package com.portfolio.deployops.service;

import static com.portfolio.deployops.service.LogTestDb.entry;
import static org.assertj.core.api.Assertions.assertThat;

import com.portfolio.deployops.dto.AgentProtocol;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogRetentionServiceTest {
    @TempDir Path root;
    LogTestDb db;

    @BeforeEach void setUp() throws Exception { db = new LogTestDb(root); }

    @Test void purgeRemovesOnlySealedSegmentsOlderThanRetentionTogetherWithGapsAndQuarantine() throws Exception {
        db.setting(LogSettingsService.RETENTION_DAYS, "7");
        db.clock.set("2026-11-01T05:00:00Z");
        var gap = new AgentProtocol.LogGap(LogTestDb.micros("2026-11-01T00:00:00Z"), LogTestDb.micros("2026-11-01T01:00:00Z"), "SUPPRESSED");
        db.ingest.ingest(LogTestDb.AUTH, "gzip", db.gzipJson(new AgentProtocol.LogBatch(1, "journal", null, "c1", gap,
            List.of(entry("2026-11-01T03:00:00Z", "a", "old")))));
        db.clock.set("2026-11-20T05:00:00Z");
        db.send("c1", "c2", List.of(entry("2026-11-20T03:00:00Z", "a", "recent sealed")));
        db.send("c2", "c3", List.of(entry("2026-11-20T04:59:00Z", "a", "open")));
        db.retention.sealDue();
        Path quarantined = root.resolve("quarantine/v1/2026-11-01/s7/CONTAINER/b/01-1.log.gz");
        Files.createDirectories(quarantined.getParent());
        Files.write(quarantined, new byte[] {1});
        Files.setLastModifiedTime(quarantined, FileTime.from(Instant.parse("2026-11-01T00:00:00Z")));

        int removed = db.retention.purgeExpired();

        assertThat(removed).isEqualTo(1);
        assertThat(Files.exists(root.resolve("v1/2026-11-01"))).isFalse();
        assertThat(db.segments.page(0, 10)).extracting(s -> s.relPath())
            .containsExactlyInAnyOrder("v1/2026-11-20/s7/CONTAINER/a/03-1.log.gz", "v1/2026-11-20/s7/CONTAINER/a/04-1.log.gz");
        assertThat(db.gaps.overlapping(null, null, LocalDateTime.parse("2026-10-01T00:00"), LocalDateTime.parse("2026-12-01T00:00"), 10)).isEmpty();
        assertThat(Files.exists(quarantined)).isFalse();
        assertThat(Files.exists(root.resolve(".store.lock"))).isTrue();
    }

    @Test void retentionSettingIsClampedToSevenThroughThreeThousandSixHundredFiftyDays() {
        db.setting(LogSettingsService.RETENTION_DAYS, "1");
        assertThat(db.settings.current().retentionDays()).isEqualTo(7);
        db.setting(LogSettingsService.RETENTION_DAYS, "999999");
        assertThat(db.settings.current().retentionDays()).isEqualTo(3650);
        db.setting(LogSettingsService.RETENTION_DAYS, "");
        assertThat(db.settings.current().retentionDays()).isEqualTo(90);
    }

    @Test void updateValidatesRangesAndPatterns() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> db.settings.update(6, true, 85, List.of(), true)).hasMessageContaining("7~3650");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> db.settings.update(3651, true, 85, List.of(), true)).hasMessageContaining("7~3650");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> db.settings.update(90, true, 85, List.of("("), true)).hasMessageContaining("정규식");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> db.settings.update(90, true, 85, List.of(".*"), true)).hasMessageContaining("빈 문자열");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> db.settings.update(90, true, 85, List.of("(a+)+b"), true)).hasMessageContaining("오래");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> db.settings.update(90, true, 85, java.util.Collections.nCopies(21, "abc"), true)).hasMessageContaining("20개");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> db.settings.update(90, true, 85, List.of("a".repeat(201)), true)).hasMessageContaining("200자");
    }

    @Test void aRunThatStartsJustBeforeTheHourUsesThatHoursCutoff() throws Exception {
        // 스케줄러가 정각 실행을 몇 밀리초 일찍 시작하면(00:59:59.99x) 시 단위 내림이 한 시간 전 기준이 되어,
        // 그 실행에서는 새로 만료된 시간대를 지우지 못하고 다음 실행에서야 지웠다.
        assertThat(LogRetentionService.cutoff(LocalDateTime.of(2026, 11, 24, 16, 0, 0), 7)).isEqualTo(LocalDateTime.of(2026, 11, 17, 16, 0));
        assertThat(LogRetentionService.cutoff(LocalDateTime.of(2026, 11, 24, 15, 59, 59, 998_000_000), 7)).isEqualTo(LocalDateTime.of(2026, 11, 17, 16, 0));
        assertThat(LogRetentionService.cutoff(LocalDateTime.of(2026, 11, 24, 15, 59, 55), 7)).isEqualTo(LocalDateTime.of(2026, 11, 17, 16, 0));
        assertThat(LogRetentionService.cutoff(LocalDateTime.of(2026, 11, 24, 15, 59, 54, 999_000_000), 7)).isEqualTo(LocalDateTime.of(2026, 11, 17, 15, 0));
        assertThat(LogRetentionService.cutoff(LocalDateTime.of(2026, 11, 24, 16, 1, 0), 7)).isEqualTo(LocalDateTime.of(2026, 11, 17, 16, 0));

        db.setting(LogSettingsService.RETENTION_DAYS, "7");
        db.clock.set("2026-11-17T15:10:00Z");
        db.send(null, "c1", List.of(entry("2026-11-17T15:05:00Z", "a", "expires at 16:00 a week later")));
        db.clock.set("2026-11-17T17:30:00Z");
        db.retention.sealDue();
        db.clock.set("2026-11-24T15:59:50Z");
        assertThat(db.retention.purgeExpired()).isZero();          // 아직 보관 기간 안
        db.clock.set("2026-11-24T15:59:59.998Z");
        assertThat(db.retention.purgeExpired()).isEqualTo(1);      // 정각 실행이 조금 일찍 시작해도 지운다
    }

    @Test void purgeScheduleDefaultsTo0340AndCanBeChangedByProperty() throws Exception {
        // 기본 주기는 매일 03:40 그대로이고, deployops.logs.retention-cron 으로만 바꿀 수 있다(시험·점검용).
        String cron = LogRetentionService.class.getMethod("scheduledPurge")
            .getAnnotation(org.springframework.scheduling.annotation.Scheduled.class).cron();
        assertThat(cron).isEqualTo("${deployops.logs.retention-cron:0 40 3 * * *}");

        var defaults = new org.springframework.mock.env.MockEnvironment();
        String resolved = defaults.resolveRequiredPlaceholders(cron);
        assertThat(resolved).isEqualTo("0 40 3 * * *");
        var daily = org.springframework.scheduling.support.CronExpression.parse(resolved);
        assertThat(daily.next(LocalDateTime.of(2026, 11, 24, 0, 0))).isEqualTo(LocalDateTime.of(2026, 11, 24, 3, 40));
        assertThat(daily.next(LocalDateTime.of(2026, 11, 24, 3, 40))).isEqualTo(LocalDateTime.of(2026, 11, 25, 3, 40));

        var overridden = new org.springframework.mock.env.MockEnvironment().withProperty("deployops.logs.retention-cron", "0 * * * * *");
        String everyMinute = overridden.resolveRequiredPlaceholders(cron);
        assertThat(everyMinute).isEqualTo("0 * * * * *");
        assertThat(org.springframework.scheduling.support.CronExpression.parse(everyMinute).next(LocalDateTime.of(2026, 11, 24, 0, 0, 30)))
            .isEqualTo(LocalDateTime.of(2026, 11, 24, 0, 1));
    }
}
