package com.universe.screen.contracts.dto.search;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Public search result item for a PUBLISHED Screen catalog title.
 * Contains exclusively scalar public metadata; never exposes domain internals,
 * entries, storage keys, filenames, or private assets.
 */
public record ScreenTitleSearchItemDTO(
        UUID id,
        String title,
        String originalTitle,
        String slug,
        String canonicalUrl,
        String structure,
        String presentation,
        Integer releaseYear,
        UUID posterMediaAssetId,
        Instant publishedAt
) {
    public ScreenTitleSearchItemDTO {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(title, "title must not be null");
        Objects.requireNonNull(slug, "slug must not be null");
        Objects.requireNonNull(canonicalUrl, "canonicalUrl must not be null");
        Objects.requireNonNull(structure, "structure must not be null");
        Objects.requireNonNull(presentation, "presentation must not be null");
    }

    public String displayPosterUrl() {
        return posterMediaAssetId != null
                ? "/media/assets/" + posterMediaAssetId + "/variants/w600"
                : null;
    }

    public String fallbackPosterUrl() {
        return posterMediaAssetId != null
                ? "/media/assets/" + posterMediaAssetId + "/content"
                : null;
    }

    public String structureLabel() {
        return "FEATURE".equalsIgnoreCase(structure) ? "Phim lẻ" : "Phim bộ";
    }

    public String presentationLabel() {
        return "LIVE_ACTION".equalsIgnoreCase(presentation) ? "Người đóng" : "Hoạt hình 3D";
    }
}
