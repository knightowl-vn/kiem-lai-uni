package com.universe.media.infrastructure.persistence;

import com.universe.media.application.ports.MediaAssetCurrentMetadataQueryPort;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVisibility;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
public class MediaAssetCurrentMetadataQueryPersistenceAdapter
        implements MediaAssetCurrentMetadataQueryPort {

    private final SpringDataMediaAssetCurrentMetadataQueryRepository repository;

    public MediaAssetCurrentMetadataQueryPersistenceAdapter(
            SpringDataMediaAssetCurrentMetadataQueryRepository repository
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
    }

    @Override
    public Optional<MediaAssetCurrentMetadataSnapshot> findByAssetId(UUID assetId) {
        Objects.requireNonNull(assetId, "Media asset ID cannot be null.");
        return repository.findCurrentMetadata(assetId.toString()).map(this::toSnapshot);
    }

    @Override
    public Map<UUID, MediaAssetCurrentPlaybackMetadataSnapshot> findPlaybackMetadataByAssetIds(
            Collection<UUID> assetIds
    ) {
        if (assetIds == null || assetIds.isEmpty()) {
            return Map.of();
        }
        List<String> idStrings = assetIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) {
            return Map.of();
        }
        Map<UUID, MediaAssetCurrentPlaybackMetadataSnapshot> results = new LinkedHashMap<>();
        for (SpringDataMediaAssetCurrentMetadataQueryRepository.MediaAssetCurrentPlaybackMetadataProjection projection :
                repository.findCurrentPlaybackMetadataByAssetIds(idStrings)) {
            MediaAssetCurrentPlaybackMetadataSnapshot snapshot = toPlaybackSnapshot(projection);
            if (snapshot.assetId() != null) {
                results.put(snapshot.assetId(), snapshot);
            }
        }
        return results;
    }

    private MediaAssetCurrentMetadataSnapshot toSnapshot(
            MediaAssetCurrentMetadataProjection projection
    ) {
        return new MediaAssetCurrentMetadataSnapshot(
                toUuid(projection.getAssetId()),
                MediaAssetStatus.valueOf(projection.getStatus()),
                MediaVisibility.valueOf(projection.getVisibility()),
                projection.getCurrentVersionNumber(),
                toUuid(projection.getDeclaredCurrentVersionAssetId()),
                projection.getDeclaredCurrentVersionNumber()
        );
    }

    private MediaAssetCurrentPlaybackMetadataSnapshot toPlaybackSnapshot(
            SpringDataMediaAssetCurrentMetadataQueryRepository.MediaAssetCurrentPlaybackMetadataProjection projection
    ) {
        MediaType mediaType = projection.getMediaType() != null && !projection.getMediaType().isBlank()
                ? MediaType.valueOf(projection.getMediaType())
                : null;
        return new MediaAssetCurrentPlaybackMetadataSnapshot(
                toUuid(projection.getAssetId()),
                mediaType,
                MediaAssetStatus.valueOf(projection.getStatus()),
                MediaVisibility.valueOf(projection.getVisibility()),
                projection.getCurrentVersionNumber(),
                toUuid(projection.getDeclaredCurrentVersionAssetId()),
                projection.getDeclaredCurrentVersionNumber(),
                projection.getDeclaredCurrentVersionMimeType(),
                projection.getLocalFirstSource() != 0
        );
    }

    private UUID toUuid(String value) {
        return value == null ? null : UUID.fromString(value);
    }
}
