package com.universe.homepage.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * Version-pinned media reference owned by a Homepage revision slot.
 */
public record HomepageAssetVersionRef(
        HomepageSceneKey sceneKey,
        HomepageMediaSlotKey slotKey,
        UUID mediaAssetId,
        UUID mediaVersionId
) {

    public HomepageAssetVersionRef {
        Objects.requireNonNull(sceneKey, "sceneKey must not be null");
        Objects.requireNonNull(slotKey, "slotKey must not be null");
        Objects.requireNonNull(mediaAssetId, "mediaAssetId must not be null");
    }
}
