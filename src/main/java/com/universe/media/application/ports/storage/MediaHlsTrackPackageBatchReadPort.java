package com.universe.media.application.ports.storage;

import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Companion batch read-only port for lightweight READY HLS track package metadata queries
 * (excluding {@code MEDIUMTEXT artifacts_manifest_json}), used by multi-entry public read paths
 * such as Public Title Detail to eliminate N+1 package lookups (CP03-R3).
 */
public interface MediaHlsTrackPackageBatchReadPort {

    /**
     * Fetches READY track package metadata rows (excluding {@code artifacts_manifest_json}) for
     * all supplied {@code assetIds} matching {@code packageMode} and {@code destination} in ONE SQL query,
     * ordered deterministically by {@code readyAt DESC, id ASC}.
     */
    List<TrackPackageRecord> findReadyPackagesByAssetIds(
            Collection<UUID> assetIds,
            HlsPackageMode packageMode,
            HlsStorageDestination destination
    );
}
