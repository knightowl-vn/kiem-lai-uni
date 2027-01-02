package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenEntryVideoReplacement;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence port for Screen-owned staged published-video replacements.
 */
public interface ScreenEntryVideoReplacementRepositoryPort {

    ScreenEntryVideoReplacement save(ScreenEntryVideoReplacement replacement);

    ScreenEntryVideoReplacement saveWithExpectedVersion(
            ScreenEntryVideoReplacement replacement,
            long expectedPersistenceVersion
    );

    Optional<ScreenEntryVideoReplacement> findById(UUID id);

    Optional<ScreenEntryVideoReplacement> findByIdForUpdate(UUID id);

    Optional<ScreenEntryVideoReplacement> findByScreenEntryIdAndIdempotencyKey(
            UUID screenEntryId,
            String idempotencyKey
    );

    Optional<ScreenEntryVideoReplacement> findActiveByScreenEntryId(UUID screenEntryId);

    Optional<ScreenEntryVideoReplacement> findActiveByScreenEntryIdForUpdate(UUID screenEntryId);

    List<ScreenEntryVideoReplacement> findActiveByScreenEntryIdInOrderByIdAscForUpdate(Collection<UUID> screenEntryIds);

    List<ScreenEntryVideoReplacement> findRecentByScreenEntryId(UUID screenEntryId, int limit);

    Optional<ScreenEntryVideoReplacement> findByCandidateVideoMediaAssetId(UUID candidateVideoMediaAssetId);

    Optional<ScreenEntryVideoReplacement> findByCandidateVideoMediaAssetIdForUpdate(UUID candidateVideoMediaAssetId);

    Optional<ScreenEntryVideoReplacement> findByCandidateAudioMediaAssetId(UUID candidateAudioMediaAssetId);

    Optional<ScreenEntryVideoReplacement> findByCandidateAudioMediaAssetIdForUpdate(UUID candidateAudioMediaAssetId);

    Optional<ScreenEntryVideoReplacement> findByPackagingJobId(UUID packagingJobId);

    Optional<ScreenEntryVideoReplacement> findByPackagingJobIdForUpdate(UUID packagingJobId);

    long findMaxCandidateGenerationByScreenEntryId(UUID screenEntryId);

    default List<ScreenEntryVideoReplacement> findByCandidateVideoMediaAssetIdIn(Collection<UUID> candidateVideoAssetIds) {
        return List.of();
    }

    default List<ScreenEntryVideoReplacement> findByPackagingJobIdIn(Collection<UUID> packagingJobIds) {
        return List.of();
    }

    default List<ScreenEntryVideoReplacement> findActiveReplacements(int limit) {
        return List.of();
    }

    default List<ScreenEntryVideoReplacement> findActiveReplacementsMatchingSearch(
            Collection<UUID> entryIds,
            String searchQuery,
            int limit
    ) {
        return findActiveReplacements(limit);
    }

    default List<ScreenEntryVideoReplacement> findFailedReplacements(int limit) {
        return List.of();
    }

    default List<ScreenEntryVideoReplacement> findFailedReplacementsMatchingSearch(
            Collection<UUID> entryIds,
            String searchQuery,
            int limit
    ) {
        return findFailedReplacements(limit);
    }

    default List<ScreenEntryVideoReplacement> findRecentTerminalReplacements(int limit) {
        return List.of();
    }

    record ReplacementAccountingLink(
            UUID replacementId,
            com.universe.screen.domain.ScreenVideoReplacementStatus status,
            UUID packagingJobId,
            java.time.Instant cutoverAt
    ) {
    }

    default List<ReplacementAccountingLink> findReplacementLinksForAccounting(
            java.time.Instant recentCutoverSince,
            int limit
    ) {
        return List.of();
    }

    record ReplacementStatusCounts(
            long stagedCount,
            long packagingCount,
            long readyForCutoverCount,
            long failedCount,
            long recentCutoverCommittedCount,
            long terminalHistoryCount
    ) {
        public static ReplacementStatusCounts empty() {
            return new ReplacementStatusCounts(0L, 0L, 0L, 0L, 0L, 0L);
        }
    }

    default ReplacementStatusCounts summarizeStatusCounts(java.time.Instant recentCutoverSince) {
        return ReplacementStatusCounts.empty();
    }
}
