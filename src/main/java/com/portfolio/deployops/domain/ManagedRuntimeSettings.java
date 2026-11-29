package com.portfolio.deployops.domain;

import java.util.List;

/** 승인 계획에 고정하는 값. 암호문과 환경 변수 내용은 포함하지 않는다. */
public record ManagedRuntimeSettings(Long componentId, String mode, Long revisionId,
                                     String recordFingerprint, boolean persistentLogs, int tmpMiB, @tools.jackson.databind.annotation.JsonDeserialize(using=com.portfolio.deployops.domain.StrictStopGraceDeserializer.class) Integer stopGraceSeconds,
                                     @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY) List<String> writableDirectories) {
    public ManagedRuntimeSettings {
        stopGraceSeconds = StopGrace.seconds(stopGraceSeconds);
        writableDirectories = writableDirectories == null ? List.of() : List.copyOf(writableDirectories);
    }
    public ManagedRuntimeSettings(Long componentId, String mode, Long revisionId, String recordFingerprint,
                                  boolean persistentLogs, int tmpMiB, Integer stopGraceSeconds) {
        this(componentId, mode, revisionId, recordFingerprint, persistentLogs, tmpMiB, stopGraceSeconds, List.of());
    }
    public ManagedRuntimeSettings(Long componentId, String mode, Long revisionId, String recordFingerprint,
                                  boolean persistentLogs, int tmpMiB) {
        this(componentId, mode, revisionId, recordFingerprint, persistentLogs, tmpMiB, null, List.of());
    }
}
