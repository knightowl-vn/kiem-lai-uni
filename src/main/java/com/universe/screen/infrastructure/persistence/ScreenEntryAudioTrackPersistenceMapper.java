package com.universe.screen.infrastructure.persistence;

import com.universe.screen.domain.ScreenAudioTrackSourceOrigin;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import com.universe.screen.domain.ScreenTrackPublicationStatus;

import java.util.Objects;
import java.util.UUID;

public final class ScreenEntryAudioTrackPersistenceMapper {

    private ScreenEntryAudioTrackPersistenceMapper() {
    }

    public static ScreenEntryAudioTrackJpaEntity toEntity(ScreenEntryAudioTrack domain) {
        Objects.requireNonNull(domain, "track domain object cannot be null.");
        return new ScreenEntryAudioTrackJpaEntity(
                domain.getId().toString(),
                domain.getScreenEntryId().toString(),
                domain.getAudioMediaAssetId().toString(),
                domain.getTrackKind().name(),
                domain.getSourceOrigin() != null ? domain.getSourceOrigin().name() : null,
                domain.getDerivedFromVideoMediaAssetId() != null ? domain.getDerivedFromVideoMediaAssetId().toString() : null,
                domain.getDerivedFromVideoVersionNumber(),
                domain.getLanguageCode(),
                domain.getDisplayLabel(),
                domain.getAccessMode().name(),
                domain.getPublicationStatus().name(),
                domain.isDefault(),
                domain.getDisplayOrder(),
                domain.getRevocationEpoch(),
                domain.getCreatedAt(),
                domain.getUpdatedAt()
        );
    }

    public static void updateEntity(ScreenEntryAudioTrackJpaEntity entity, ScreenEntryAudioTrack domain) {
        Objects.requireNonNull(entity, "ScreenEntryAudioTrackJpaEntity cannot be null.");
        Objects.requireNonNull(domain, "track domain object cannot be null.");
        entity.setDisplayLabel(domain.getDisplayLabel());
        entity.setAccessMode(domain.getAccessMode().name());
        entity.setPublicationStatus(domain.getPublicationStatus().name());
        entity.setDefault(domain.isDefault());
        entity.setDisplayOrder(domain.getDisplayOrder());
        entity.setRevocationEpoch(domain.getRevocationEpoch());
        entity.setUpdatedAt(domain.getUpdatedAt());
    }

    public static ScreenEntryAudioTrack toDomain(ScreenEntryAudioTrackJpaEntity entity) {
        Objects.requireNonNull(entity, "ScreenEntryAudioTrackJpaEntity cannot be null.");
        return ScreenEntryAudioTrack.rehydrate(
                UUID.fromString(entity.getId()),
                UUID.fromString(entity.getScreenEntryId()),
                UUID.fromString(entity.getAudioMediaAssetId()),
                ScreenTrackKind.valueOf(entity.getTrackKind()),
                entity.getSourceOrigin() != null ? ScreenAudioTrackSourceOrigin.valueOf(entity.getSourceOrigin()) : null,
                entity.getDerivedFromVideoMediaAssetId() != null ? UUID.fromString(entity.getDerivedFromVideoMediaAssetId()) : null,
                entity.getDerivedFromVideoVersionNumber(),
                entity.getLanguageCode(),
                entity.getDisplayLabel(),
                ScreenTrackAccessMode.valueOf(entity.getAccessMode()),
                ScreenTrackPublicationStatus.valueOf(entity.getPublicationStatus()),
                entity.isDefault(),
                entity.getDisplayOrder(),
                entity.getRevocationEpoch(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }
}
