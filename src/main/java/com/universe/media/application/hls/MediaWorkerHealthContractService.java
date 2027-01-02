package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort.PackagingJobStatusCounts;
import com.universe.media.application.ports.MediaWorkerNodeRepositoryPort;
import com.universe.media.contracts.interfaces.MediaWorkerHealthContract;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaWorkerNode;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Authoritative DB-backed Worker health service translating persisted {@code media_worker_nodes}
 * heartbeats into truthful operator health snapshots without making live R2 or disk scans on polls.
 */
@Service
public class MediaWorkerHealthContractService implements MediaWorkerHealthContract {

    private final MediaWorkerNodeRepositoryPort workerNodeRepository;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepository;
    private final ClockPort clockPort;
    private final Duration staleThreshold;
    private final Duration offlineThreshold;
    private final long minFreeSourceBytes;
    private final long minFreeScratchBytes;

    @Autowired
    public MediaWorkerHealthContractService(
            MediaWorkerNodeRepositoryPort workerNodeRepository,
            MediaVideoPackagingJobRepositoryPort packagingJobRepository,
            ClockPort clockPort,
            @Value("${media.worker.heartbeat.stale-threshold:90s}") Duration staleThreshold,
            @Value("${media.worker.heartbeat.offline-threshold:180s}") Duration offlineThreshold,
            @Value("${media.worker.storage.min-free-source-bytes:536870912}") long minFreeSourceBytes,
            @Value("${media.worker.storage.min-free-scratch-bytes:536870912}") long minFreeScratchBytes
    ) {
        this.workerNodeRepository = Objects.requireNonNull(workerNodeRepository, "workerNodeRepository cannot be null.");
        this.packagingJobRepository = Objects.requireNonNull(packagingJobRepository, "packagingJobRepository cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        this.staleThreshold = staleThreshold != null ? staleThreshold : Duration.ofSeconds(90);
        this.offlineThreshold = offlineThreshold != null ? offlineThreshold : Duration.ofSeconds(180);
        this.minFreeSourceBytes = Math.max(0L, minFreeSourceBytes);
        this.minFreeScratchBytes = Math.max(0L, minFreeScratchBytes);
    }

    @Override
    public List<WorkerHealthSnapshotDTO> listWorkerHealthSnapshots() {
        return getWorkerHealthOverview().workers();
    }

    @Override
    public WorkerHealthSnapshotDTO getPrimaryWorkerHealthSnapshot() {
        return getWorkerHealthOverview().primary();
    }

    @Override
    public WorkerHealthOverviewDTO getWorkerHealthOverview() {
        Instant now = clockPort.now();
        PackagingJobStatusCounts counts = packagingJobRepository.summarizeStatusCounts(
                MediaVideoPackagingMode.HYBRID,
                now.minus(Duration.ofHours(24))
        );
        return getWorkerHealthOverviewWithPendingJobs(counts.waitingCount());
    }

    @Override
    public WorkerHealthOverviewDTO getWorkerHealthOverviewWithPendingJobs(long pendingPackagingJobs) {
        Instant now = clockPort.now();
        long safePending = Math.max(0L, pendingPackagingJobs);
        List<MediaWorkerNode> nodes = workerNodeRepository.findAllOrderedByHeartbeatDesc();
        List<WorkerHealthSnapshotDTO> snapshots = nodes.stream()
                .map(n -> evaluateNode(n, safePending, now))
                .toList();
        WorkerHealthSnapshotDTO primary = !snapshots.isEmpty()
                ? snapshots.get(0)
                : createNoRegisteredWorkerSnapshot(safePending);
        return new WorkerHealthOverviewDTO(primary, snapshots);
    }

    private static WorkerHealthSnapshotDTO createNoRegisteredWorkerSnapshot(long pendingJobs) {
        return new WorkerHealthSnapshotDTO(
                null,
                "Chưa có máy xử lý đăng ký",
                "UNKNOWN",
                ObservedWorkerState.OFFLINE,
                "UNKNOWN",
                0,
                false,
                null,
                false,
                0,
                0,
                0,
                1,
                pendingJobs,
                null,
                null,
                null,
                null,
                null,
                0,
                "UNKNOWN",
                null,
                null,
                "UNKNOWN",
                "UNKNOWN",
                false,
                false,
                null,
                null,
                false,
                "Chưa ghi nhận tín hiệu từ máy xử lý media. Phát video HLS công khai vẫn hoạt động bình thường."
        );
    }

    private WorkerHealthSnapshotDTO evaluateNode(MediaWorkerNode node, long pendingJobs, Instant now) {
        Duration age = Duration.between(node.lastHeartbeatAt(), now);
        boolean compatible = node.protocolVersion() == CURRENT_PROTOCOL_VERSION;
        boolean lowSource = node.sourceFreeBytes() != null && node.sourceFreeBytes() < minFreeSourceBytes;
        boolean lowScratch = node.scratchFreeBytes() != null && node.scratchFreeBytes() < minFreeScratchBytes;
        boolean storageAlert = lowSource || lowScratch;

        ObservedWorkerState state;
        String notice = null;
        if (age.compareTo(offlineThreshold) > 0) {
            state = ObservedWorkerState.OFFLINE;
            notice = "Máy xử lý không phản hồi quá ngưỡng ngoại tuyến. Phát HLS công khai không bị ảnh hưởng.";
        } else if (age.compareTo(staleThreshold) > 0) {
            state = ObservedWorkerState.STALE;
            notice = "Tín hiệu máy xử lý đang chậm — có thể máy đang tải nặng hoặc gián đoạn mạng.";
        } else if (!compatible) {
            state = ObservedWorkerState.INCOMPATIBLE_VERSION;
            notice = "Phiên bản giao thức Worker (" + node.protocolVersion() + ") không tương thích với Web (" + CURRENT_PROTOCOL_VERSION + ").";
        } else if (storageAlert) {
            state = ObservedWorkerState.STORAGE_LOW;
            notice = "Dung lượng đĩa khả dụng thấp — tạm ngưng nhận thêm tệp tải lên cho đến khi giải phóng dung lượng.";
        } else if (node.activePackagingJobs() > 0 || node.activeSourceTransfers() > 0 || node.activeSourceValidations() > 0) {
            state = ObservedWorkerState.ONLINE_BUSY;
        } else {
            state = ObservedWorkerState.ONLINE_IDLE;
        }

        if (notice == null && "DEGRADED_OPEN".equals(node.r2HealthState())) {
            notice = "Cổng bảo vệ lưu trữ R2 đang tạm ngắt: " + (node.r2HealthReason() != null ? node.r2HealthReason() : "Lỗi kết nối R2.");
        }

        String tunnelState = node.uploadListenerReady()
                ? (state == ObservedWorkerState.OFFLINE ? "UNKNOWN" : "CONFIGURED")
                : "UNKNOWN";

        return new WorkerHealthSnapshotDTO(
                node.workerId(),
                node.displayName(),
                node.runtimeRole(),
                state,
                node.softwareVersion(),
                node.protocolVersion(),
                compatible,
                node.storageRootId(),
                node.acceptingUploads() && state != ObservedWorkerState.OFFLINE && !storageAlert && compatible,
                node.activeSourceTransfers(),
                node.activeSourceValidations(),
                node.activePackagingJobs(),
                node.maxPackagingConcurrency(),
                pendingJobs,
                node.sourceFreeBytes(),
                node.sourceTotalBytes(),
                node.scratchFreeBytes(),
                node.scratchTotalBytes(),
                node.checkpointUsedBytes(),
                node.checkpointCount(),
                node.r2HealthState(),
                node.r2HealthReason(),
                node.r2HealthObservedAt(),
                node.dbHealthState(),
                tunnelState,
                node.ffmpegReady(),
                node.uploadListenerReady(),
                node.lastHeartbeatAt(),
                node.startedAt(),
                storageAlert,
                notice
        );
    }
}
