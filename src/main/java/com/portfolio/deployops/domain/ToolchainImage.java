package com.portfolio.deployops.domain;

import java.time.LocalDateTime;
import lombok.Data;

/** 검증된 조합 이미지. specHash 당 하나(UNIQUE)이며 만든 뒤 바꾸지 않는다. */
@Data
public class ToolchainImage {
    private Long id;
    private String specHash;
    private String family;
    private String kind;
    private String canonicalSpec;
    private String displayName;
    private String recipeHash;
    private String materialHash;
    private String imageRepository;
    private String imageTag;
    private String manifestDigest;
    private String configDigest;
    private String platform;
    private String attestedVersions;
    private String attemptId;
    private String factoryCommit;
    private Long pipelineId;
    private Long jobId;
    private LocalDateTime verifiedAt;

    /** 실행에 쓰는 고정 참조(repository@sha256:...). */
    public String reference() { return imageRepository + "@" + manifestDigest; }
}
