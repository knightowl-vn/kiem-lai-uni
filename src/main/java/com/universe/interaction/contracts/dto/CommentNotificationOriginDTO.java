package com.universe.interaction.contracts.dto;

import java.util.Objects;
import java.util.UUID;

/**
 * Contract-safe immutable projection exposing lightweight comment availability and
 * optional Screen episode origin metadata for notification deep-link resolution.
 * Never exposes comment body text.
 */
public record CommentNotificationOriginDTO(
        UUID commentId,
        UUID targetId,
        UUID originScreenEntryId,
        boolean deleted
) {
    public CommentNotificationOriginDTO {
        Objects.requireNonNull(commentId, "commentId cannot be null.");
        Objects.requireNonNull(targetId, "targetId cannot be null.");
    }
}
