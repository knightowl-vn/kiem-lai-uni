package com.universe.screen.domain;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ScreenEntryCharacter Domain Unit Tests")
class ScreenEntryCharacterTest {

    private static final Instant T0 = Instant.parse("2026-12-13T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-13T10:05:00Z");
    private static final Instant T2 = Instant.parse("2026-12-13T10:10:00Z");
    private static final Instant BEFORE_T0 = Instant.parse("2026-12-13T09:59:59Z");

    @Test
    @DisplayName("Creates valid association with scalar UUIDs, non-negative order, and matching timestamps")
    void shouldCreateValidAssociation() {
        UUID id = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiId = UUID.randomUUID();

        ScreenEntryCharacter association = ScreenEntryCharacter.create(id, entryId, wikiId, 0, T0);

        assertThat(association.getId()).isEqualTo(id);
        assertThat(association.getScreenEntryId()).isEqualTo(entryId);
        assertThat(association.getWikiArticleId()).isEqualTo(wikiId);
        assertThat(association.getDisplayOrder()).isEqualTo(0);
        assertThat(association.getCreatedAt()).isEqualTo(T0);
        assertThat(association.getUpdatedAt()).isEqualTo(T0);
    }

    @Test
    @DisplayName("Rehydrates persisted association with distinct createdAt and updatedAt")
    void shouldRehydrateValidAssociation() {
        UUID id = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiId = UUID.randomUUID();

        ScreenEntryCharacter association = ScreenEntryCharacter.rehydrate(id, entryId, wikiId, 4, T0, T1);

        assertThat(association.getId()).isEqualTo(id);
        assertThat(association.getScreenEntryId()).isEqualTo(entryId);
        assertThat(association.getWikiArticleId()).isEqualTo(wikiId);
        assertThat(association.getDisplayOrder()).isEqualTo(4);
        assertThat(association.getCreatedAt()).isEqualTo(T0);
        assertThat(association.getUpdatedAt()).isEqualTo(T1);
    }

    @Test
    @DisplayName("Rejects null identities, null timestamps, negative displayOrder, and updatedAt before createdAt")
    void shouldRejectInvalidConstructorAndFactoryArguments() {
        UUID id = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiId = UUID.randomUUID();

        assertThatThrownBy(() -> ScreenEntryCharacter.create(null, entryId, wikiId, 0, T0))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ScreenEntryCharacter.create(id, null, wikiId, 0, T0))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ScreenEntryCharacter.create(id, entryId, null, 0, T0))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ScreenEntryCharacter.create(id, entryId, wikiId, 0, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ScreenEntryCharacter.create(id, entryId, wikiId, -1, T0))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> ScreenEntryCharacter.rehydrate(id, entryId, wikiId, 0, null, T0))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ScreenEntryCharacter.rehydrate(id, entryId, wikiId, 0, T0, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> ScreenEntryCharacter.rehydrate(id, entryId, wikiId, -5, T0, T1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ScreenEntryCharacter.rehydrate(id, entryId, wikiId, 0, T1, T0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Reorder updates displayOrder and updatedAt while preserving immutable identities and createdAt")
    void shouldReorderPreservingIdentityAndCreatedAt() {
        UUID id = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiId = UUID.randomUUID();

        ScreenEntryCharacter association = ScreenEntryCharacter.create(id, entryId, wikiId, 2, T0);

        // Unchanged order returns false and leaves updatedAt untouched
        assertThat(association.reorder(2, T1)).isFalse();
        assertThat(association.getDisplayOrder()).isEqualTo(2);
        assertThat(association.getCreatedAt()).isEqualTo(T0);
        assertThat(association.getUpdatedAt()).isEqualTo(T0);

        // Changed order updates displayOrder and updatedAt while keeping createdAt immutable
        assertThat(association.reorder(0, T2)).isTrue();
        assertThat(association.getId()).isEqualTo(id);
        assertThat(association.getScreenEntryId()).isEqualTo(entryId);
        assertThat(association.getWikiArticleId()).isEqualTo(wikiId);
        assertThat(association.getDisplayOrder()).isEqualTo(0);
        assertThat(association.getCreatedAt()).isEqualTo(T0);
        assertThat(association.getUpdatedAt()).isEqualTo(T2);

        // Monotonic updatedAt: earlier valid timestamp >= createdAt does not move updatedAt backward
        assertThat(association.reorder(1, T1)).isTrue();
        assertThat(association.getDisplayOrder()).isEqualTo(1);
        assertThat(association.getUpdatedAt()).isEqualTo(T2);
    }

    @Test
    @DisplayName("Reorder fails atomically on negative order, null timestamp, or timestamp before createdAt")
    void shouldFailReorderAtomicallyOnInvalidInputs() {
        ScreenEntryCharacter association = ScreenEntryCharacter.create(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1, T0
        );

        assertThatThrownBy(() -> association.reorder(-1, T1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> association.reorder(3, null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> association.reorder(3, BEFORE_T0))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(association.getDisplayOrder()).isEqualTo(1);
        assertThat(association.getUpdatedAt()).isEqualTo(T0);
    }

    @Test
    @DisplayName("Equality and hashCode are based on immutable association ID")
    void shouldUseIdForEqualityAndHashCode() {
        UUID sharedId = UUID.randomUUID();
        UUID otherId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiId = UUID.randomUUID();

        ScreenEntryCharacter first = ScreenEntryCharacter.create(sharedId, entryId, wikiId, 0, T0);
        ScreenEntryCharacter sameId = ScreenEntryCharacter.rehydrate(sharedId, entryId, wikiId, 5, T0, T1);
        ScreenEntryCharacter different = ScreenEntryCharacter.create(otherId, entryId, wikiId, 0, T0);

        assertThat(first).isEqualTo(sameId);
        assertThat(first.hashCode()).isEqualTo(sameId.hashCode());
        assertThat(first).isNotEqualTo(different);
    }
}
