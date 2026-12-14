package com.universe.screen.application.dto;

import com.universe.screen.domain.ScreenEntryCharacter;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Authoritative persisted Screen entry–character association row DTO.
 */
public record ScreenEntryCharacterAssociationDTO(
        UUID associationId,
        UUID screenEntryId,
        UUID wikiArticleId,
        int displayOrder,
        Instant createdAt,
        Instant updatedAt
) {
    public ScreenEntryCharacterAssociationDTO {
        Objects.requireNonNull(associationId, "associationId cannot be null.");
        Objects.requireNonNull(screenEntryId, "screenEntryId cannot be null.");
        Objects.requireNonNull(wikiArticleId, "wikiArticleId cannot be null.");
        if (displayOrder < 0) {
            throw new IllegalArgumentException("displayOrder cannot be negative.");
        }
        Objects.requireNonNull(createdAt, "createdAt cannot be null.");
        Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
    }

    public static ScreenEntryCharacterAssociationDTO from(ScreenEntryCharacter association) {
        Objects.requireNonNull(association, "ScreenEntryCharacter cannot be null.");
        return new ScreenEntryCharacterAssociationDTO(
                association.getId(),
                association.getScreenEntryId(),
                association.getWikiArticleId(),
                association.getDisplayOrder(),
                association.getCreatedAt(),
                association.getUpdatedAt()
        );
    }
}
