package com.portfolio.deployops.service;

import java.time.LocalDateTime;

/**
 * r19 AI 로그 감시의 알림 연결 지점.
 *
 * <p>사건이 장애(OUTAGE)로 판정되고 심각도가 설정 기준(기본 4) 이상일 때, 사건마다 한 번 부른다
 * (해결한 사건이 다시 나타나면 다시 부른다). AI 판단을 기다리는 사건은 판단이 끝난 뒤에 부른다.
 *
 * <p>지금은 문자를 보내지 않는다. 기본 구현 {@link NoopIncidentNotifier} 는 로그 한 줄만 남긴다.
 * 나중에 사내 UMS 문자 발송을 붙일 때는 이 인터페이스를 구현한 Spring Bean 을 하나 더 만들면 된다
 * (등록된 구현을 모두 부른다. 받는 사람·문구·발송 시간대·중복 억제는 그 구현이 정한다).
 * 구현은 오래 걸리면 안 된다(감시 주기 스레드에서 불린다). 예외는 감시가 잡아 로그로만 남긴다.
 */
public interface IncidentNotifier {

    /** 알림에 쓸 사건 요약. 시각은 UTC, reason·actions 는 화면에 보이는 그대로(가린 값). */
    record Notice(long incidentId, String verdict, int severity, Long projectId, String projectName, String environment,
                  String serverNames, String reason, String actions, String judgeSource, LocalDateTime lastSeenAtUtc,
                  long occurrenceCount, String link) { }

    void notify(Notice notice);
}
