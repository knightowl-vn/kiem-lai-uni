package com.universe.screen.application.dto;

import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackPublicationStatus;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

public record ScreenEntrySubtitleDTO(
        UUID id,
        UUID screenEntryId,
        UUID subtitleMediaAssetId,
        String languageCode,
        String displayLabel,
        String format,
        ScreenTrackAccessMode accessMode,
        ScreenTrackPublicationStatus publicationStatus,
        boolean isDefault,
        int displayOrder,
        Instant createdAt,
        Instant updatedAt
) {
    public static ScreenEntrySubtitleDTO fromDomain(ScreenEntrySubtitle subtitle) {
        Objects.requireNonNull(subtitle, "subtitle cannot be null.");
        return new ScreenEntrySubtitleDTO(
                subtitle.getId(),
                subtitle.getScreenEntryId(),
                subtitle.getSubtitleMediaAssetId(),
                subtitle.getLanguageCode(),
                subtitle.getDisplayLabel(),
                subtitle.getFormat(),
                subtitle.getAccessMode(),
                subtitle.getPublicationStatus(),
                subtitle.isDefault(),
                subtitle.getDisplayOrder(),
                subtitle.getCreatedAt(),
                subtitle.getUpdatedAt()
        );
    }
}
