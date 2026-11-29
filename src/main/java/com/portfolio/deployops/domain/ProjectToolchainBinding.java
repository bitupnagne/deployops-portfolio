package com.portfolio.deployops.domain;

import java.time.LocalDateTime;
import lombok.Data;

/** 프로젝트 기본(scopeKey "*") 또는 배포 단위(scopeKey "component:{id}")의 선택. generation CAS 로만 바꾼다. */
@Data
public class ProjectToolchainBinding {
    public static final String DEFAULT_SCOPE = "*";
    private Long projectId;
    private String scopeKey;
    private String kind;
    private Long imageId;
    private String specHash;
    private long generation;
    private String requestId;
    private Long updatedById;
    private LocalDateTime updatedAt;

    public static String scopeKey(Long componentId) {
        return componentId == null ? DEFAULT_SCOPE : "component:" + componentId;
    }
}
