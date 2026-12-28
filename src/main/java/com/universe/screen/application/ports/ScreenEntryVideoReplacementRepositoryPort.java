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
}
