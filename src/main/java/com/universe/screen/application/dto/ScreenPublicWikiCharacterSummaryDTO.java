package com.universe.screen.application.dto;

import java.util.Objects;
import java.util.UUID;

/**
 * Screen-owned lightweight public summary of an eligible published Wiki character.
 */
public record ScreenPublicWikiCharacterSummaryDTO(
        UUID wikiArticleId,
        String title,
        String canonicalUrl,
        UUID coverMediaAssetId,
        String displayCoverImageUrl,
        String fallbackCoverImageUrl,
        int coverPositionX,
        int coverPositionY
) {
    public ScreenPublicWikiCharacterSummaryDTO {
        Objects.requireNonNull(wikiArticleId, "ID nhân vật Wiki không được để trống.");
        Objects.requireNonNull(title, "Tiêu đề nhân vật Wiki không được để trống.");
        Objects.requireNonNull(canonicalUrl, "Đường dẫn chuẩn Wiki không được để trống.");
    }

    public String coverObjectPosition() {
        return coverPositionX + "% " + coverPositionY + "%";
    }
}
