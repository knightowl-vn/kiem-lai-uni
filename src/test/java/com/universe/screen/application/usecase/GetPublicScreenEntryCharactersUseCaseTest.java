package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.PublicScreenCharacterListDTO;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.exceptions.PublishedScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.PublishedScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("GetPublicScreenEntryCharactersUseCase Tests")
class GetPublicScreenEntryCharactersUseCaseTest {

    private static final Instant NOW = Instant.parse("2026-12-14T03:00:00Z");

    @Mock
    private ScreenTitleRepositoryPort titleRepository;

    @Mock
    private ScreenEntryRepositoryPort entryRepository;

    @Mock
    private ScreenEntryCharacterRepositoryPort characterRepository;

    @Mock
    private ScreenWikiCharacterPublicPort wikiCharacterPublicPort;

    private GetPublicScreenEntryCharactersUseCase useCase;

    @BeforeEach
    void setUp() {
        PublicScreenCharacterSnapshotReader reader = new PublicScreenCharacterSnapshotReader(
                titleRepository,
                entryRepository,
                characterRepository
        );
        useCase = new GetPublicScreenEntryCharactersUseCase(reader, wikiCharacterPublicPort);
    }

    private ScreenTitle publishedTitle(UUID id) {
        return new ScreenTitle(
                id, "kiem-lai-1", "Kiếm Lai Phần 1", null, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW, 24
        );
    }

    private ScreenEntry publishedEntry(UUID entryId, UUID titleId, ScreenEntryType type) {
        return new ScreenEntry(
                entryId, titleId, type.name().toLowerCase(), type,
                type == ScreenEntryType.FEATURE ? null : 1,
                type.name(), null, null, null, 1200L,
                ScreenPublicationStatus.PUBLISHED, NOW, NOW, NOW
        );
    }

    @Test
    @DisplayName("Preserves Admin-defined entry display_order ASC, id ASC across all 4 entry types and excludes ineligible Wiki IDs")
    void shouldPreserveEntryOrderAcrossAllEntryTypesAndExcludeIneligibleWikiIds() {
        UUID titleId = UUID.randomUUID();
        UUID wiki1 = UUID.randomUUID();
        UUID wiki2 = UUID.randomUUID();
        UUID wikiIneligible = UUID.randomUUID();

        when(titleRepository.findPublishedById(titleId)).thenReturn(Optional.of(publishedTitle(titleId)));

        for (ScreenEntryType type : List.of(
                ScreenEntryType.EPISODE, ScreenEntryType.FEATURE, ScreenEntryType.SPECIAL, ScreenEntryType.TRAILER
        )) {
            UUID entryId = UUID.randomUUID();
            when(entryRepository.findPublishedById(entryId)).thenReturn(Optional.of(publishedEntry(entryId, titleId, type)));
            when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of(
                    ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wiki2, 2, NOW),
                    ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wikiIneligible, 1, NOW),
                    ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wiki1, 0, NOW)
            ));
            when(wikiCharacterPublicPort.findPublishedCharactersByIds(List.of(wiki1, wikiIneligible, wiki2)))
                    .thenReturn(Map.of(
                            wiki1, new ScreenPublicWikiCharacterSummaryDTO(wiki1, "Trần Bình An", "/wiki/character/tran-binh-an", null, null, null, 50, 50),
                            wiki2, new ScreenPublicWikiCharacterSummaryDTO(wiki2, "Ninh Diêu", "/wiki/character/ninh-dieu", null, null, null, 50, 50)
                    ));

            PublicScreenCharacterListDTO result = useCase.execute(titleId, entryId);
            assertThat(result.unavailable()).isFalse();
            assertThat(result.items())
                    .extracting(ScreenPublicWikiCharacterSummaryDTO::wikiArticleId)
                    .containsExactly(wiki1, wiki2);
        }
    }

    @Test
    @DisplayName("Empty associations short-circuit with zero Wiki calls")
    void shouldShortCircuitEmptyEntryAssociations() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        when(titleRepository.findPublishedById(titleId)).thenReturn(Optional.of(publishedTitle(titleId)));
        when(entryRepository.findPublishedById(entryId))
                .thenReturn(Optional.of(publishedEntry(entryId, titleId, ScreenEntryType.EPISODE)));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of());

        PublicScreenCharacterListDTO result = useCase.loadForWatchSafely(titleId, entryId);

        assertThat(result.unavailable()).isFalse();
        assertThat(result.isEmptyAvailable()).isTrue();
        verifyNoInteractions(wikiCharacterPublicPort);
    }

    @Test
    @DisplayName("Enforces published title, published entry, and title-entry ownership")
    void shouldEnforcePublishedOwnership() {
        UUID titleId = UUID.randomUUID();
        UUID otherTitleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();

        when(titleRepository.findPublishedById(titleId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> useCase.execute(titleId, entryId))
                .isInstanceOf(PublishedScreenTitleNotFoundException.class);

        when(titleRepository.findPublishedById(titleId)).thenReturn(Optional.of(publishedTitle(titleId)));
        when(entryRepository.findPublishedById(entryId))
                .thenReturn(Optional.of(publishedEntry(entryId, otherTitleId, ScreenEntryType.EPISODE)));
        assertThatThrownBy(() -> useCase.execute(titleId, entryId))
                .isInstanceOf(PublishedScreenEntryNotFoundException.class);

        verifyNoInteractions(characterRepository, wikiCharacterPublicPort);
    }

    @Test
    @DisplayName("loadForWatchSafely degrades cleanly to unavailable on Wiki outage, persistence failure, or null IDs without throwing")
    void shouldDegradeSafelyOnWatchEnrichmentFailures() {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID wikiA = UUID.randomUUID();

        assertThat(useCase.loadForWatchSafely(null, entryId).unavailable()).isTrue();
        assertThat(useCase.loadForWatchSafely(titleId, null).unavailable()).isTrue();

        when(titleRepository.findPublishedById(titleId)).thenReturn(Optional.of(publishedTitle(titleId)));
        when(entryRepository.findPublishedById(entryId))
                .thenReturn(Optional.of(publishedEntry(entryId, titleId, ScreenEntryType.EPISODE)));

        // Case 1: Wiki lookup failure
        when(characterRepository.findByScreenEntryId(entryId))
                .thenReturn(List.of(ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wikiA, 0, NOW)));
        when(wikiCharacterPublicPort.findPublishedCharactersByIds(any()))
                .thenThrow(new ScreenWikiCharacterLookupException("Wiki down"));

        PublicScreenCharacterListDTO wikiFail = useCase.loadForWatchSafely(titleId, entryId);
        assertThat(wikiFail.unavailable()).isTrue();
        assertThat(wikiFail.items()).isEmpty();
        assertThat(wikiFail.isEmptyAvailable()).isFalse();

        // Case 2: Persistence runtime failure
        when(characterRepository.findByScreenEntryId(entryId))
                .thenThrow(new RuntimeException("DB timeout"));

        PublicScreenCharacterListDTO dbFail = useCase.loadForWatchSafely(titleId, entryId);
        assertThat(dbFail.unavailable()).isTrue();
        assertThat(dbFail.items()).isEmpty();
    }
}
