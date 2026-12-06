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

    Optional<ScreenEntrySubtitle> findByScreenEntryIdAndSubtitleMediaAssetId(UUID screenEntryId, UUID subtitleMediaAssetId);

    void clearDefaultForScreenEntry(UUID screenEntryId, UUID excludeSubtitleId);

    List<UUID> findSubtitleIdsBySubtitleMediaAssetIdForUpdate(UUID subtitleMediaAssetId);

    List<UUID> findSubtitleIdsBySubtitleMediaAssetId(UUID subtitleMediaAssetId);
}
