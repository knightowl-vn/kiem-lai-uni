package com.universe.screen.application.dto;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Authorized Admin view item for an existing {@code ScreenEntry} character association,
 * combining Screen-owned ordering/identity with Wiki diagnostic status and optional portrait
 * summary for currently eligible characters.
 */
public record AdminScreenEntryCharacterItemDTO(
        UUID associationId,
        UUID screenEntryId,
        UUID wikiArticleId,
        int displayOrder,
        Instant createdAt,
        Instant updatedAt,
        ScreenWikiCharacterDiagnosticState diagnosticState,
        String title,
        String articleType,
        String wikiStatus,
        String canonicalUrl,
        UUID coverMediaAssetId,
        String displayCoverImageUrl,
        String fallbackCoverImageUrl,
        Integer coverPositionX,
        Integer coverPositionY
) {
    public AdminScreenEntryCharacterItemDTO {
        Objects.requireNonNull(associationId, "associationId cannot be null.");
        Objects.requireNonNull(screenEntryId, "screenEntryId cannot be null.");
        Objects.requireNonNull(wikiArticleId, "wikiArticleId cannot be null.");
        if (displayOrder < 0) {
            throw new IllegalArgumentException("displayOrder cannot be negative.");
        }
        Objects.requireNonNull(createdAt, "createdAt cannot be null.");
        Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
        Objects.requireNonNull(diagnosticState, "diagnosticState cannot be null.");
    }

    public boolean isEligible() {
        return diagnosticState == ScreenWikiCharacterDiagnosticState.ELIGIBLE;
    }

    public boolean isStale() {
        return diagnosticState != ScreenWikiCharacterDiagnosticState.ELIGIBLE
                && diagnosticState != ScreenWikiCharacterDiagnosticState.UNAVAILABLE;
    }

    public boolean isUnavailable() {
        return diagnosticState == ScreenWikiCharacterDiagnosticState.UNAVAILABLE;
    }

    public String coverObjectPosition() {
        if (coverPositionX == null || coverPositionY == null) {
            return null;
        }
        return coverPositionX + "% " + coverPositionY + "%";
    }
}
