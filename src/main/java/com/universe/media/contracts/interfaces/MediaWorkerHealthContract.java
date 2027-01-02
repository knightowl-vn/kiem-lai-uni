package com.universe.media.contracts.interfaces;

import java.time.Instant;
import java.util.List;

/**
 * Consumer-neutral public contract exposing durable Worker node health and operational telemetry
 * to Admin interfaces without leaking Media internals or performing live R2/disk scans on Web polls.
 */
public interface MediaWorkerHealthContract {

    int CURRENT_PROTOCOL_VERSION = 1;

    enum ObservedWorkerState {
        ONLINE_IDLE,
        ONLINE_BUSY,
        STALE,
        OFFLINE,
        STORAGE_LOW,
        INCOMPATIBLE_VERSION,
        UNKNOWN
    }

    record WorkerHealthSnapshotDTO(
            String workerId,
            String displayName,
            String runtimeRole,
            ObservedWorkerState observedState,
            String softwareVersion,
            int protocolVersion,
            boolean versionCompatible,
            String storageRootId,
            boolean acceptingUploads,
            int activeSourceTransfers,
            int activeSourceValidations,
            int activePackagingJobs,
            int maxPackagingConcurrency,
            long pendingPackagingJobs,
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
            String tunnelConnectivityState,
            boolean ffmpegReady,
            boolean uploadListenerReady,
            Instant lastHeartbeatAt,
            Instant startedAt,
            boolean storageAlertActive,
            String actionableNotice
    ) {
    }

    record WorkerHealthOverviewDTO(
            WorkerHealthSnapshotDTO primary,
            List<WorkerHealthSnapshotDTO> workers
    ) {
    }

    List<WorkerHealthSnapshotDTO> listWorkerHealthSnapshots();

    WorkerHealthSnapshotDTO getPrimaryWorkerHealthSnapshot();

    default WorkerHealthOverviewDTO getWorkerHealthOverview() {
        List<WorkerHealthSnapshotDTO> workers = listWorkerHealthSnapshots();
        List<WorkerHealthSnapshotDTO> safeWorkers = workers != null ? workers : List.of();
        WorkerHealthSnapshotDTO primary = !safeWorkers.isEmpty()
                ? safeWorkers.get(0)
                : getPrimaryWorkerHealthSnapshot();
        return new WorkerHealthOverviewDTO(primary, safeWorkers);
    }

    /**
     * Evaluates durable worker heartbeats reusing an already-computed {@code pendingPackagingJobs}
     * count from the same read transaction to avoid duplicate packaging status aggregation SQLs.
     */
    default WorkerHealthOverviewDTO getWorkerHealthOverviewWithPendingJobs(long pendingPackagingJobs) {
        return getWorkerHealthOverview();
    }
}
