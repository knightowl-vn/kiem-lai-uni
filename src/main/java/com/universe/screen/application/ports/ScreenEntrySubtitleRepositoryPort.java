package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenEntrySubtitle;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ScreenEntrySubtitleRepositoryPort {

    ScreenEntrySubtitle save(ScreenEntrySubtitle subtitle);

    Optional<ScreenEntrySubtitle> findById(UUID id);

    Optional<ScreenEntrySubtitle> findByIdForUpdate(UUID id);

    List<ScreenEntrySubtitle> findByScreenEntryId(UUID screenEntryId);

    default List<ScreenEntrySubtitle> findByScreenEntryIdForUpdate(UUID screenEntryId) {
        return findByScreenEntryId(screenEntryId);
    }

    Optional<ScreenEntrySubtitle> findByScreenEntryIdAndSubtitleMediaAssetId(UUID screenEntryId, UUID subtitleMediaAssetId);

    void clearDefaultForScreenEntry(UUID screenEntryId, UUID excludeSubtitleId);

    List<UUID> findSubtitleIdsBySubtitleMediaAssetIdForUpdate(UUID subtitleMediaAssetId);

    List<UUID> findSubtitleIdsBySubtitleMediaAssetId(UUID subtitleMediaAssetId);

    default List<ScreenEntrySubtitle> findByScreenEntryIdIn(java.util.Collection<UUID> screenEntryIds) {
        if (screenEntryIds == null || screenEntryIds.isEmpty()) {
            return List.of();
        }
        return screenEntryIds.stream()
                .filter(java.util.Objects::nonNull)
                .flatMap(id -> findByScreenEntryId(id).stream())
                .toList();
    }

    default boolean hasEligiblePublicReference(UUID subtitleMediaAssetId) {
        return false;
    }

    default boolean hasEligiblePublicReferenceForShare(UUID subtitleMediaAssetId) {
        return hasEligiblePublicReference(subtitleMediaAssetId);
    }
}
