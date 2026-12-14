package com.universe.screen.infrastructure.persistence;

import com.universe.screen.domain.ScreenEntryCharacter;

import java.util.Objects;
import java.util.UUID;

/**
 * Two-way persistence mapper for {@link ScreenEntryCharacter}.
 */
public final class ScreenEntryCharacterPersistenceMapper {

    private ScreenEntryCharacterPersistenceMapper() {
    }

    public static ScreenEntryCharacterJpaEntity toEntity(ScreenEntryCharacter domain) {
        Objects.requireNonNull(domain, "ScreenEntryCharacter domain object cannot be null.");
        return new ScreenEntryCharacterJpaEntity(
                domain.getId().toString(),
                domain.getScreenEntryId().toString(),
                domain.getWikiArticleId().toString(),
                domain.getDisplayOrder(),
                domain.getCreatedAt(),
                domain.getUpdatedAt()
        );
    }

    public static void updateEntity(ScreenEntryCharacterJpaEntity entity, ScreenEntryCharacter domain) {
        Objects.requireNonNull(entity, "ScreenEntryCharacterJpaEntity cannot be null.");
        Objects.requireNonNull(domain, "ScreenEntryCharacter domain object cannot be null.");
        if (!Objects.equals(entity.getId(), domain.getId().toString())) {
            throw new IllegalArgumentException("Association ID is immutable and cannot be changed.");
        }
        if (!Objects.equals(entity.getScreenEntryId(), domain.getScreenEntryId().toString())) {
            throw new IllegalArgumentException("Owning ScreenEntry ID is immutable and cannot be changed.");
        }
        if (!Objects.equals(entity.getWikiArticleId(), domain.getWikiArticleId().toString())) {
            throw new IllegalArgumentException("Referenced Wiki article ID is immutable and cannot be changed.");
        }
        if (!Objects.equals(entity.getCreatedAt(), domain.getCreatedAt())) {
            throw new IllegalArgumentException("Association createdAt timestamp is immutable and cannot be changed.");
        }
        entity.setDisplayOrder(domain.getDisplayOrder());
        entity.setUpdatedAt(domain.getUpdatedAt());
    }

    public static ScreenEntryCharacter toDomain(ScreenEntryCharacterJpaEntity entity) {
        Objects.requireNonNull(entity, "ScreenEntryCharacterJpaEntity cannot be null.");
        return ScreenEntryCharacter.rehydrate(
                UUID.fromString(entity.getId()),
                UUID.fromString(entity.getScreenEntryId()),
                UUID.fromString(entity.getWikiArticleId()),
                entity.getDisplayOrder(),
                entity.getCreatedAt(),
                entity.getUpdatedAt()
        );
    }

    public static ScreenEntryCharacter toDomain(ScreenEntryCharacterRowProjection projection) {
        Objects.requireNonNull(projection, "ScreenEntryCharacterRowProjection cannot be null.");
        return ScreenEntryCharacter.rehydrate(
                UUID.fromString(projection.getId()),
                UUID.fromString(projection.getScreenEntryId()),
                UUID.fromString(projection.getWikiArticleId()),
                projection.getDisplayOrder(),
                projection.getCreatedAt(),
                projection.getUpdatedAt()
        );
    }
}
