package com.universe.screen.application.dto;

import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record ScreenEntryAudioTrackDTO(
        UUID id,
        UUID screenEntryId,
        UUID audioMediaAssetId,
        ScreenTrackKind trackKind,
        String languageCode,
        String displayLabel,
        ScreenTrackAccessMode accessMode,
        ScreenTrackPublicationStatus publicationStatus,
        boolean isDefault,
        int displayOrder,
        long revocationEpoch,
        Instant createdAt,
        Instant updatedAt
) {
    public static ScreenEntryAudioTrackDTO fromDomain(ScreenEntryAudioTrack track) {
        Objects.requireNonNull(track, "track cannot be null.");
        return new ScreenEntryAudioTrackDTO(
                track.getId(),
                track.getScreenEntryId(),
                track.getAudioMediaAssetId(),
                track.getTrackKind(),
                track.getLanguageCode(),
                track.getDisplayLabel(),
                track.getAccessMode(),
                track.getPublicationStatus(),
                track.isDefault(),
                track.getDisplayOrder(),
                track.getRevocationEpoch(),
                track.getCreatedAt(),
                track.getUpdatedAt()
        );
    }
}
