package com.portfolio.deployops.view;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 화면에 보이는 시각의 한 가지 규칙(r18 V06·W1): 모두 한국 시각(KST)으로 보여 준다.
 *
 * <p>DB 와 API 의 {@link LocalDateTime} 은 서버 JVM 시간대의 벽시계 시각이다. 서버가 UTC 로 돌면 화면마다
 * 9시간 다른 값이 섞였다. 저장 값과 API 계약은 그대로 두고, 화면에 그릴 때만 이 클래스로 KST 로 바꾼다.
 * 서버가 이미 KST 면 값은 달라지지 않는다.
 *
 * <ul>
 *   <li>템플릿: {@code ${T(com.portfolio.deployops.view.KstTime).format(value, 'yyyy-MM-dd HH:mm')}}</li>
 *   <li>스크립트: layout 의 {@code <meta name="deploy-server-offset-minutes">} 와 app.js 의 {@code DeployTime.kst()}</li>
 * </ul>
 */
public final class KstTime {
    public static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final Map<String, DateTimeFormatter> FORMATTERS = new ConcurrentHashMap<>();
    private static volatile ZoneId serverZone = ZoneId.systemDefault();

    private KstTime() { }

    /** 테스트용: 서버 시간대를 지정한다. null 이면 JVM 기본값으로 되돌린다. */
    public static void setServerZoneForTest(ZoneId zone) { serverZone = zone == null ? ZoneId.systemDefault() : zone; }

    public static ZoneId serverZone() { return serverZone; }

    /** 서버 시간대의 시각을 KST 벽시계 시각으로. */
    public static LocalDateTime toKst(LocalDateTime serverLocal) { return toKst(serverLocal, serverZone); }

    public static LocalDateTime toKst(LocalDateTime local, ZoneId zone) {
        return local == null ? null : local.atZone(zone).withZoneSameInstant(KST).toLocalDateTime();
    }

    /** KST 로 바꿔 주어진 형식으로. null 이면 "-". */
    public static String format(LocalDateTime serverLocal, String pattern) {
        if (serverLocal == null) return "-";
        return FORMATTERS.computeIfAbsent(pattern, DateTimeFormatter::ofPattern).format(toKst(serverLocal));
    }

    /** 오늘의 한국 날짜. 화면의 날짜 필터 기본값은 서버 시간대가 아니라 이 날짜다(r18 확인 랩 O1). */
    public static java.time.LocalDate todayKst() { return java.time.LocalDate.now(KST); }

    /**
     * 화면에서 고른 한국 날짜의 0시(KST)를 서버 시간대의 벽시계 시각으로(DB 비교용). 화면은 KST 로 보여 주므로
     * 날짜 필터도 KST 날짜로 해석해야 서버가 UTC·다른 시간대여도 보이는 날짜와 조회 범위가 같다.
     */
    public static LocalDateTime kstDayStartOnServer(java.time.LocalDate kstDate) {
        return kstDate.atStartOfDay(KST).withZoneSameInstant(serverZone).toLocalDateTime();
    }

    /** 지금 이 순간 서버 시간대가 UTC 보다 몇 분 앞서는가(스크립트가 서버 시각 문자열을 KST 로 바꿀 때 쓴다). */
    public static int serverOffsetMinutes() {
        return serverZone.getRules().getOffset(java.time.Instant.now()).getTotalSeconds() / 60;
    }
}
