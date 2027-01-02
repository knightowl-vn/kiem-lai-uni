package com.universe.media.application.ports;

import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MediaVideoPackagingJobRepositoryPort {

    MediaVideoPackagingJob save(MediaVideoPackagingJob job);

    Optional<MediaVideoPackagingJob> findById(UUID id);

    default List<MediaVideoPackagingJob> findAllByIdIn(java.util.Collection<UUID> ids) {
        return List.of();
    }

    Optional<MediaVideoPackagingJob> findByIdForUpdate(UUID id);

    Optional<MediaVideoPackagingJob> findActiveBySourceVersionIdForUpdate(UUID sourceVersionId);

    default Optional<MediaVideoPackagingJob> findBySourceVersionIdAndRequestIdempotencyKeyForUpdate(
            UUID sourceVersionId,
            String requestIdempotencyKey
    ) {
        return Optional.empty();
    }

    /**
     * Read-only lookup of the most recently created packaging job for {@code sourceVersionId}.
     */
    default Optional<MediaVideoPackagingJob> findLatestBySourceVersionId(UUID sourceVersionId) {
        return Optional.empty();
    }

    /**
     * Mode-scoped read-only lookup of the most recently created packaging job for
     * {@code (sourceVersionId, packagingMode)} so LEGACY jobs never masquerade as HYBRID status
     * and vice versa.
     */
    default Optional<MediaVideoPackagingJob> findLatestBySourceVersionIdAndPackagingMode(
            UUID sourceVersionId,
            MediaVideoPackagingMode packagingMode
    ) {
        return findLatestBySourceVersionId(sourceVersionId)
                .filter(job -> job.getPackagingMode() == packagingMode);
    }

    /**
     * Checks whether any terminal packaging job (SUCCEEDED, FAILED, CANCELLED) exists for
     * {@code sourceVersionId} without hydrating full job rows, returning the highest-priority
     * status present (SUCCEEDED > FAILED > CANCELLED).
     */
    Optional<MediaVideoPackagingJobStatus> findHighestPriorityTerminalStatusBySourceVersionId(UUID sourceVersionId);

    /**
     * Mode-scoped terminal status lookup returning the highest-priority terminal status
     * (SUCCEEDED > FAILED > CANCELLED) strictly within {@code packagingMode}.
     */
    default Optional<MediaVideoPackagingJobStatus> findHighestPriorityTerminalStatusBySourceVersionIdAndPackagingMode(
            UUID sourceVersionId,
            MediaVideoPackagingMode packagingMode
    ) {
        return findHighestPriorityTerminalStatusBySourceVersionId(sourceVersionId);
    }

    List<MediaVideoPackagingJob> findByAssetIdForUpdateOrderByIdAsc(UUID assetId);

    /**
     * Bounded non-locking candidate query selecting PENDING (due) or expired LEASED jobs.
     */
    List<MediaVideoPackagingJobCandidate> findClaimableCandidates(Instant now, int limit);

    /**
     * Mode-scoped bounded non-locking candidate query selecting PENDING (due) or expired LEASED
     * jobs belonging strictly to {@code packagingMode}.
     */
    default List<MediaVideoPackagingJobCandidate> findClaimableCandidates(
            MediaVideoPackagingMode packagingMode,
            Instant now,
            int limit
    ) {
        return findClaimableCandidates(now, limit);
    }

    /**
     * Mode- and source-locality-scoped bounded non-locking candidate query selecting PENDING (due)
     * or expired LEASED jobs whose authoritative {@code source_version_id} matches
     * {@code sourceLocalityFilter} without starving eligible jobs behind ineligible ones.
     */
    default List<MediaVideoPackagingJobCandidate> findClaimableCandidates(
            MediaVideoPackagingMode packagingMode,
            HlsWorkerSourceLocalityFilter sourceLocalityFilter,
            Instant now,
            int limit
    ) {
        return findClaimableCandidates(packagingMode, now, limit);
    }

    default int rebindUnleasedPendingJobsStorageRoot(
            UUID sourceVersionId,
            String newStorageRootId,
            Instant updatedAt
    ) {
        return 0;
    }

    int updateHeartbeatIfLeaseMatches(
            UUID jobId,
            String leaseOwner,
            long leaseGeneration,
            Instant now,
            Instant heartbeatAt,
            Instant leaseExpiresAt,
            Instant updatedAt
    );

    /**
     * Mode-fenced conditional lease heartbeat ensuring a worker can never extend a lease
     * belonging to the opposite {@link MediaVideoPackagingMode}.
     */
    default int updateHeartbeatIfLeaseMatches(
            UUID jobId,
            MediaVideoPackagingMode packagingMode,
            String leaseOwner,
            long leaseGeneration,
            Instant now,
            Instant heartbeatAt,
            Instant leaseExpiresAt,
            Instant updatedAt
    ) {
        return updateHeartbeatIfLeaseMatches(
                jobId, leaseOwner, leaseGeneration, now, heartbeatAt, leaseExpiresAt, updatedAt
        );
    }

    /**
     * Mode- and lease-fenced conditional heartbeat + progress persistence in one single-row UPDATE
     * modifying zero FK columns and acquiring zero parent locks (CP06-A / V107).
     */
    default int updateHeartbeatAndProgressIfLeaseMatches(
            UUID jobId,
            MediaVideoPackagingMode packagingMode,
            String leaseOwner,
            long leaseGeneration,
            Instant now,
            Instant heartbeatAt,
            Instant leaseExpiresAt,
            HlsPackagingProgressPhase progressPhase,
            Integer progressPercent,
            String progressJson,
            Instant updatedAt
    ) {
        return updateHeartbeatIfLeaseMatches(
                jobId, packagingMode, leaseOwner, leaseGeneration, now, heartbeatAt, leaseExpiresAt, updatedAt
        );
    }

    boolean existsByAssetId(UUID assetId);

    record PackagingJobStatusCounts(
            long waitingCount,
            long activeCount,
            long failedCount,
            long recentCompletedCount,
            long cancelledCount
    ) {
        public static PackagingJobStatusCounts empty() {
            return new PackagingJobStatusCounts(0L, 0L, 0L, 0L, 0L);
        }
    }

    record OperationsJobPage(
            List<MediaVideoPackagingJob> items,
            int page,
            int size,
            long totalElements,
            int totalPages
    ) {
        public OperationsJobPage {
            items = items == null ? List.of() : List.copyOf(items);
        }
    }

    default PackagingJobStatusCounts summarizeStatusCounts(
            MediaVideoPackagingMode packagingMode,
            Instant recentCompletedSince
    ) {
        return PackagingJobStatusCounts.empty();
    }

    default Optional<Instant> findLatestActiveLeaseHeartbeatAt(MediaVideoPackagingMode packagingMode) {
        return Optional.empty();
    }

    record JobStatusSummary(
            UUID jobId,
            MediaVideoPackagingJobStatus status,
            Instant completedAt
    ) {
    }

    default List<JobStatusSummary> findJobStatusSummariesByIds(java.util.Collection<UUID> ids) {
        return List.of();
    }

    default OperationsJobPage findOperationsPage(
            MediaVideoPackagingMode packagingMode,
            java.util.Collection<MediaVideoPackagingJobStatus> statusesOrNull,
            java.util.Collection<UUID> assetIdsOrNull,
            int page,
            int size
    ) {
        return new OperationsJobPage(List.of(), Math.max(0, page), Math.max(1, size), 0L, 0);
    }

    /**
     * Dedicated bounded workspace read window (up to 200 deterministically ordered jobs)
     * preserving the legacy 1..50 page limit on {@link #findOperationsPage}.
     */
    default OperationsJobPage findWorkspaceOperationsWindow(
            MediaVideoPackagingMode packagingMode,
            java.util.Collection<MediaVideoPackagingJobStatus> statusesOrNull,
            java.util.Collection<UUID> assetIdsOrNull,
            int limit
    ) {
        return findOperationsPage(packagingMode, statusesOrNull, assetIdsOrNull, 0, Math.max(1, Math.min(50, limit)));
    }
}
