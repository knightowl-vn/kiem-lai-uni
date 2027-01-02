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
            Instant attemptStartedAt,
            Instant nextAttemptAt,
            Instant completedAt
    ) {
        public MediaQueueJobView(
                UUID jobId, UUID assetId, UUID sourceVersionId, int sourceVersionNumber,
                String sourceFilename, String jobIntent, String status,
                List<String> requestedRenditions, String encodingProfile,
                int attemptCount, int maxAttempts, boolean cancellable, boolean retryEligible,
                boolean checkpointRetained, PackagingProgressView progress, String lastError,
                Instant createdAt, Instant updatedAt, Instant heartbeatAt, Instant nextAttemptAt, Instant completedAt
        ) {
            this(jobId, assetId, sourceVersionId, sourceVersionNumber, sourceFilename, jobIntent, status,
                    requestedRenditions, encodingProfile, attemptCount, maxAttempts, cancellable, retryEligible,
                    checkpointRetained, progress, lastError, createdAt, updatedAt, heartbeatAt, null, nextAttemptAt, completedAt);
        }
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

    record WorkspacePackagingWindowView(
            long waitingCount,
            long activeCount,
            long failedCount,
            long recentCompletedCount,
            long cancelledCount,
            List<MediaQueueJobView> items,
            long totalElements
    ) {
        public WorkspacePackagingWindowView {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    record JobStatusSummaryView(
            UUID jobId,
            String status,
            Instant completedAt
    ) {
    }

    MediaQueuePageView getOperationsQueuePage(
            String statusFilter,
            Collection<UUID> assetIdsOrNull,
            int page,
            int size
    );

    default WorkspacePackagingWindowView getWorkspacePackagingWindow(
            String statusFilter,
            Collection<UUID> assetIdsOrNull,
            int limit
    ) {
        MediaQueuePageView page = getOperationsQueuePage(statusFilter, assetIdsOrNull, 0, Math.max(1, Math.min(50, limit)));
        if (page == null) {
            return new WorkspacePackagingWindowView(0L, 0L, 0L, 0L, 0L, List.of(), 0L);
        }
        WorkerAndQueueSummaryView s = page.summary();
        return new WorkspacePackagingWindowView(
                s != null ? s.waitingCount() : 0L,
                s != null ? s.activeCount() : 0L,
                s != null ? s.failedCount() : 0L,
                s != null ? s.recentCompletedCount() : 0L,
                s != null ? s.cancelledCount() : 0L,
                page.items(),
                page.totalElements()
        );
    }

    default List<JobStatusSummaryView> summarizeJobStatusesByIds(Collection<UUID> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) {
            return List.of();
        }
        List<MediaQueueJobView> jobs = findJobsByIds(jobIds);
        if (jobs == null || jobs.isEmpty()) {
            return List.of();
        }
        return jobs.stream()
                .filter(java.util.Objects::nonNull)
                .map(j -> new JobStatusSummaryView(j.jobId(), j.status(), j.completedAt()))
                .toList();
    }

    default List<MediaQueueJobView> findJobsByIds(Collection<UUID> jobIds) {
        return List.of();
    }

    record EpisodeMediaReadinessView(
            UUID assetId,
            boolean hlsReady,
            List<String> readyTiers,
            String processingState,
            String activeJobStatus,
            String lastError
    ) {
        public EpisodeMediaReadinessView {
            readyTiers = readyTiers == null ? List.of() : List.copyOf(readyTiers);
        }

        public String formattedQualities() {
            if (readyTiers.isEmpty()) {
                return "—";
            }
            return readyTiers.stream()
                    .map(t -> "2160p".equals(t) ? "4K" : t)
                    .reduce((a, b) -> a + " · " + b)
                    .orElse("—");
        }
    }

    default java.util.Map<UUID, EpisodeMediaReadinessView> summarizeEpisodeMediaStates(Collection<UUID> videoAssetIds) {
        return java.util.Map.of();
    }

    boolean cancelJobById(UUID jobId, String reason);

    IncrementalJobRequestOutcomeView retryFailedJobById(UUID jobId, String idempotencyKey);
}
