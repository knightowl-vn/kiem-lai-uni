package com.universe.wiki.application.article.query.character;

import com.universe.wiki.application.ports.WikiArticleQueryPort;
import com.universe.wiki.application.ports.WikiPublicCoverImageDeliveryPort;
import com.universe.wiki.contracts.dto.character.WikiCharacterSearchItemDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterSearchResultDTO;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;
import com.universe.wiki.contracts.path.ArticleTypePathMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("WikiCharacterPublicQueryService Tests")
class WikiCharacterPublicQueryServiceTest {

    @Mock
    private WikiArticleQueryPort wikiArticleQueryPort;

    @Mock
    private WikiPublicCoverImageDeliveryPort wikiPublicCoverImageDeliveryPort;

    @Captor
    private ArgumentCaptor<Collection<UUID>> coverIdsCaptor;

    @Captor
    private ArgumentCaptor<Set<UUID>> articleIdsCaptor;

    private WikiCharacterPublicQueryService service;

    @BeforeEach
    void setUp() {
        service = new WikiCharacterPublicQueryService(
                wikiArticleQueryPort,
                new ArticleTypePathMapper(),
                wikiPublicCoverImageDeliveryPort
        );
    }

    // =========================================================================
    // 1. PUBLISHED CHARACTER SEARCH
    // =========================================================================

    @Test
    @DisplayName("Search short-circuits null and blank queries without DB or Media calls")
    void shouldShortCircuitNullAndBlankSearchQueries() {
        WikiCharacterSearchResultDTO nullResult = service.searchPublishedCharacters(null, 20);
        WikiCharacterSearchResultDTO blankResult = service.searchPublishedCharacters("   \t\n  ", 20);

        assertThat(nullResult.query()).isEmpty();
        assertThat(nullResult.items()).isEmpty();
        assertThat(blankResult.query()).isEmpty();
        assertThat(blankResult.items()).isEmpty();

        verifyNoInteractions(wikiArticleQueryPort);
        verifyNoInteractions(wikiPublicCoverImageDeliveryPort);
    }

    @Test
    @DisplayName("Search matches published CHARACTER title with Vietnamese folding, canonical URL, and batched portrait")
    void shouldSearchPublishedCharacterByVietnameseTitle() {
        UUID charId = UUID.randomUUID();
        UUID coverId = UUID.randomUUID();
        WikiCharacterSummaryRecord record = new WikiCharacterSummaryRecord(
                charId, "Đạo Tổ Trần Bình An", "dao-to-tran-binh-an",
                "CHARACTER", "PUBLISHED", coverId, 35, 65
        );

        when(wikiArticleQueryPort.findPublishedCharacterTitleSearchCandidates("dao to", "dao to", 10))
                .thenReturn(List.of(record));
        when(wikiArticleQueryPort.findPublishedCharacterAliasSearchCandidates("dao to", "dao to", 10))
                .thenReturn(List.of());
        when(wikiPublicCoverImageDeliveryPort.resolvePublicCoverUrls(any(), eq(300), eq(true)))
                .thenReturn(Map.of(coverId, "https://res.cloudinary.com/demo/w300_char.webp"));

        WikiCharacterSearchResultDTO result = service.searchPublishedCharacters("  Đạo   Tổ ", 10);

        assertThat(result.query()).isEqualTo("Đạo Tổ");
        assertThat(result.items()).hasSize(1);
        WikiCharacterSearchItemDTO item = result.items().get(0);
        assertThat(item.matchedAlias()).isNull();
        assertThat(item.character().id()).isEqualTo(charId);
        assertThat(item.character().title()).isEqualTo("Đạo Tổ Trần Bình An");
        assertThat(item.character().canonicalUrl()).isEqualTo("/wiki/character/dao-to-tran-binh-an");
        assertThat(item.character().coverMediaAssetId()).isEqualTo(coverId);
        assertThat(item.character().displayCoverImageUrl()).isEqualTo("https://res.cloudinary.com/demo/w300_char.webp");
        assertThat(item.character().fallbackCoverImageUrl()).isEqualTo("/media/assets/" + coverId + "/content");
        assertThat(item.character().coverObjectPosition()).isEqualTo("35% 65%");
        verify(wikiPublicCoverImageDeliveryPort, times(1)).resolvePublicCoverUrls(any(), eq(300), eq(true));
    }

    @Test
    @DisplayName("Search preserves Chinese/Unicode characters and escapes LIKE wildcards literally")
    void shouldSupportUnicodeAndEscapeLikeMetacharacters() {
        UUID chineseCharId = UUID.randomUUID();
        WikiCharacterSummaryRecord chineseRecord = new WikiCharacterSummaryRecord(
                chineseCharId, "陈平安", "chen-ping-an", "CHARACTER", "PUBLISHED", null, 50, 50
        );
        when(wikiArticleQueryPort.findPublishedCharacterTitleSearchCandidates("陈平安", "陈平安", 20))
                .thenReturn(List.of(chineseRecord));
        when(wikiArticleQueryPort.findPublishedCharacterAliasSearchCandidates("陈平安", "陈平安", 20))
                .thenReturn(List.of());

        WikiCharacterSearchResultDTO unicodeResult = service.searchPublishedCharacters("陈平安");
        assertThat(unicodeResult.items()).hasSize(1);
        assertThat(unicodeResult.items().get(0).character().id()).isEqualTo(chineseCharId);
        assertThat(unicodeResult.items().get(0).character().canonicalUrl()).isEqualTo("/wiki/character/chen-ping-an");
        verify(wikiPublicCoverImageDeliveryPort, never()).resolvePublicCoverUrls(any(), anyInt(), anyBoolean());

        when(wikiArticleQueryPort.findPublishedCharacterTitleSearchCandidates(
                "100% real_name\\x", "100\\% real\\_name\\\\x", 20
        )).thenReturn(List.of());
        when(wikiArticleQueryPort.findPublishedCharacterAliasSearchCandidates(
                "100% real_name\\x", "100\\% real\\_name\\\\x", 20
        )).thenReturn(List.of());

        service.searchPublishedCharacters("100% Real_Name\\x", 20);
        verify(wikiArticleQueryPort).findPublishedCharacterTitleSearchCandidates(
                "100% real_name\\x", "100\\% real\\_name\\\\x", 20
        );
        verify(wikiArticleQueryPort).findPublishedCharacterAliasSearchCandidates(
                "100% real_name\\x", "100\\% real\\_name\\\\x", 20
        );
    }

    @Test
    @DisplayName("Search defensively excludes DRAFT, ARCHIVED, and non-CHARACTER records")
    void shouldDefensivelyExcludeNonCharacterAndNonPublishedSearchCandidates() {
        UUID validId = UUID.randomUUID();
        UUID draftId = UUID.randomUUID();
        UUID archivedId = UUID.randomUUID();
        UUID locationId = UUID.randomUUID();

        when(wikiArticleQueryPort.findPublishedCharacterTitleSearchCandidates("kiem", "kiem", 20))
                .thenReturn(List.of(
                        new WikiCharacterSummaryRecord(validId, "Kiếm Khách", "kiem-khach", "CHARACTER", "PUBLISHED", null, 50, 50),
                        new WikiCharacterSummaryRecord(draftId, "Kiếm Nháp", "kiem-nhap", "CHARACTER", "DRAFT", null, 50, 50),
                        new WikiCharacterSummaryRecord(archivedId, "Kiếm Cũ", "kiem-cu", "CHARACTER", "ARCHIVED", null, 50, 50),
                        new WikiCharacterSummaryRecord(locationId, "Kiếm Sơn", "kiem-son", "LOCATION", "PUBLISHED", null, 50, 50)
                ));
        when(wikiArticleQueryPort.findPublishedCharacterAliasSearchCandidates("kiem", "kiem", 20))
                .thenReturn(List.of(
                        new WikiCharacterAliasCandidateRecord(locationId, "Kiếm Sơn", "kiem-son", "LOCATION", "PUBLISHED", "Kiếm", null, 50, 50),
                        new WikiCharacterAliasCandidateRecord(draftId, "Kiếm Nháp", "kiem-nhap", "CHARACTER", "DRAFT", "Kiếm", null, 50, 50)
                ));

        WikiCharacterSearchResultDTO result = service.searchPublishedCharacters("Kiếm", 20);

        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).character().id()).isEqualTo(validId);
    }

    @Test
    @DisplayName("Search deduplicates title and multiple aliases per character with 6-tier deterministic ranking")
    void shouldRankSixTiersAndDeduplicateTitleAndMultipleAliasesDeterministically() {
        UUID id1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID id2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID id3 = UUID.fromString("00000000-0000-0000-0000-000000000003");
        UUID id4 = UUID.fromString("00000000-0000-0000-0000-000000000004");
        UUID id5 = UUID.fromString("00000000-0000-0000-0000-000000000005");
        UUID id6 = UUID.fromString("00000000-0000-0000-0000-000000000006");

        when(wikiArticleQueryPort.findPublishedCharacterTitleSearchCandidates("kiem tien", "kiem tien", 20))
                .thenReturn(List.of(
                        new WikiCharacterSummaryRecord(id5, "Lạc Phách Sơn Kiếm Tiên", "char-5", "CHARACTER", "PUBLISHED", null, 50, 50),
                        new WikiCharacterSummaryRecord(id3, "Kiếm Tiên Đệ Nhất", "char-3", "CHARACTER", "PUBLISHED", null, 50, 50),
                        new WikiCharacterSummaryRecord(id1, "Kiếm Tiên", "char-1", "CHARACTER", "PUBLISHED", null, 50, 50),
                        // id4 also matches title contains (rank 5), but alias prefix (rank 4) must win
                        new WikiCharacterSummaryRecord(id4, "Tạ Linh Kiếm Tiên", "char-4", "CHARACTER", "PUBLISHED", null, 50, 50)
                ));
        when(wikiArticleQueryPort.findPublishedCharacterAliasSearchCandidates("kiem tien", "kiem tien", 20))
                .thenReturn(List.of(
                        new WikiCharacterAliasCandidateRecord(id6, "Cố Thao", "char-6", "CHARACTER", "PUBLISHED", "Tân Sinh Kiếm Tiên Giả", null, 50, 50),
                        new WikiCharacterAliasCandidateRecord(id4, "Tạ Linh Kiếm Tiên", "char-4", "CHARACTER", "PUBLISHED", "Kiếm Tiên Đại Sư", null, 50, 50),
                        new WikiCharacterAliasCandidateRecord(id4, "Tạ Linh Kiếm Tiên", "char-4", "CHARACTER", "PUBLISHED", "Kiếm Tiên Chi Tử", null, 50, 50),
                        new WikiCharacterAliasCandidateRecord(id2, "Bạch Dã", "char-2", "CHARACTER", "PUBLISHED", "Kiếm Tiên", null, 50, 50)
                ));

        WikiCharacterSearchResultDTO result = service.searchPublishedCharacters("Kiếm Tiên", 20);

        assertThat(result.items()).extracting(i -> i.character().id())
                .containsExactly(id1, id2, id3, id4, id5, id6)
                .doesNotHaveDuplicates();
        // id4 kept rank 4 alias prefix and alphabetically smaller alias tie-breaker
        assertThat(result.items().get(3).matchedAlias()).isEqualTo("Kiếm Tiên Chi Tử");
    }

    @Test
    @DisplayName("Search enforces default limit 20, custom limit < 20, and clamps limit > 20")
    void shouldEnforceSearchResultLimitBounds() {
        List<WikiCharacterSummaryRecord> records = new ArrayList<>();
        for (int i = 1; i <= 25; i++) {
            UUID id = UUID.fromString(String.format("00000000-0000-0000-0000-%012d", i));
            records.add(new WikiCharacterSummaryRecord(
                    id, "Kiếm Khách " + i, "kiem-khach-" + i, "CHARACTER", "PUBLISHED", null, 50, 50
            ));
        }

        when(wikiArticleQueryPort.findPublishedCharacterTitleSearchCandidates(eq("kiem"), eq("kiem"), eq(20)))
                .thenReturn(records);
        when(wikiArticleQueryPort.findPublishedCharacterAliasSearchCandidates(eq("kiem"), eq("kiem"), eq(20)))
                .thenReturn(List.of());
        when(wikiArticleQueryPort.findPublishedCharacterTitleSearchCandidates(eq("kiem"), eq("kiem"), eq(5)))
                .thenReturn(records.subList(0, 5));
        when(wikiArticleQueryPort.findPublishedCharacterAliasSearchCandidates(eq("kiem"), eq("kiem"), eq(5)))
                .thenReturn(List.of());

        assertThat(service.searchPublishedCharacters("Kiếm", 0).items()).hasSize(20);
        assertThat(service.searchPublishedCharacters("Kiếm", -3).items()).hasSize(20);
        assertThat(service.searchPublishedCharacters("Kiếm", 99).items()).hasSize(20);
        assertThat(service.searchPublishedCharacters("Kiếm", 5).items()).hasSize(5);
    }

    // =========================================================================
    // 2. BATCH PUBLIC CHARACTER SUMMARIES
    // =========================================================================

    @Test
    @DisplayName("Batch lookup short-circuits null, empty, and all-null collections with zero DB or Media calls")
    void shouldShortCircuitEmptyAndNullBatchInputs() {
        assertThat(service.findPublishedCharactersByIds(null)).isEmpty();
        assertThat(service.findPublishedCharactersByIds(List.of())).isEmpty();
        assertThat(service.findPublishedCharactersByIds(Arrays.asList(null, null))).isEmpty();

        verifyNoInteractions(wikiArticleQueryPort);
        verifyNoInteractions(wikiPublicCoverImageDeliveryPort);
    }

    @Test
    @DisplayName("Batch lookup returns only published CHARACTER summaries, deduplicates inputs & covers, and falls back safely")
    void shouldBatchResolveEligiblePublishedCharacterSummariesWithDeduplicatedCovers() {
        UUID charA = UUID.randomUUID();
        UUID charB = UUID.randomUUID();
        UUID charNoCover = UUID.randomUUID();
        UUID charFallbackCover = UUID.randomUUID();
        UUID draftChar = UUID.randomUUID();
        UUID archivedChar = UUID.randomUUID();
        UUID publishedLocation = UUID.randomUUID();
        UUID missingId = UUID.randomUUID();

        UUID sharedCover = UUID.randomUUID();
        UUID fallbackCover = UUID.randomUUID();

        List<UUID> input = Arrays.asList(
                charA, null, charB, charA, charNoCover, charFallbackCover,
                draftChar, archivedChar, publishedLocation, missingId
        );

        when(wikiArticleQueryPort.findPublishedCharacterSummariesByIds(any()))
                .thenReturn(List.of(
                        new WikiCharacterSummaryRecord(charB, "Ninh Diêu", "ninh-dieu", "CHARACTER", "PUBLISHED", sharedCover, 45, 55),
                        new WikiCharacterSummaryRecord(charA, "Trần Bình An", "tran-binh-an", "CHARACTER", "PUBLISHED", sharedCover, 50, 20),
                        new WikiCharacterSummaryRecord(charNoCover, "Tề Tĩnh Xuân", "te-tinh-xuan", "CHARACTER", "PUBLISHED", null, 50, 50),
                        new WikiCharacterSummaryRecord(charFallbackCover, "A Lương", "a-luong", "CHARACTER", "PUBLISHED", fallbackCover, 60, 40),
                        // Defensive check: ineligible rows must still be filtered out if ever returned
                        new WikiCharacterSummaryRecord(draftChar, "Nháp", "nhap", "CHARACTER", "DRAFT", UUID.randomUUID(), 50, 50),
                        new WikiCharacterSummaryRecord(archivedChar, "Lưu Trữ", "luu-tru", "CHARACTER", "ARCHIVED", UUID.randomUUID(), 50, 50),
                        new WikiCharacterSummaryRecord(publishedLocation, "Ly Châu Động Thiên", "ly-chau", "LOCATION", "PUBLISHED", UUID.randomUUID(), 50, 50)
                ));
        when(wikiPublicCoverImageDeliveryPort.resolvePublicCoverUrls(any(), eq(300), eq(true)))
                .thenReturn(Map.of(sharedCover, "https://res.cloudinary.com/demo/w300_shared.webp"));

        Map<UUID, WikiPublicCharacterSummaryDTO> result = service.findPublishedCharactersByIds(input);

        // Input IDs deduplicated before DB query
        verify(wikiArticleQueryPort, times(1)).findPublishedCharacterSummariesByIds(articleIdsCaptor.capture());
        assertThat(articleIdsCaptor.getValue())
                .containsExactly(charA, charB, charNoCover, charFallbackCover, draftChar, archivedChar, publishedLocation, missingId);

        // Full article body methods never called
        verify(wikiArticleQueryPort, never()).findPublishedById(any());
        verify(wikiArticleQueryPort, never()).findDetailById(any());

        // Only eligible covers resolved in 1 deduplicated batch call (ineligible covers excluded)
        verify(wikiPublicCoverImageDeliveryPort, times(1))
                .resolvePublicCoverUrls(coverIdsCaptor.capture(), eq(300), eq(true));
        assertThat(coverIdsCaptor.getValue()).containsExactly(sharedCover, fallbackCover);

        // Result preserves first-seen input order and omits all ineligible/missing IDs
        assertThat(result.keySet()).containsExactly(charA, charB, charNoCover, charFallbackCover);
        assertThat(result).doesNotContainKeys(draftChar, archivedChar, publishedLocation, missingId);

        WikiPublicCharacterSummaryDTO dtoA = result.get(charA);
        assertThat(dtoA.title()).isEqualTo("Trần Bình An");
        assertThat(dtoA.canonicalUrl()).isEqualTo("/wiki/character/tran-binh-an");
        assertThat(dtoA.displayCoverImageUrl()).isEqualTo("https://res.cloudinary.com/demo/w300_shared.webp");
        assertThat(dtoA.fallbackCoverImageUrl()).isEqualTo("/media/assets/" + sharedCover + "/content");
        assertThat(dtoA.coverObjectPosition()).isEqualTo("50% 20%");

        WikiPublicCharacterSummaryDTO dtoNoCover = result.get(charNoCover);
        assertThat(dtoNoCover.coverMediaAssetId()).isNull();
        assertThat(dtoNoCover.displayCoverImageUrl()).isNull();
        assertThat(dtoNoCover.fallbackCoverImageUrl()).isNull();

        WikiPublicCharacterSummaryDTO dtoFallback = result.get(charFallbackCover);
        assertThat(dtoFallback.displayCoverImageUrl()).isEqualTo("/media/assets/" + fallbackCover + "/content");
        assertThat(dtoFallback.fallbackCoverImageUrl()).isEqualTo("/media/assets/" + fallbackCover + "/content");
    }

    @Test
    @DisplayName("Batch lookup performs zero Media calls when eligible characters have no covers")
    void shouldSkipMediaResolutionWhenNoEligibleCoversExist() {
        UUID charId = UUID.randomUUID();
        when(wikiArticleQueryPort.findPublishedCharacterSummariesByIds(Set.of(charId)))
                .thenReturn(List.of(
                        new WikiCharacterSummaryRecord(charId, "Trần Bình An", "tran-binh-an", "CHARACTER", "PUBLISHED", null, 50, 50)
                ));

        Map<UUID, WikiPublicCharacterSummaryDTO> result = service.findPublishedCharactersByIds(List.of(charId));

        assertThat(result).containsOnlyKeys(charId);
        verifyNoInteractions(wikiPublicCoverImageDeliveryPort);
    }

    @Test
    @DisplayName("Batch lookup allows 100 distinct IDs (even with duplicates) and rejects > 100 without silent truncation")
    void shouldEnforceBatchLimitWithoutSilentTruncation() {
        List<UUID> hundredDistinctWithDuplicates = new ArrayList<>();
        for (int i = 0; i < WikiCharacterPublicContract.MAX_BATCH_IDS; i++) {
            hundredDistinctWithDuplicates.add(UUID.randomUUID());
        }
        // Adding duplicates keeps distinct count at 100 -> allowed
        hundredDistinctWithDuplicates.add(hundredDistinctWithDuplicates.get(0));
        hundredDistinctWithDuplicates.add(hundredDistinctWithDuplicates.get(1));

        when(wikiArticleQueryPort.findPublishedCharacterSummariesByIds(any())).thenReturn(List.of());
        assertThat(service.findPublishedCharactersByIds(hundredDistinctWithDuplicates)).isEmpty();
        verify(wikiArticleQueryPort, times(1)).findPublishedCharacterSummariesByIds(any());

        // 101 distinct IDs -> throws IllegalArgumentException before DB/Media call
        List<UUID> overLimit = new ArrayList<>(hundredDistinctWithDuplicates);
        overLimit.add(UUID.randomUUID());

        assertThatThrownBy(() -> service.findPublishedCharactersByIds(overLimit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("100");
        verify(wikiArticleQueryPort, times(1)).findPublishedCharacterSummariesByIds(any());
        verifyNoInteractions(wikiPublicCoverImageDeliveryPort);
    }

    @Test
    @DisplayName("Batch lookup propagates persistence failures instead of returning false empty results")
    void shouldPropagatePersistenceFailureOnPublicBatchLookup() {
        UUID charId = UUID.randomUUID();
        when(wikiArticleQueryPort.findPublishedCharacterSummariesByIds(Set.of(charId)))
                .thenThrow(new IllegalStateException("DB unavailable"));

        assertThatThrownBy(() -> service.findPublishedCharactersByIds(List.of(charId)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DB unavailable");
    }
}
