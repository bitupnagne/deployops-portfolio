package com.portfolio.deployops.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 기본 알림 구현: 아무것도 보내지 않고 로그 한 줄만 남긴다.
 * r19 범위는 화면 브리핑까지다(의도된 동작). UMS 문자 발송은 {@link IncidentNotifier} 를 구현한 Bean 을 따로 붙인다.
 */
@Slf4j
@Component
public class NoopIncidentNotifier implements IncidentNotifier {
    @Override
    public void notify(Notice notice) {
        log.info("log watch incident would be notified (no sender configured): incident={} verdict={} severity={} project={} env={} servers={}",
            notice.incidentId(), notice.verdict(), notice.severity(), notice.projectId(), notice.environment(), notice.serverNames());
    }
}
