package com.portfolio.deployops.dto;

import java.util.List;

public record RuntimeBindingForm(Long componentId, String mode, Long revisionId,
                                 boolean persistentLogs, int tmpMiB, String reason, @tools.jackson.databind.annotation.JsonDeserialize(using=com.portfolio.deployops.domain.StrictStopGraceDeserializer.class) Integer stopGraceSeconds,
                                 List<String> writableDirectories) {
    public RuntimeBindingForm(Long componentId, String mode, Long revisionId, boolean persistentLogs,
                              int tmpMiB, String reason, Integer stopGraceSeconds) {
        this(componentId, mode, revisionId, persistentLogs, tmpMiB, reason, stopGraceSeconds, null);
    }
    public RuntimeBindingForm(Long componentId, String mode, Long revisionId, boolean persistentLogs,
                              int tmpMiB, String reason) {
        this(componentId, mode, revisionId, persistentLogs, tmpMiB, reason, null, null);
    }
}
