package com.universe.homepage.application.ports;

import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;

import java.util.function.Supplier;

public interface PublicHomepageSnapshotCachePort {

    PublicHomepageSnapshotDTO getOrLoad(Supplier<PublicHomepageSnapshotDTO> loader);

    /**
     * Advances generation and invalidates the active TTL cache entry while preserving lastKnownGood
     * until the next successful load completes (for normal publish / restore / refresh).
     */
    void invalidateAndAdvanceGeneration();

    /**
     * Advances generation and invalidates BOTH the active cache entry AND lastKnownGood
     * (mandatory when media rights or public visibility are revoked so revoked assets are never served).
     */
    void invalidateIncludingLastKnownGood();

    /**
     * Proactively refreshes the cache for the current generation if still current (e.g., AFTER_COMMIT or startup).
     */
    void refreshIfGenerationMatches(long expectedGeneration, Supplier<PublicHomepageSnapshotDTO> loader);

    long currentGeneration();
}
