package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.interfaces.MediaWorkerHealthContract;
import com.universe.media.contracts.interfaces.MediaWorkerHealthContract.WorkerHealthSnapshotDTO;
import com.universe.screen.application.ports.ScreenWorkerHealthPort;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;

@Component
public class ScreenWorkerHealthAdapter implements ScreenWorkerHealthPort {

    private final MediaWorkerHealthContract healthContract;

    public ScreenWorkerHealthAdapter(MediaWorkerHealthContract healthContract) {
        this.healthContract = Objects.requireNonNull(healthContract, "healthContract cannot be null.");
    }

    @Override
    public List<WorkerHealthView> listWorkerHealth() {
        return healthContract.listWorkerHealthSnapshots().stream()
                .map(ScreenWorkerHealthAdapter::map)
                .toList();
    }

    @Override
    public WorkerHealthView getPrimaryWorkerHealth() {
        return map(healthContract.getPrimaryWorkerHealthSnapshot());
    }

    @Override
    public WorkerHealthOverview getWorkerHealthOverview() {
        return mapOverview(healthContract.getWorkerHealthOverview());
    }

    @Override
    public WorkerHealthOverview getWorkerHealthOverviewWithPendingJobs(long pendingPackagingJobs) {
        return mapOverview(healthContract.getWorkerHealthOverviewWithPendingJobs(pendingPackagingJobs));
    }

    private static WorkerHealthOverview mapOverview(MediaWorkerHealthContract.WorkerHealthOverviewDTO overview) {
        List<WorkerHealthView> workers = overview.workers() != null
                ? overview.workers().stream().map(ScreenWorkerHealthAdapter::map).toList()
                : List.of();
        WorkerHealthView primary = overview.primary() != null
                ? map(overview.primary())
                : (!workers.isEmpty() ? workers.get(0) : null);
        return new WorkerHealthOverview(primary, workers);
    }

    private static WorkerHealthView map(WorkerHealthSnapshotDTO d) {
        return new WorkerHealthView(
                d.workerId(),
                d.displayName(),
                d.runtimeRole(),
                d.observedState() != null ? d.observedState().name() : "UNKNOWN",
                d.softwareVersion(),
                d.protocolVersion(),
                d.versionCompatible(),
                d.storageRootId(),
                d.acceptingUploads(),
                d.activeSourceTransfers(),
                d.activeSourceValidations(),
                d.activePackagingJobs(),
                d.maxPackagingConcurrency(),
                d.pendingPackagingJobs(),
                d.sourceFreeBytes(),
                d.sourceTotalBytes(),
                d.scratchFreeBytes(),
                d.scratchTotalBytes(),
                d.checkpointUsedBytes(),
                d.checkpointCount(),
                d.r2HealthState(),
                d.r2HealthReason(),
                d.r2HealthObservedAt(),
                d.dbHealthState(),
                d.tunnelConnectivityState(),
                d.ffmpegReady(),
                d.uploadListenerReady(),
                d.lastHeartbeatAt(),
                d.startedAt(),
                d.storageAlertActive(),
                d.actionableNotice()
        );
    }
}
