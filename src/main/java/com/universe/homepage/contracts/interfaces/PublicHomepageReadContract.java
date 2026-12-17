package com.universe.homepage.contracts.interfaces;

import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;

/**
 * Public read contract for the active published Homepage configuration.
 */
public interface PublicHomepageReadContract {

    /**
     * Returns the immutable active published homepage snapshot (served from warm Caffeine cache
     * with 0 homepage SQL; falls back to revocation-safe last-known-good or built-in HOME04 defaults).
     */
    PublicHomepageSnapshotDTO getActivePublishedSnapshot();
}
