package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.PublicScreenCharacterListDTO;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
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
import com.universe.screen.infrastructure.wiki.ScreenWikiCharacterPublicAdapter;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("GetPublicScreenTitleCharactersUseCase Tests")
class GetPublicScreenTitleCharactersUseCaseTest {

    private static final Instant NOW = Instant.parse("2026-12-14T03:00:00Z");

    @Mock
    private ScreenTitleRepositoryPort titleRepository;

    @Mock
    private ScreenEntryRepositoryPort entryRepository;

    @Mock
    private ScreenEntryCharacterRepositoryPort characterRepository;

    @Mock
    private ScreenWikiCharacterPublicPort wikiCharacterPublicPort;

    private GetPublicScreenTitleCharactersUseCase useCase;

    @BeforeEach
    void setUp() {
        PublicScreenCharacterSnapshotReader reader = new PublicScreenCharacterSnapshotReader(
                titleRepository,
                entryRepository,
                characterRepository
        );
        useCase = new GetPublicScreenTitleCharactersUseCase(reader, wikiCharacterPublicPort);
    }

    private ScreenTitle publishedTitle(UUID id, String slug) {
        return new ScreenTitle(
                id,
                slug,
                "Kiếm Lai Phần 1",
                null,
                "Tóm tắt",
                ScreenStructure.SERIES,
                ScreenPresentation.ANIMATION_3D,
                null,
                null,
                ScreenPublicationStatus.PUBLISHED,
                NOW,
                NOW,
                NOW,
                24
        );
    }

    private ScreenEntry publishedEntry(UUID id, UUID titleId, String slug, ScreenEntryType type, Integer number) {
        return new ScreenEntry(
                id,
                titleId,
                slug,
                type,
                number,
                slug,
                null,
                null,
                null,
                1440L,
                ScreenPublicationStatus.PUBLISHED,
                NOW,
                NOW,
                NOW
        );
    }

    private ScreenPublicWikiCharacterSummaryDTO summary(UUID wikiId, String title, String slug) {
        return new ScreenPublicWikiCharacterSummaryDTO(
                wikiId,
                title,
                "/wiki/character/" + slug,
                null,
                null,
                null,
                50,
                50
        );
    }

    @Test
    @DisplayName("Unknown, blank, DRAFT, or ARCHIVED title throws PublishedScreenTitleNotFoundException with zero entry/character/Wiki calls")
    void shouldRejectUnknownOrUnpublishedTitle() {
        when(titleRepository.findPublishedBySlug("draft-title")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> useCase.execute("  "))
                .isInstanceOf(PublishedScreenTitleNotFoundException.class);
        assertThatThrownBy(() -> useCase.execute("Draft-Title"))
                .isInstanceOf(PublishedScreenTitleNotFoundException.class);

        verify(titleRepository).findPublishedBySlug("draft-title");
        verifyNoInteractions(entryRepository, characterRepository, wikiCharacterPublicPort);
    }

    @Test
    @DisplayName("Published title with zero published entries returns confirmed empty with zero association and Wiki calls")
    void shouldShortCircuitWhenNoPublishedEntries() {
        UUID titleId = UUID.randomUUID();
        when(titleRepository.findPublishedBySlug("kiem-lai-1")).thenReturn(Optional.of(publishedTitle(titleId, "kiem-lai-1")));
        when(entryRepository.findPublishedByTitleId(titleId)).thenReturn(List.of());

        PublicScreenCharacterListDTO result = useCase.execute("kiem-lai-1");

        assertThat(result.unavailable()).isFalse();
        assertThat(result.items()).isEmpty();
        verifyNoInteractions(characterRepository, wikiCharacterPublicPort);
    }

    @Test
    @DisplayName("Published title with published entries but zero character associations returns confirmed empty with zero Wiki calls")
    void shouldShortCircuitWhenNoAssociations() {
        UUID titleId = UUID.randomUUID();
        UUID ep1Id = UUID.randomUUID();
        when(titleRepository.findPublishedBySlug("kiem-lai-1")).thenReturn(Optional.of(publishedTitle(titleId, "kiem-lai-1")));
        when(entryRepository.findPublishedByTitleId(titleId))
                .thenReturn(List.of(publishedEntry(ep1Id, titleId, "tap-1", ScreenEntryType.EPISODE, 1)));
        when(characterRepository.findByScreenEntryIdIn(List.of(ep1Id))).thenReturn(List.of());

        PublicScreenCharacterListDTO result = useCase.execute("kiem-lai-1");

        assertThat(result.unavailable()).isFalse();
        assertThat(result.items()).isEmpty();
        verifyNoInteractions(wikiCharacterPublicPort);
    }

    @Test
    @DisplayName("Aggregates in canonical entry order (EPISODE -> SPECIAL -> TRAILER), per-entry display_order ASC, id ASC, deduplicates by first appearance, and filters ineligible Wiki IDs")
    void shouldDeduplicateInCanonicalFirstAppearanceOrderAndFilterIneligibleWikiIds() {
        UUID titleId = UUID.randomUUID();
        UUID ep1Id = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID ep2Id = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID sp1Id = UUID.fromString("00000000-0000-0000-0000-000000000003");
        UUID tr1Id = UUID.fromString("00000000-0000-0000-0000-000000000004");

        UUID wikiA = UUID.fromString("10000000-0000-0000-0000-000000000001");
        UUID wikiB = UUID.fromString("10000000-0000-0000-0000-000000000002");
        UUID wikiC = UUID.fromString("10000000-0000-0000-0000-000000000003");
        UUID wikiD = UUID.fromString("10000000-0000-0000-0000-000000000004");
        UUID wikiDraftOrMissing = UUID.fromString("10000000-0000-0000-0000-000000000005");

        when(titleRepository.findPublishedBySlug("kiem-lai-1")).thenReturn(Optional.of(publishedTitle(titleId, "kiem-lai-1")));
        // Returned intentionally out of canonical order
        when(entryRepository.findPublishedByTitleId(titleId)).thenReturn(List.of(
                publishedEntry(tr1Id, titleId, "trailer-1", ScreenEntryType.TRAILER, 1),
                publishedEntry(ep2Id, titleId, "tap-2", ScreenEntryType.EPISODE, 2),
                publishedEntry(sp1Id, titleId, "sp-1", ScreenEntryType.SPECIAL, 1),
                publishedEntry(ep1Id, titleId, "tap-1", ScreenEntryType.EPISODE, 1)
        ));

        // Associations across entries:
        // EP1: [wikiB (order 0), wikiA (order 1)]
        // EP2: [wikiDraftOrMissing (order 0), wikiA (duplicate, order 1), wikiC (order 2)]
        // SP1: [wikiB (duplicate, order 0), wikiD (order 1)]
        // TR1: [wikiC (duplicate, order 0)]
        when(characterRepository.findByScreenEntryIdIn(List.of(ep1Id, ep2Id, sp1Id, tr1Id))).thenReturn(List.of(
                ScreenEntryCharacter.create(UUID.randomUUID(), ep1Id, wikiA, 1, NOW),
                ScreenEntryCharacter.create(UUID.randomUUID(), ep1Id, wikiB, 0, NOW),
                ScreenEntryCharacter.create(UUID.randomUUID(), ep2Id, wikiDraftOrMissing, 0, NOW),
                ScreenEntryCharacter.create(UUID.randomUUID(), ep2Id, wikiA, 1, NOW),
                ScreenEntryCharacter.create(UUID.randomUUID(), ep2Id, wikiC, 2, NOW),
                ScreenEntryCharacter.create(UUID.randomUUID(), sp1Id, wikiB, 0, NOW),
                ScreenEntryCharacter.create(UUID.randomUUID(), sp1Id, wikiD, 1, NOW),
                ScreenEntryCharacter.create(UUID.randomUUID(), tr1Id, wikiC, 0, NOW)
        ));

        // Wiki returns only currently published CHARACTER summaries (with renamed title/canonicalUrl for wikiA!)
        // wikiDraftOrMissing is omitted by Wiki public contract
        Map<UUID, ScreenPublicWikiCharacterSummaryDTO> wikiSummaries = new LinkedHashMap<>();
        wikiSummaries.put(wikiB, summary(wikiB, "Ninh Diêu", "ninh-dieu"));
        wikiSummaries.put(wikiA, summary(wikiA, "Trần Bình An (Tên mới)", "tran-binh-an-moi"));
        wikiSummaries.put(wikiC, summary(wikiC, "Tề Tĩnh Xuân", "te-tinh-xuan"));
        wikiSummaries.put(wikiD, summary(wikiD, "Lưu Tiện Dương", "luu-tien-duong"));

        when(wikiCharacterPublicPort.findPublishedCharactersByIds(
                List.of(wikiB, wikiA, wikiDraftOrMissing, wikiC, wikiD)
        )).thenReturn(wikiSummaries);

        PublicScreenCharacterListDTO result = useCase.execute("kiem-lai-1");

        assertThat(result.unavailable()).isFalse();
        assertThat(result.items())
                .extracting(ScreenPublicWikiCharacterSummaryDTO::wikiArticleId)
                .containsExactly(wikiB, wikiA, wikiC, wikiD);
        assertThat(result.items().get(1).title()).isEqualTo("Trần Bình An (Tên mới)");
        assertThat(result.items().get(1).canonicalUrl()).isEqualTo("/wiki/character/tran-binh-an-moi");
    }

    @Test
    @DisplayName("Chunks > 100 published entries (125 entries -> 100 + 25) and resolves > 250 unique characters (275 IDs -> 100 + 100 + 75) with zero silent truncation")
    @SuppressWarnings("unchecked")
    void shouldChunkLargeEntryListsAndLargeUniqueCharacterSetsWithoutTruncation() {
        UUID titleId = UUID.randomUUID();
        when(titleRepository.findPublishedBySlug("kiem-lai-long")).thenReturn(Optional.of(publishedTitle(titleId, "kiem-lai-long")));

        // 125 published episodes
        List<ScreenEntry> entries = new ArrayList<>();
        List<UUID> expectedWikiOrder = new ArrayList<>();
        Map<UUID, List<ScreenEntryCharacter>> rowsByEntry = new LinkedHashMap<>();

        for (int ep = 1; ep <= 125; ep++) {
            UUID entryId = UUID.nameUUIDFromBytes(("entry-" + ep).getBytes());
            entries.add(publishedEntry(entryId, titleId, "tap-" + ep, ScreenEntryType.EPISODE, ep));
            List<ScreenEntryCharacter> entryRows = new ArrayList<>();
            // 2 unique characters per episode for ep 1..125 (250) + 1 extra for ep 1..25 (25) = 275 unique characters!
            int countForEntry = ep <= 25 ? 3 : 2;
            for (int c = 0; c < countForEntry; c++) {
                UUID wikiId = UUID.nameUUIDFromBytes(("wiki-" + ep + "-" + c).getBytes());
                expectedWikiOrder.add(wikiId);
                entryRows.add(ScreenEntryCharacter.create(
                        UUID.nameUUIDFromBytes(("assoc-" + ep + "-" + c).getBytes()),
                        entryId,
                        wikiId,
                        c,
                        NOW
                ));
            }
            rowsByEntry.put(entryId, entryRows);
        }

        when(entryRepository.findPublishedByTitleId(titleId)).thenReturn(entries);
        when(characterRepository.findByScreenEntryIdIn(anyCollection())).thenAnswer(inv -> {
            Collection<UUID> batch = inv.getArgument(0);
            assertThat(batch.size()).isLessThanOrEqualTo(ScreenEntryCharacterRepositoryPort.MAX_BATCH_ENTRY_IDS);
            List<ScreenEntryCharacter> out = new ArrayList<>();
            for (UUID entryId : batch) {
                out.addAll(rowsByEntry.getOrDefault(entryId, List.of()));
            }
            return out;
        });

        // Wire real ScreenWikiCharacterPublicAdapter around mocked WikiCharacterPublicContract to prove real chunking > 250!
        WikiCharacterPublicContract wikiContract = mock(WikiCharacterPublicContract.class);
        when(wikiContract.findPublishedCharactersByIds(anyCollection())).thenAnswer(inv -> {
            Collection<UUID> batch = inv.getArgument(0);
            assertThat(batch.size()).isLessThanOrEqualTo(WikiCharacterPublicContract.MAX_BATCH_IDS);
            Map<UUID, WikiPublicCharacterSummaryDTO> map = new LinkedHashMap<>();
            for (UUID id : batch) {
                map.put(id, new WikiPublicCharacterSummaryDTO(
                        id, "Character " + id, "/wiki/character/" + id, null, null, null, 50, 50
                ));
            }
            return map;
        });

        GetPublicScreenTitleCharactersUseCase useCaseWithRealAdapter = new GetPublicScreenTitleCharactersUseCase(
                new PublicScreenCharacterSnapshotReader(titleRepository, entryRepository, characterRepository),
                new ScreenWikiCharacterPublicAdapter(wikiContract)
        );

        PublicScreenCharacterListDTO result = useCaseWithRealAdapter.execute("kiem-lai-long");

        // Verify entry batching: 125 entries -> 2 repository calls (100 + 25)
        ArgumentCaptor<Collection<UUID>> entryBatchCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(characterRepository, times(2)).findByScreenEntryIdIn(entryBatchCaptor.capture());
        assertThat(entryBatchCaptor.getAllValues()).extracting(Collection::size).containsExactly(100, 25);

        // Verify Wiki batching: 275 unique characters -> 3 Wiki contract calls (100 + 100 + 75)
        ArgumentCaptor<Collection<UUID>> wikiBatchCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(wikiContract, times(3)).findPublishedCharactersByIds(wikiBatchCaptor.capture());
        assertThat(wikiBatchCaptor.getAllValues()).extracting(Collection::size).containsExactly(100, 100, 75);

        // Verify zero silent truncation and exact first-appearance order across all 275 characters
        assertThat(result.unavailable()).isFalse();
        assertThat(result.items()).hasSize(275);
        assertThat(result.items())
                .extracting(ScreenPublicWikiCharacterSummaryDTO::wikiArticleId)
                .containsExactlyElementsOf(expectedWikiOrder);
    }

    @Test
    @DisplayName("Propagates ScreenWikiCharacterLookupException on Wiki outage instead of fabricating an empty list")
    void shouldPropagateWikiLookupException() {
        UUID titleId = UUID.randomUUID();
        UUID ep1Id = UUID.randomUUID();
        UUID wikiA = UUID.randomUUID();
        when(titleRepository.findPublishedBySlug("kiem-lai-1")).thenReturn(Optional.of(publishedTitle(titleId, "kiem-lai-1")));
        when(entryRepository.findPublishedByTitleId(titleId))
                .thenReturn(List.of(publishedEntry(ep1Id, titleId, "tap-1", ScreenEntryType.EPISODE, 1)));
        when(characterRepository.findByScreenEntryIdIn(List.of(ep1Id)))
                .thenReturn(List.of(ScreenEntryCharacter.create(UUID.randomUUID(), ep1Id, wikiA, 0, NOW)));
        when(wikiCharacterPublicPort.findPublishedCharactersByIds(any()))
                .thenThrow(new ScreenWikiCharacterLookupException("Wiki unavailable"));

        assertThatThrownBy(() -> useCase.execute("kiem-lai-1"))
                .isInstanceOf(ScreenWikiCharacterLookupException.class);
    }
}
