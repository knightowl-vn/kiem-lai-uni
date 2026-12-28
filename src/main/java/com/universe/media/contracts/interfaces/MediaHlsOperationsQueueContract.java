package com.universe.media.contracts.interfaces;

import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingProgressDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalJobRequestResultDTO;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Public Media contract exposing bounded, read-only central HLS packaging queue telemetry and
 * safe operator actions (cancel / retry) over the existing {@code media_video_packaging_jobs}
 * persistence queue (Phase D — Central Media Operations Queue).
 *
 * <p>Never introduces a second queue implementation, never performs per-row scratch/R2 scans,
 * and derives worker status strictly from real scheduler/heartbeat evidence.
 */
public interface MediaHlsOperationsQueueContract {

    enum WorkerHealthState {
        ONLINE,
        STALE,
        OFFLINE,
        HALTED
    }

    enum StorageHealthState {
        HEALTHY,
        DEGRADED_OPEN,
        UNKNOWN
    }

    record OperationsQueueSummaryDTO(
            WorkerHealthState workerHealthState,
            String workerId,
            Instant lastWorkerHeartbeatAt,
            int workerConcurrency,
            long waitingCount,
            long activeCount,
            long failedCount,
            long recentCompletedCount,
            long cancelledCount,
            StorageHealthState storageHealthState,
            String storageHealthReason
    ) {
    }

    record OperationsQueueJobDTO(
            UUID jobId,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            String sourceFilename,
            String jobIntent,
            String status,
            List<String> requestedRenditions,
            String encodingProfile,
            int attemptCount,
            int maxAttempts,
            boolean cancellable,
            boolean retryEligible,
            boolean checkpointRetained,
            PackagingProgressDTO progress,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant heartbeatAt,
            Instant nextAttemptAt,
            Instant completedAt
    ) {
    }

    record OperationsQueuePageDTO(
            OperationsQueueSummaryDTO summary,
            List<OperationsQueueJobDTO> items,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {
        public OperationsQueuePageDTO {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    /**
     * Returns a bounded paginated view of HYBRID HLS packaging jobs ordered by active ({@code LEASED})
     * first, then waiting ({@code PENDING}) in scheduler FIFO order, then recent terminal jobs.
     *
     * @param statusFilter    ALL, ACTIVE, WAITING, FAILED, COMPLETED, CANCELLED (case-insensitive)
     * @param assetIdsOrNull  optional set of allowed asset IDs (e.g. from Screen title/episode search); null = all
     * @param page            0-based page index
     * @param size            bounded page size (clamped to 1..50)
     */
    OperationsQueuePageDTO getOperationsQueuePage(
            String statusFilter,
            Collection<UUID> assetIdsOrNull,
            int page,
            int size
    );

    /**
     * Safely cancels an active (PENDING/LEASED) packaging job by jobId using existing fenced cancellation.
     */
    boolean cancelJobById(UUID jobId, String reason);

    /**
     * Retries an eligible terminal FAILED packaging job through the existing incremental/initial contract,
     * preserving retained verified local checkpoints so upload retries avoid video re-encoding.
     */
    IncrementalJobRequestResultDTO retryFailedJobById(UUID jobId, String idempotencyKey);
}
