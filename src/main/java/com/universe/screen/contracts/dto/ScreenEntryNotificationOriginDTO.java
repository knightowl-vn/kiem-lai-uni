package com.universe.screen.contracts.dto;

import java.util.Objects;
import java.util.UUID;

/**
 * Contract-safe immutable projection representing a published ScreenEntry origin
 * belonging to a specific ScreenTitle for contextual watch-page comment deep links.
 */
public record ScreenEntryNotificationOriginDTO(
        UUID entryId,
        UUID titleId,
        String slug,
        String displayBadge
) {
    public ScreenEntryNotificationOriginDTO {
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(slug, "slug cannot be null.");
        Objects.requireNonNull(displayBadge, "displayBadge cannot be null.");
    }
}
