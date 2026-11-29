package com.portfolio.deployops.domain;

import java.time.LocalDateTime;
import lombok.Data;

/**
 * 승인된 빌드 환경 재료(spec 7.1): JDK/JRE archive, Maven·Gradle·Tomcat 배포본, base 이미지 digest.
 * 내부 RAW 저장소 + 상대경로 또는 허용 registry digest 만 받는다. 승인된 기록은 고치지 않고 새 revision 으로 등록한다.
 */
@Data
public class ToolchainMaterial {
    private Long id;
    private String materialKey;
    private int revision;
    private String materialType;
    private String vendor;
    private String version;
    private String os;
    private String arch;
    private String sourceKind;
    private String rawRepository;
    private String rawPath;
    private String registryReference;
    private String sha256;
    /** 승인 대기·승인 동안 "종류:SHA-256"(DB UNIQUE), 반려 시 NULL. 같은 내용의 동시 등록을 DB 가 막는다. */
    private String liveKey;
    private Long sizeBytes;
    private String configDigest;
    private String status;
    private Long requesterId;
    private Long approverId;
    private String reason;
    private String decisionReason;
    private String verificationJson;
    private LocalDateTime verifiedAt;
    private LocalDateTime createdAt;
    private LocalDateTime decidedAt;
}
