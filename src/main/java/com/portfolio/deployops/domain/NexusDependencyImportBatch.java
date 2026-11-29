package com.portfolio.deployops.domain;

import java.time.LocalDateTime;
import lombok.Data;

/** 승인 반입 batch. manifestHash·bindingGeneration·preflightHash 가 승인의 결속 대상이다. */
@Data
public class NexusDependencyImportBatch {
    private String id;
    private Long projectId;
    private Long createdById;
    private Long requesterId;
    private Long approverId;
    private String requestReason;
    private String decisionReason;
    private String status;
    private String errorCode;
    private String message;
    private String manifestHash;
    private String reportHash;
    private String collectorVersion;
    private String clientStatus;
    private String serverStatus;
    private String analysisJson;
    private String repositoryName;
    private String repositoryFormat;
    private String nexusBaseUrl;
    private String pathNamespace;
    private String bindingGeneration;
    private String preflightHash;
    private String approvedPreflightHash;
    private int fileCount;
    private long totalBytes;
    private boolean remoteStarted;
    private boolean cancelRequested;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private LocalDateTime approvedAt;
    private LocalDateTime finishedAt;
}
