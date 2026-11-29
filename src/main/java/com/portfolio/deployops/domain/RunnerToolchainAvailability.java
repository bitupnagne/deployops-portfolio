package com.portfolio.deployops.domain;

import java.time.LocalDateTime;

/** A historical observation, never a substitute for a fresh use-time probe. */
public record RunnerToolchainAvailability(Long projectId, String specHash, Long runnerId, Long serverId,
    String agentBindingId, String managerSystemId, String daemonId, String reference, String configDigest, String platform,
    String runnerConfigHash, LocalDateTime checkedAt) { }
