package com.portfolio.deployops.domain;

import java.time.LocalDateTime;

/**
 * r19 AI 로그 감시 사건(log_watch_incident). 같은 시그니처의 오류를 한 행으로 묶는다. 시각은 모두 UTC.
 *
 * <p>verdict: OUTAGE(장애) | ERROR(오류) | TRANSIENT(일시 오류) | IGNORE(무시), judgeSource: AI | RULE,
 * status: NEW | ACK | RESOLVED. excerpt 는 가린(마스킹) 대표 발췌다.
 */
public record LogWatchIncident(Long id, String signature, Long projectId, String environment, String source,
                               String exceptionClass, String normalizedText, String serverIds, String serverNames,
                               String containerNames, Long lastServerId, LocalDateTime firstSeenAt, LocalDateTime lastSeenAt,
                               long occurrenceCount, int lastCycleCount, String excerpt, String searchHint, String verdict,
                               int severity, String reason, String actionItems, String judgeSource, String judgeNote,
                               String modelName, LocalDateTime judgedAt, boolean aiPending, String status, String ackedBy,
                               LocalDateTime ackedAt, String resolvedBy, LocalDateTime resolvedAt, int reopenedCount,
                               LocalDateTime notifiedAt, LocalDateTime createdAt, LocalDateTime updatedAt) {
    public static final String OUTAGE = "OUTAGE";
    public static final String ERROR = "ERROR";
    public static final String TRANSIENT = "TRANSIENT";
    public static final String IGNORE = "IGNORE";
    public static final String SOURCE_AI = "AI";
    public static final String SOURCE_RULE = "RULE";
    public static final String STATUS_NEW = "NEW";
    public static final String STATUS_ACK = "ACK";
    public static final String STATUS_RESOLVED = "RESOLVED";
}
