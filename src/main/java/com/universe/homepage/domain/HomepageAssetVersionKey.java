package com.universe.homepage.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * Pure domain composite lookup key identifying either a pinned {@code (assetId, versionId)} pair
 * or an unpinned {@code (assetId, null)} slot selection.
 */
public record HomepageAssetVersionKey(
        UUID assetId,
        UUID versionId
) {

    public HomepageAssetVersionKey {
        Objects.requireNonNull(assetId, "assetId must not be null");
    }

    public static HomepageAssetVersionKey of(UUID assetId, UUID versionId) {
        return new HomepageAssetVersionKey(assetId, versionId);
    }

    public static HomepageAssetVersionKey of(HomepageAssetVersionRef ref) {
        Objects.requireNonNull(ref, "ref must not be null");
        return new HomepageAssetVersionKey(ref.mediaAssetId(), ref.mediaVersionId());
    }
}
