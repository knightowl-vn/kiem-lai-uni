package com.universe.media.application.ports;

import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeStatus;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MediaSourceIntakeRepositoryPort {

    MediaSourceIntake save(MediaSourceIntake intake);

    Optional<MediaSourceIntake> findById(UUID id);

    Optional<MediaSourceIntake> findByIdForUpdate(UUID id);

    Optional<MediaSourceIntake> findByIdempotencyKey(String idempotencyKey);

    default Optional<MediaSourceIntake> findByPackagingJobId(UUID packagingJobId) {
        return Optional.empty();
    }

    default List<MediaSourceIntake> findByPackagingJobIdIn(Collection<UUID> packagingJobIds) {
        return List.of();
    }

    record IntakeStatusCounts(
            long activeValidatingCount,
            long waitingTransferOrClaimCount,
            long unresolvedFailedCount,
            long recentRelocationWithoutJobCount,
            long historyCount
    ) {
        public static IntakeStatusCounts empty() {
            return new IntakeStatusCounts(0L, 0L, 0L, 0L, 0L);
        }
    }

    default IntakeStatusCounts summarizeStatusCounts(Instant recentCompletedSince) {
        return IntakeStatusCounts.empty();
    }

    default List<MediaSourceIntake> findOperationalAndUnresolvedIntakes(int limit) {
        return List.of();
    }

    default List<MediaSourceIntake> findOperationalAndUnresolvedIntakesMatchingSearch(
            Collection<UUID> consumerTargetIds,
            String searchQuery,
            int limit
    ) {
        return findOperationalAndUnresolvedIntakes(limit);
    }

    default List<MediaSourceIntake> findRecentRelocationsWithoutJob(Instant since, int limit) {
        return List.of();
    }

    default List<MediaSourceIntake> findRecentRelocationsWithoutJobMatchingSearch(
            Instant since,
            Collection<UUID> consumerTargetIds,
            String searchQuery,
            int limit
    ) {
        return findRecentRelocationsWithoutJob(since, limit);
    }

    default List<MediaSourceIntake> findRecentHistoryIntakes(int limit) {
        return List.of();
    }

    List<MediaSourceIntake> findByBatchId(UUID batchId);

    List<MediaSourceIntake> findRecentByConsumerTitleId(UUID titleId, int limit);

    List<MediaSourceIntake> findRecentByStatusIn(Collection<MediaSourceIntakeStatus> statuses, int limit);

    List<UUID> findClaimableIntakeIdsForValidation(String storageRootId, Instant now, int limit);

    boolean existsActiveByConsumerTargetId(UUID consumerTargetId);

    default Optional<MediaSourceIntake> findActiveByConsumerTargetId(UUID consumerTargetId) {
        return Optional.empty();
    }

    default java.util.Set<UUID> findActiveConsumerTargetIdsByTitleId(UUID consumerTitleId) {
        return java.util.Set.of();
    }

    default List<MediaSourceIntake> findCompletedByConsumerTargetIdIn(Collection<UUID> consumerTargetIds) {
        return List.of();
    }

    default int markPriorFailedIntakesSuperseded(UUID consumerTargetId, UUID supersedingIntakeId, Instant now) {
        return 0;
    }

    List<MediaSourceIntake> findExpiredIncompleteUploads(Instant now, int limit);
}
