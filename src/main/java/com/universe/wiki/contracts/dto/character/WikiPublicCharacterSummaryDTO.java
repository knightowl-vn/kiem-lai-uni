package com.universe.wiki.contracts.dto.character;

import java.util.Objects;
import java.util.UUID;

/**
 * Lightweight public summary of an eligible published Wiki character article
 * ({@code ArticleType.CHARACTER} and {@code ArticleStatus.PUBLISHED}).
 *
 * <p>Excludes article body content, private/draft lifecycle fields, revision history,
 * and raw storage-provider identifiers.
 */
public record WikiPublicCharacterSummaryDTO(
        UUID id,
        String title,
        String canonicalUrl,
        UUID coverMediaAssetId,
        String displayCoverImageUrl,
        String fallbackCoverImageUrl,
        int coverPositionX,
        int coverPositionY
) {
    public WikiPublicCharacterSummaryDTO {
        Objects.requireNonNull(id, "ID nhân vật Wiki không được để trống.");
        Objects.requireNonNull(title, "Tiêu đề nhân vật Wiki không được để trống.");
        Objects.requireNonNull(canonicalUrl, "Đường dẫn chuẩn Wiki không được để trống.");
    }

    /**
     * Formats CSS {@code object-position} for portrait focal-point alignment.
     */
    public String coverObjectPosition() {
        return coverPositionX + "% " + coverPositionY + "%";
    }
}
