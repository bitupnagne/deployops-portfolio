package com.portfolio.deployops.domain;

import java.time.LocalDateTime;
import lombok.Data;

/**
 * 프로젝트(또는 배포 단위)의 빌드 환경 준비 요청. 같은 spec 의 시도는 여러 요청이 공유한다.
 * 상태: WAITING(시도 진행 중) → READY(binding 적용) / STALE(그 사이 선택이 바뀌어 적용 안 함) / FAILED.
 */
@Data
public class ToolchainRequest {
    private String id;
    private Long projectId;
    private String scopeKey;
    private String kind;
    private String specHash;
    private String planHash;
    private String idempotencyKey;
    private Long requesterId;
    private String reason;
    private long expectedGeneration;
    private String attemptId;
    private Long imageId;
    private String status;
    private String errorCode;
    private String message;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private LocalDateTime finishedAt;
}
