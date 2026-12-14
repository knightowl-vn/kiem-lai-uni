package com.universe.screen.infrastructure.persistence;

import com.universe.screen.domain.ScreenEntrySubtitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackPublicationStatus;

import java.util.Objects;
import java.util.UUID;

public final class ScreenEntrySubtitlePersistenceMapper {

    private ScreenEntrySubtitlePersistenceMapper() {
    }

    public static ScreenEntrySubtitleJpaEntity toEntity(ScreenEntrySubtitle domain) {
        Objects.requireNonNull(domain, "subtitle domain object cannot be null.");
        return new ScreenEntrySubtitleJpaEntity(
                domain.getId().toString(),
                domain.getScreenEntryId().toString(),
                domain.getSubtitleMediaAssetId().toString(),
                domain.getLanguageCode(),
                domain.getDisplayLabel(),
                domain.getFormat(),
                domain.getAccessMode().name(),
                domain.getPublicationStatus().name(),
                domain.isDefault(),
                domain.getDisplayOrder(),
                domain.getCreatedAt(),
                domain.getUpdatedAt()
        );
    }

    public static void updateEntity(ScreenEntrySubtitleJpaEntity entity, ScreenEntrySubtitle domain) {
        Objects.requireNonNull(entity, "ScreenEntrySubtitleJpaEntity cannot be null.");
        Objects.requireNonNull(domain, "subtitle domain object cannot be null.");
        entity.setSubtitleMediaAssetId(domain.getSubtitleMediaAssetId().toString());
        entity.setDisplayLabel(domain.getDisplayLabel());
        entity.setAccessMode(domain.getAccessMode().name());
        entity.setPublicationStatus(domain.getPublicationStatus().name());
        entity.setDefault(domain.isDefault());
        entity.setDisplayOrder(domain.getDisplayOrder());
        entity.setUpdatedAt(domain.getUpdatedAt());
    }

    public static ScreenEntrySubtitle toDomain(ScreenEntrySubtitleJpaEntity entity) {
        Objects.requireNonNull(entity, "ScreenEntrySubtitleJpaEntity cannot be null.");
        return ScreenEntrySubtitle.rehydrate(
                UUID.fromString(entity.getId()),
                UUID.fromString(entity.getScreenEntryId()),
                UUID.fromString(entity.getSubtitleMediaAssetId()),
                entity.getLanguageCode(),
                entity.getDisplayLabel(),
                entity.getFormat(),
                ScreenTrackAccessMode.valueOf(entity.getAccessMode()),
                ScreenTrackPublicationStatus.valueOf(entity.getPublicationStatus()),
                entity.isDefault(),
                entity.getDisplayOrder(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }
}
