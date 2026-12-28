package com.universe.screen.application.ports;

import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingProgressView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Screen-owned outbound port bridging the Central Media Operations Queue UI to Media's persistent
 * HLS packaging queue contract without leaking Media internals.
 */
public interface ScreenMediaOperationsPort {

    record WorkerAndQueueSummaryView(
            String workerHealthState,
            String workerId,
            Instant lastWorkerHeartbeatAt,
            int workerConcurrency,
            long waitingCount,
            long activeCount,
            long failedCount,
            long recentCompletedCount,
            long cancelledCount,
            String storageHealthState,
            String storageHealthReason
    ) {
    }

    record MediaQueueJobView(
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
            PackagingProgressView progress,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant heartbeatAt,
            Instant nextAttemptAt,
            Instant completedAt
    ) {
    }

    record MediaQueuePageView(
            WorkerAndQueueSummaryView summary,
            List<MediaQueueJobView> items,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {
        public MediaQueuePageView {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    MediaQueuePageView getOperationsQueuePage(
            String statusFilter,
            Collection<UUID> assetIdsOrNull,
            int page,
            int size
    );

    boolean cancelJobById(UUID jobId, String reason);

    IncrementalJobRequestOutcomeView retryFailedJobById(UUID jobId, String idempotencyKey);
}
