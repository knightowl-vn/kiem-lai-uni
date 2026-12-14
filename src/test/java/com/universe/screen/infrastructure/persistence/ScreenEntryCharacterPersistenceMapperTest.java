package com.universe.screen.infrastructure.persistence;

import com.universe.screen.domain.ScreenEntryCharacter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("ScreenEntryCharacterPersistenceMapper Unit Tests")
class ScreenEntryCharacterPersistenceMapperTest {

    private static final Instant T0 = Instant.parse("2026-12-13T10:00:00.123456Z");
    private static final Instant T1 = Instant.parse("2026-12-13T10:05:00.654321Z");

    @Test
    @DisplayName("Maps domain to JPA entity and back preserving UUIDs, order, and microsecond timestamps")
    void shouldRoundTripEntityMapping() {
        UUID id = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiId = UUID.randomUUID();

        ScreenEntryCharacter domain = ScreenEntryCharacter.rehydrate(id, entryId, wikiId, 3, T0, T1);
        ScreenEntryCharacterJpaEntity entity = ScreenEntryCharacterPersistenceMapper.toEntity(domain);

        assertThat(entity.getId()).isEqualTo(id.toString());
        assertThat(entity.getScreenEntryId()).isEqualTo(entryId.toString());
        assertThat(entity.getWikiArticleId()).isEqualTo(wikiId.toString());
        assertThat(entity.getDisplayOrder()).isEqualTo(3);
        assertThat(entity.getCreatedAt()).isEqualTo(T0);
        assertThat(entity.getUpdatedAt()).isEqualTo(T1);

        ScreenEntryCharacter rehydrated = ScreenEntryCharacterPersistenceMapper.toDomain(entity);
        assertThat(rehydrated.getId()).isEqualTo(id);
        assertThat(rehydrated.getScreenEntryId()).isEqualTo(entryId);
        assertThat(rehydrated.getWikiArticleId()).isEqualTo(wikiId);
        assertThat(rehydrated.getDisplayOrder()).isEqualTo(3);
        assertThat(rehydrated.getCreatedAt()).isEqualTo(T0);
        assertThat(rehydrated.getUpdatedAt()).isEqualTo(T1);
    }

    @Test
    @DisplayName("Maps native current-read projection cleanly to domain entity")
    void shouldMapNativeProjectionToDomain() {
        UUID id = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiId = UUID.randomUUID();

        ScreenEntryCharacterRowProjection projection = mock(ScreenEntryCharacterRowProjection.class);
        when(projection.getId()).thenReturn(id.toString());
        when(projection.getScreenEntryId()).thenReturn(entryId.toString());
        when(projection.getWikiArticleId()).thenReturn(wikiId.toString());
        when(projection.getDisplayOrder()).thenReturn(7);
        when(projection.getCreatedAt()).thenReturn(T0);
        when(projection.getUpdatedAt()).thenReturn(T1);

        ScreenEntryCharacter domain = ScreenEntryCharacterPersistenceMapper.toDomain(projection);
        assertThat(domain.getId()).isEqualTo(id);
        assertThat(domain.getScreenEntryId()).isEqualTo(entryId);
        assertThat(domain.getWikiArticleId()).isEqualTo(wikiId);
        assertThat(domain.getDisplayOrder()).isEqualTo(7);
        assertThat(domain.getCreatedAt()).isEqualTo(T0);
        assertThat(domain.getUpdatedAt()).isEqualTo(T1);
    }

    @Test
    @DisplayName("updateEntity updates displayOrder and updatedAt while rejecting immutable field mismatches")
    void shouldEnforceImmutabilityDuringUpdateEntity() {
        UUID id = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiId = UUID.randomUUID();

        ScreenEntryCharacter initial = ScreenEntryCharacter.create(id, entryId, wikiId, 1, T0);
        ScreenEntryCharacterJpaEntity entity = ScreenEntryCharacterPersistenceMapper.toEntity(initial);

        ScreenEntryCharacter reordered = ScreenEntryCharacter.rehydrate(id, entryId, wikiId, 4, T0, T1);
        ScreenEntryCharacterPersistenceMapper.updateEntity(entity, reordered);
        assertThat(entity.getDisplayOrder()).isEqualTo(4);
        assertThat(entity.getUpdatedAt()).isEqualTo(T1);
        assertThat(entity.getCreatedAt()).isEqualTo(T0);

        ScreenEntryCharacter wrongOwner = ScreenEntryCharacter.rehydrate(id, UUID.randomUUID(), wikiId, 2, T0, T1);
        assertThatThrownBy(() -> ScreenEntryCharacterPersistenceMapper.updateEntity(entity, wrongOwner))
                .isInstanceOf(IllegalArgumentException.class);

        ScreenEntryCharacter wrongWiki = ScreenEntryCharacter.rehydrate(id, entryId, UUID.randomUUID(), 2, T0, T1);
        assertThatThrownBy(() -> ScreenEntryCharacterPersistenceMapper.updateEntity(entity, wrongWiki))
                .isInstanceOf(IllegalArgumentException.class);

        ScreenEntryCharacter wrongCreatedAt = ScreenEntryCharacter.rehydrate(id, entryId, wikiId, 2, T1, T1);
        assertThatThrownBy(() -> ScreenEntryCharacterPersistenceMapper.updateEntity(entity, wrongCreatedAt))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
