package com.universe.media.application.ports;

import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.StorageLocation;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

public interface MediaAssetVersionRepositoryPort {

    default Map<UUID, String> findOriginalFilenamesByIds(Collection<UUID> versionIds) {
        return Map.of();
    }

    MediaAssetVersion save(
            MediaAssetVersion version
    );

    default Optional<MediaAssetVersion> findById(
            UUID versionId
    ) {
        return Optional.empty();
    }

    Optional<MediaAssetVersion> findByAssetIdAndVersionNumber(
            UUID assetId,
            int versionNumber
    );

    boolean existsByStorageLocation(
            StorageLocation storageLocation
    );

    List<MediaAssetVersion> findByContentHash(
            ContentHash contentHash
    );

    List<MediaAssetVersion> findAllByAssetId(
            UUID assetId
    );

    void deleteByAssetId(
            UUID assetId
    );

    default boolean relocateVerifiedLocalSourceLocation(
            UUID versionId,
            UUID assetId,
            int versionNumber,
            String expectedProviderId,
            String expectedContentHash,
            long expectedSizeBytes,
            String newStorageRootId,
            String newStorageKey
    ) {
        return false;
    }
}
