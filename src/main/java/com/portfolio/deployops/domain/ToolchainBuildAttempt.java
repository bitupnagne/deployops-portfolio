package com.portfolio.deployops.domain;

import java.time.LocalDateTime;
import lombok.Data;

/**
 * 중앙 factory 생성 시도의 영속 상태기계(spec 7.2).
 * QUEUED → RESOLVING → BUILDING → VERIFYING → PREPARING_RUNNERS → APPLYING → READY, 분기 FAILED / UNKNOWN.
 * activeSpecHash 는 끝나지 않은 시도에만 값이 있어 같은 spec 의 진행 중 시도를 DB UNIQUE 로 하나로 제한한다.
 */
@Data
public class ToolchainBuildAttempt {
    private String id;
    private String specHash;
    private String activeSpecHash;
    private String family;
    private String kind;
    private String canonicalSpec;
    private String materialsJson;
    private String materialHash;
    private String recipeHash;
    private String status;
    private String triggerState;
    private String leaseOwner;
    private LocalDateTime leaseUntil;
    private Long factoryProjectId;
    private String factoryRef;
    private String factoryCommit;
    private String imageRepository;
    private String imageTag;
    private Long pipelineId;
    private Long jobId;
    private Long imageId;
    private String runnerPreparation;
    private String errorCode;
    private String message;
    private Long requestedById;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private LocalDateTime triggeredAt;
    private LocalDateTime finishedAt;
}
