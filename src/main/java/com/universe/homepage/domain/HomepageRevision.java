package com.universe.homepage.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure domain representation of a durable Homepage revision snapshot.
 */
public record HomepageRevision(
        UUID id,
        int revisionNumber,
        HomepageRevisionStatus status,
        HomepageConfigurationPayload payload,
        String changeNote,
        UUID sourceRevisionId,
        Instant createdAt,
        UUID createdByUserId,
        Instant publishedAt,
        UUID publishedByUserId
) {

    public HomepageRevision {
        Objects.requireNonNull(id, "id must not be null");
        if (revisionNumber < 0) {
            throw new IllegalArgumentException("revisionNumber must be >= 0");
        }
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(payload, "payload must not be null");
        Objects.requireNonNull(createdAt, "createdAt must not be null");
    }
}
