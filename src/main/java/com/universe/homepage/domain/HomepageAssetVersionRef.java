package com.universe.homepage.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * Version-pinned media reference owned by a Homepage revision slot (core or custom scene — v1.3).
 */
public record HomepageAssetVersionRef(
        String sceneKey,
        HomepageMediaSlotKey slotKey,
        UUID mediaAssetId,
        UUID mediaVersionId
) {

    public HomepageAssetVersionRef {
        sceneKey = HomepageSceneId.requireValidKey(sceneKey);
        Objects.requireNonNull(slotKey, "slotKey must not be null");
        Objects.requireNonNull(mediaAssetId, "mediaAssetId must not be null");
    }

    public HomepageAssetVersionRef(
            HomepageSceneKey coreSceneKey,
            HomepageMediaSlotKey slotKey,
            UUID mediaAssetId,
            UUID mediaVersionId
    ) {
        this(Objects.requireNonNull(coreSceneKey, "sceneKey must not be null").name(), slotKey, mediaAssetId, mediaVersionId);
    }
}
