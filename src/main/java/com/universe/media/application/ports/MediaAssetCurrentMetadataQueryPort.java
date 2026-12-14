package com.universe.media.application.ports;

import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Read model for an asset and the existence of its declared current version.
 */
public interface MediaAssetCurrentMetadataQueryPort {

    Optional<MediaAssetCurrentMetadataSnapshot> findByAssetId(UUID assetId);

    default Map<UUID, MediaAssetCurrentPlaybackMetadataSnapshot> findPlaybackMetadataByAssetIds(
            Collection<UUID> assetIds
    ) {
        return Map.of();
    }

    record MediaAssetCurrentMetadataSnapshot(
            UUID assetId,
            MediaAssetStatus status,
            MediaVisibility visibility,
            int currentVersionNumber,
            UUID declaredCurrentVersionAssetId,
            Integer declaredCurrentVersionNumber
    ) {
    }

    record MediaAssetCurrentPlaybackMetadataSnapshot(
            UUID assetId,
            MediaType mediaType,
            MediaAssetStatus status,
            MediaVisibility visibility,
            int currentVersionNumber,
            UUID declaredCurrentVersionAssetId,
            Integer declaredCurrentVersionNumber,
            String declaredCurrentVersionMimeType,
            boolean localFirstSource
    ) {
    }
}
