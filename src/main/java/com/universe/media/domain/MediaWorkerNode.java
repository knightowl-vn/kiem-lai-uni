package com.universe.media.domain;

import java.time.Instant;
import java.util.Objects;

/**
 * Pure domain snapshot of a durable Media Worker node and its latest observed health telemetry.
 */
public record MediaWorkerNode(
        String workerId,
        String displayName,
        String runtimeRole,
        String softwareVersion,
        int protocolVersion,
        String storageRootId,
        boolean acceptingUploads,
        int activeSourceTransfers,
        int activeSourceValidations,
        int activePackagingJobs,
        int maxPackagingConcurrency,
        Long sourceFreeBytes,
        Long sourceTotalBytes,
        Long scratchFreeBytes,
        Long scratchTotalBytes,
        Long checkpointUsedBytes,
        int checkpointCount,
        String r2HealthState,
        String r2HealthReason,
        Instant r2HealthObservedAt,
        String dbHealthState,
        boolean ffmpegReady,
        boolean uploadListenerReady,
        String capabilitiesJson,
        Instant lastHeartbeatAt,
        Instant startedAt,
        Instant updatedAt
) {
    public MediaWorkerNode {
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId cannot be blank.");
        }
        workerId = workerId.trim();
        displayName = (displayName != null && !displayName.isBlank()) ? displayName.trim() : workerId;
        runtimeRole = (runtimeRole != null && !runtimeRole.isBlank()) ? runtimeRole.trim() : "LOCAL_DEV_INTEGRATED";
        softwareVersion = (softwareVersion != null && !softwareVersion.isBlank()) ? softwareVersion.trim() : "unknown";
        protocolVersion = Math.max(1, protocolVersion);
        maxPackagingConcurrency = Math.max(1, maxPackagingConcurrency);
        activeSourceTransfers = Math.max(0, activeSourceTransfers);
        activeSourceValidations = Math.max(0, activeSourceValidations);
        activePackagingJobs = Math.max(0, activePackagingJobs);
        checkpointCount = Math.max(0, checkpointCount);
        r2HealthState = (r2HealthState != null && !r2HealthState.isBlank()) ? r2HealthState.trim() : "UNKNOWN";
        dbHealthState = (dbHealthState != null && !dbHealthState.isBlank()) ? dbHealthState.trim() : "UNKNOWN";
        Objects.requireNonNull(lastHeartbeatAt, "lastHeartbeatAt cannot be null.");
        Objects.requireNonNull(startedAt, "startedAt cannot be null.");
        Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
    }
}
