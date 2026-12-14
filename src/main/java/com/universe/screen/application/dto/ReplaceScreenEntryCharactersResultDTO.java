package com.universe.screen.application.dto;

import com.universe.screen.domain.ScreenPublicationStatus;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Result of atomic ordered-list replacement of a {@code ScreenEntry}'s character associations.
 */
public record ReplaceScreenEntryCharactersResultDTO(
        UUID titleId,
        UUID entryId,
        ScreenPublicationStatus entryStatus,
        long characterRevision,
        String stateToken,
        boolean mutated,
        List<ScreenEntryCharacterAssociationDTO> items
) {
    public ReplaceScreenEntryCharactersResultDTO {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(entryStatus, "entryStatus cannot be null.");
        if (characterRevision < 0L) {
            throw new IllegalArgumentException("characterRevision cannot be negative.");
        }
        Objects.requireNonNull(stateToken, "stateToken cannot be null.");
        items = items != null ? List.copyOf(items) : List.of();
    }
}
