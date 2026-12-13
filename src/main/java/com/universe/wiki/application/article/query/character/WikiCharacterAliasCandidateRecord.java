package com.universe.wiki.application.article.query.character;

import java.util.UUID;

/**
 * Lightweight internal read model for published Wiki character alias search candidates.
 */
public record WikiCharacterAliasCandidateRecord(
        UUID articleId,
        String title,
        String slug,
        String articleType,
        String status,
        String alias,
        UUID coverMediaAssetId,
        int coverPositionX,
        int coverPositionY
) {
}
