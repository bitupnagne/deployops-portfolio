package com.portfolio.deployops.domain;

import java.time.LocalDateTime;
import lombok.Data;

/** batch 의 inventory 한 줄. action 은 원격 사전검사(NEW/SAME_CONTENT/CONFLICT), status 는 수신·게시 진행. */
@Data
public class NexusDependencyImportItem {
    private String id;
    private String batchId;
    private String targetPath;
    private String pathSha256;
    private long sizeBytes;
    private String sha256;
    private String itemRole;
    private String coordGroup;
    private String coordArtifact;
    private String coordVersion;
    private String coordClassifier;
    private String coordExtension;
    private String origins;
    private String uploadId;
    private String action;
    private String remoteSha256;
    private String status;
    private String checksumStatus;
    private int attempts;
    private String message;
    private LocalDateTime updatedAt;
}
