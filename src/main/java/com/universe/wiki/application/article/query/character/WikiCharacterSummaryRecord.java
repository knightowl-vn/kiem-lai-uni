package com.universe.wiki.application.article.query.character;

import java.util.UUID;

/**
 * Lightweight internal read model for published Wiki character summary lookups and title search.
 */
public record WikiCharacterSummaryRecord(
        UUID id,
        String title,
        String slug,
        String articleType,
        String status,
        UUID coverMediaAssetId,
        int coverPositionX,
        int coverPositionY
) {
}
