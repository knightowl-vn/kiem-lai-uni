package com.universe.media.application.asset;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.MediaAssetVersionNotFoundException;
import com.universe.media.application.ports.MediaAssetCurrentMetadataQueryPort;
import com.universe.media.application.ports.MediaAssetCurrentMetadataQueryPort.MediaAssetCurrentMetadataSnapshot;
import com.universe.media.application.ports.MediaAssetCurrentMetadataQueryPort.MediaAssetCurrentPlaybackMetadataSnapshot;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class GetMediaAssetCurrentMetadataUseCase {

    public record MediaAssetCurrentPlaybackMetadataResult(
            UUID id,
            MediaType mediaType,
            MediaAssetStatus status,
            MediaVisibility visibility,
            int currentVersionNumber,
            String currentVersionMimeType,
            boolean localFirstSource
    ) {
    }

    private final MediaAssetCurrentMetadataQueryPort queryPort;

    public GetMediaAssetCurrentMetadataUseCase(MediaAssetCurrentMetadataQueryPort queryPort) {
        this.queryPort = Objects.requireNonNull(queryPort, "queryPort must not be null");
    }

    @Transactional(readOnly = true)
    public MediaAssetCurrentMetadataResult execute(GetMediaAssetCurrentMetadataQuery query) {
        Objects.requireNonNull(query, "GetMediaAssetCurrentMetadataQuery cannot be null.");
        UUID assetId = Objects.requireNonNull(query.assetId(), "Asset ID cannot be null.");

        MediaAssetCurrentMetadataSnapshot snapshot = queryPort.findByAssetId(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));

        if (!hasValidDeclaredCurrentVersion(assetId, snapshot)) {
            throw new MediaAssetVersionNotFoundException(assetId, snapshot.currentVersionNumber());
        }

        return new MediaAssetCurrentMetadataResult(
                snapshot.assetId(),
                snapshot.status(),
                snapshot.visibility(),
                snapshot.currentVersionNumber()
        );
    }

    @Transactional(readOnly = true)
    public Map<UUID, MediaAssetCurrentPlaybackMetadataResult> executePlaybackBatch(Collection<UUID> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) {
            return Map.of();
        }
        Map<UUID, MediaAssetCurrentPlaybackMetadataSnapshot> snapshots =
                queryPort.findPlaybackMetadataByAssetIds(assetIds);
        if (snapshots == null || snapshots.isEmpty()) {
            return Map.of();
        }
        Map<UUID, MediaAssetCurrentPlaybackMetadataResult> results = new LinkedHashMap<>();
        for (Map.Entry<UUID, MediaAssetCurrentPlaybackMetadataSnapshot> entry : snapshots.entrySet()) {
            UUID assetId = entry.getKey();
            MediaAssetCurrentPlaybackMetadataSnapshot snapshot = entry.getValue();
            if (assetId != null && snapshot != null && hasValidDeclaredCurrentVersion(assetId, snapshot)) {
                results.put(assetId, new MediaAssetCurrentPlaybackMetadataResult(
                        snapshot.assetId(),
                        snapshot.mediaType(),
                        snapshot.status(),
                        snapshot.visibility(),
                        snapshot.currentVersionNumber(),
                        snapshot.declaredCurrentVersionMimeType(),
                        snapshot.localFirstSource()
                ));
            }
        }
        return results;
    }

    private static boolean hasValidDeclaredCurrentVersion(UUID assetId, MediaAssetCurrentMetadataSnapshot snapshot) {
        return assetId.equals(snapshot.assetId())
                && assetId.equals(snapshot.declaredCurrentVersionAssetId())
                && snapshot.declaredCurrentVersionNumber() != null
                && snapshot.declaredCurrentVersionNumber() == snapshot.currentVersionNumber();
    }

    private static boolean hasValidDeclaredCurrentVersion(
            UUID assetId,
            MediaAssetCurrentPlaybackMetadataSnapshot snapshot
    ) {
        return assetId.equals(snapshot.assetId())
                && assetId.equals(snapshot.declaredCurrentVersionAssetId())
                && snapshot.declaredCurrentVersionNumber() != null
                && snapshot.declaredCurrentVersionNumber() == snapshot.currentVersionNumber();
    }
}
