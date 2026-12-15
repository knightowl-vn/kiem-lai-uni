package com.universe.homepage.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure domain representation of the singleton Homepage active pointer state.
 */
public record HomepageConfigState(
        String configKey,
        UUID publishedRevisionId,
        UUID draftRevisionId,
        long version,
        Instant updatedAt,
        UUID updatedByUserId
) {

    public static final String DEFAULT_KEY = "DEFAULT";

    public HomepageConfigState {
        Objects.requireNonNull(configKey, "configKey must not be null");
        if (version < 0) {
            throw new IllegalArgumentException("version must be >= 0");
        }
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");
    }
}
