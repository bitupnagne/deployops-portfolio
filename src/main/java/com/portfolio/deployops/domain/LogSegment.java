package com.portfolio.deployops.domain;

import java.time.LocalDateTime;

/**
 * r18 중앙 로그 세그먼트 인덱스 행(log_segment). 시각은 모두 UTC LocalDateTime.
 * source: CONTAINER | NGINX_ACCESS | NGINX_ERROR, state: OK | MISSING | DAMAGED.
 */
public record LogSegment(Long id, long serverId, String serverName, String source, Long projectId, Long componentId,
                         String environment, String containerName, LocalDateTime hourStart, int seq, String relPath,
                         LocalDateTime firstTs, LocalDateTime lastTs, long lineCount, long rawBytes, long committedLength,
                         boolean sealed, String sha256, String prevSha256, String state, LocalDateTime createdAt,
                         LocalDateTime sealedAt) {
    public static final String SOURCE_CONTAINER = "CONTAINER";
    public static final String SOURCE_NGINX_ACCESS = "NGINX_ACCESS";
    public static final String SOURCE_NGINX_ERROR = "NGINX_ERROR";
    public static final String STATE_OK = "OK";
    public static final String STATE_MISSING = "MISSING";
    public static final String STATE_DAMAGED = "DAMAGED";
}
