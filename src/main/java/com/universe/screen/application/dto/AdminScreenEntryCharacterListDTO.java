package com.universe.screen.application.dto;

import com.universe.screen.domain.ScreenPublicationStatus;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Authorized Admin view of a {@code ScreenEntry}'s current ordered character associations,
 * coherent entry-bound concurrency state token, and Wiki stale-reference diagnostics.
 */
public record AdminScreenEntryCharacterListDTO(
        UUID titleId,
        UUID entryId,
        ScreenPublicationStatus entryStatus,
        boolean editable,
        long characterRevision,
        String stateToken,
        List<AdminScreenEntryCharacterItemDTO> items,
        int staleCount,
        boolean wikiDiagnosticsUnavailable,
        boolean portraitEnrichmentUnavailable
) {
    public AdminScreenEntryCharacterListDTO {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(entryStatus, "entryStatus cannot be null.");
        if (characterRevision < 0L) {
            throw new IllegalArgumentException("characterRevision cannot be negative.");
        }
        Objects.requireNonNull(stateToken, "stateToken cannot be null.");
        items = items != null ? List.copyOf(items) : List.of();
        if (staleCount < 0) {
            throw new IllegalArgumentException("staleCount cannot be negative.");
        }
    }
}
