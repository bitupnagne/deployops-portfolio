package com.portfolio.deployops.view;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** r18 V06·W1: 화면 시각은 서버 시간대와 관계없이 한국 시각(KST)으로 보인다. 서버가 이미 KST 면 값이 바뀌지 않는다. */
class KstTimeTest {
    @AfterEach void reset() { KstTime.setServerZoneForTest(null); }

    @Test void aUtcServerValueIsShownNineHoursLater() {
        KstTime.setServerZoneForTest(ZoneOffset.UTC);
        LocalDateTime stored = LocalDateTime.of(2026, 11, 23, 18, 11, 3);
        assertThat(KstTime.toKst(stored)).isEqualTo(LocalDateTime.of(2026, 11, 24, 3, 11, 3));
        assertThat(KstTime.format(stored, "yyyy-MM-dd HH:mm:ss")).isEqualTo("2026-11-24 03:11:03");
        assertThat(KstTime.format(stored, "MM/dd HH:mm")).isEqualTo("11/24 03:11");
        assertThat(KstTime.serverOffsetMinutes()).isZero();
    }

    @Test void dateFiltersAreKstDaysOnAnyServerZone() {
        // r18 확인 랩 O1: JVM 이 UTC 보다 늦은 시간대(LA)일 때 기본 조회 범위가 지역 날짜로 잡혀 KST 기준 오늘의 요청이 빠졌다.
        KstTime.setServerZoneForTest(ZoneOffset.UTC);
        assertThat(KstTime.kstDayStartOnServer(java.time.LocalDate.of(2026, 11, 26))).isEqualTo(LocalDateTime.of(2026, 11, 25, 15, 0));
        KstTime.setServerZoneForTest(ZoneId.of("America/Los_Angeles"));
        // KST 11-27 0시 = LA 11-26 07:00: UTC 로 돌던 때 저장된 11-26 01~02시(서버 벽시계) 요청도 "오늘까지" 범위에 든다.
        assertThat(KstTime.kstDayStartOnServer(java.time.LocalDate.of(2026, 11, 27))).isEqualTo(LocalDateTime.of(2026, 11, 26, 7, 0));
        KstTime.setServerZoneForTest(ZoneId.of("Asia/Seoul"));
        assertThat(KstTime.kstDayStartOnServer(java.time.LocalDate.of(2026, 11, 26))).isEqualTo(LocalDateTime.of(2026, 11, 26, 0, 0));
        assertThat(KstTime.todayKst()).isEqualTo(java.time.LocalDate.now(ZoneId.of("Asia/Seoul")));
    }

    @Test void aKstServerValueIsUnchangedAndNullIsADash() {
        KstTime.setServerZoneForTest(ZoneId.of("Asia/Seoul"));
        LocalDateTime stored = LocalDateTime.of(2026, 12, 31, 23, 59, 59);
        assertThat(KstTime.toKst(stored)).isEqualTo(stored);
        assertThat(KstTime.format(stored, "yyyy-MM-dd HH:mm")).isEqualTo("2026-12-31 23:59");
        assertThat(KstTime.serverOffsetMinutes()).isEqualTo(540);
        assertThat(KstTime.format(null, "yyyy-MM-dd HH:mm")).isEqualTo("-");
        assertThat(KstTime.toKst(null)).isNull();
    }

    @Test void theTemplateExpressionUsedByThePagesWorksWithoutAnyBean() {
        KstTime.setServerZoneForTest(ZoneOffset.UTC);
        var parser = new org.springframework.expression.spel.standard.SpelExpressionParser();
        Object value = parser.parseExpression("T(com.portfolio.deployops.view.KstTime).format(#at, 'yyyy-MM-dd HH:mm')")
            .getValue(contextWith(LocalDateTime.of(2026, 11, 23, 18, 11)));
        assertThat(value).isEqualTo("2026-11-24 03:11");
    }

    private static org.springframework.expression.spel.support.StandardEvaluationContext contextWith(LocalDateTime at) {
        var context = new org.springframework.expression.spel.support.StandardEvaluationContext();
        context.setVariable("at", at);
        return context;
    }
}
