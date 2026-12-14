package com.universe.screen.contracts.dto;

import java.util.Objects;
import java.util.UUID;

/**
 * Contract-safe immutable projection representing a published ScreenTitle target
 * for public notification enrichment and canonical discussion navigation.
 */
public record ScreenTitleNotificationTargetDTO(
        UUID titleId,
        String title,
        String slug
) {
    public ScreenTitleNotificationTargetDTO {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(title, "title cannot be null.");
        Objects.requireNonNull(slug, "slug cannot be null.");
    }
}
