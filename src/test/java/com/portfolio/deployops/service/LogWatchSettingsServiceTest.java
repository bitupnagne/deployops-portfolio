package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

/** r19 감시 설정: 기본값(감시 꺼짐·AI 판단 켜짐), 범위 검증, 패턴 검증, 켤 때 시작 기준 시각. */
class LogWatchSettingsServiceTest {
    @TempDir Path root;

    private static LogWatchSettingsService.Form form(boolean enabled, Map<String, Integer> numbers, List<String> include, List<String> exclude) {
        return new LogWatchSettingsService.Form(enabled, true, numbers, "", include, exclude);
    }

    @Test
    @DisplayName("기본값: 감시 꺼짐, AI 판단 켜짐, 60초·30분·K=5·N=20, 보관은 로그 보관 일수")
    void defaults() throws Exception {
        try (var kit = new LogWatchTestKit(root)) {
            var s = kit.watchSettings.current();
            assertThat(s.enabled()).isFalse();
            assertThat(s.aiEnabled()).isTrue();
            assertThat(s.intervalSec()).isEqualTo(60);
            assertThat(s.maxCatchupMinutes()).isEqualTo(30);
            assertThat(s.aiMaxPerCycle()).isEqualTo(5);
            assertThat(s.http5xxPerMinute()).isEqualTo(20);
            assertThat(s.notifyMinSeverity()).isEqualTo(4);
            assertThat(kit.watchSettings.effectiveRetentionDays()).isEqualTo(90);
            kit.watchSetting(LogWatchSettingsService.INTERVAL_SEC, "5");   // DB 를 직접 고쳐도 범위로 자른다
            assertThat(kit.watchSettings.current().intervalSec()).isEqualTo(30);
        }
    }

    @Test
    @DisplayName("켜면 시작 기준 시각(직전 한 주기 전)을 남기고, 범위 밖 숫자·위험한 패턴은 거절한다")
    void updateValidatesAndRecordsStart() throws Exception {
        try (var kit = new LogWatchTestKit(root)) {
            var saved = kit.watchSettings.update(form(true, Map.of(LogWatchSettingsService.AI_MAX_PER_CYCLE, 3), List.of("결제 실패"),
                List.of("ClientAbortException")), LocalDateTime.parse("2026-11-23T01:30:00"));
            assertThat(saved.enabled()).isTrue();
            assertThat(saved.aiMaxPerCycle()).isEqualTo(3);
            assertThat(saved.startedAt()).isEqualTo(LocalDateTime.parse("2026-11-23T01:29:00"));
            assertThat(saved.includePatterns()).containsExactly("결제 실패");
            // 이미 켜져 있으면 시작 기준 시각은 그대로
            var again = kit.watchSettings.update(form(true, Map.of(), List.of(), List.of()), LocalDateTime.parse("2026-11-23T05:00:00"));
            assertThat(again.startedAt()).isEqualTo(LocalDateTime.parse("2026-11-23T01:29:00"));
            assertThatThrownBy(() -> kit.watchSettings.update(form(true, Map.of(LogWatchSettingsService.INTERVAL_SEC, 10), List.of(), List.of()),
                LocalDateTime.now())).isInstanceOf(ResponseStatusException.class).hasMessageContaining("30~600");
            assertThatThrownBy(() -> kit.watchSettings.update(form(true, Map.of(), List.of("(a+)+b"), List.of()), LocalDateTime.now()))
                .hasMessageContaining("오래 걸리는");
            assertThatThrownBy(() -> kit.watchSettings.update(form(true, Map.of(), List.of(".*"), List.of()), LocalDateTime.now()))
                .hasMessageContaining("빈 문자열");
            assertThatThrownBy(() -> kit.watchSettings.update(new LogWatchSettingsService.Form(true, true, Map.of(), "3", List.of(), List.of()),
                LocalDateTime.now())).hasMessageContaining("7~3650");
            assertThatThrownBy(() -> kit.watchSettings.update(new LogWatchSettingsService.Form(null, true, Map.of(), "", List.of(), List.of()),
                LocalDateTime.now())).hasMessageContaining("선택");
        }
    }
}
