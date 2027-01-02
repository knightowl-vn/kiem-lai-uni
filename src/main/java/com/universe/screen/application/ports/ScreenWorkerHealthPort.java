package com.universe.screen.application.ports;

import java.time.Instant;
import java.util.List;

/**
 * Screen outbound port for durable Media Worker health &amp; capacity snapshots.
 */
public interface ScreenWorkerHealthPort {

    record WorkerHealthView(
            String workerId,
            String displayName,
            String runtimeRole,
            String observedState,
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

    record WorkerHealthOverview(
            WorkerHealthView primary,
            List<WorkerHealthView> workers
    ) {
    }

    List<WorkerHealthView> listWorkerHealth();

    WorkerHealthView getPrimaryWorkerHealth();

    default WorkerHealthOverview getWorkerHealthOverview() {
        List<WorkerHealthView> workers = listWorkerHealth();
        List<WorkerHealthView> safeWorkers = workers != null ? workers : List.of();
        WorkerHealthView primary = !safeWorkers.isEmpty()
                ? safeWorkers.get(0)
                : getPrimaryWorkerHealth();
        return new WorkerHealthOverview(primary, safeWorkers);
    }

    default WorkerHealthOverview getWorkerHealthOverviewWithPendingJobs(long pendingPackagingJobs) {
        return getWorkerHealthOverview();
    }
}
