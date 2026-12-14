package com.universe.screen.application.dto;

import java.util.Objects;
import java.util.UUID;

/**
 * Public WebVTT subtitle descriptor exposed strictly for PUBLISHED + PUBLIC subtitles
 * backed by ACTIVE + PUBLIC Media assets.
 */
public record PublicScreenSubtitleDTO(
        UUID subtitleId,
        String languageCode,
        String displayLabel,
        boolean isDefault,
        String url
) {
    public PublicScreenSubtitleDTO {
        Objects.requireNonNull(subtitleId, "subtitleId cannot be null.");
        Objects.requireNonNull(languageCode, "languageCode cannot be null.");
        Objects.requireNonNull(displayLabel, "displayLabel cannot be null.");
        Objects.requireNonNull(url, "url cannot be null.");
    }
}
