package com.portfolio.deployops.domain;

import java.time.LocalDateTime;
import lombok.Data;

/** 실제 hosted·component/asset ID·contentsFingerprint 를 고정한 승인 삭제 요청. */
@Data
public class NexusDependencyDeleteRequest {
    private String id;
    private Long projectId;
    private Long requesterId;
    private Long approverId;
    private String reason;
    private String decisionReason;
    private String repositoryName;
    private String nexusBaseUrl;
    private String targetKind;
    private String componentId;
    private String assetId;
    private String coordGroup;
    private String coordArtifact;
    private String coordVersion;
    private String inventoryJson;
    private String contentsFingerprint;
    private String policyJson;
    private String status;
    private String errorCode;
    private String message;
    private String resultJson;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private LocalDateTime approvedAt;
    private LocalDateTime finishedAt;
}
