package com.universe.screen.application.usecase;

import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.contracts.dto.search.ScreenTitleSearchResultDTO;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Privacy, relevance ranking, Vietnamese Unicode normalization, deduplication, and bounded-limit
 * tests for {@link SearchPublishedScreenTitlesUseCase}.
 */
@ExtendWith(MockitoExtension.class)
class SearchPublishedScreenTitlesUseCaseTest {

    @Mock
    private ScreenTitleRepositoryPort titleRepository;

    private static ScreenTitle publishedTitle(UUID id, String slug, String title, String originalTitle, Instant publishedAt) {
        ScreenTitle st = ScreenTitle.createDraft(
                id, slug, title, originalTitle, null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, publishedAt.minusSeconds(60)
        );
        st.publish(publishedAt);
        return st;
    }

    @Test
    void excludesDraftAndArchivedTitlesEvenOnExactTitleMatchAndNavigatesToCanonicalSlug() {
        Instant t = Instant.parse("2026-12-06T12:00:00Z");
        UUID pubId = UUID.randomUUID();
        UUID draftId = UUID.randomUUID();
        UUID archivedId = UUID.randomUUID();

        ScreenTitle published = publishedTitle(pubId, "kiem-lai-phan-1", "Kiếm Lai", "剑来", t);
        ScreenTitle draft = ScreenTitle.createDraft(
                draftId, "kiem-lai-draft", "Kiếm Lai", "剑来", null,
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, null, null, t
        );
        ScreenTitle archived = publishedTitle(archivedId, "kiem-lai-archived", "Kiếm Lai", "剑来", t);
        archived.archive(t.plusSeconds(10));

        when(titleRepository.findPublishedSearchCandidates("kiem lai", "kiem lai", 20))
                .thenReturn(List.of(draft, archived, published, published)); // includes duplicate too!

        SearchPublishedScreenTitlesUseCase useCase = new SearchPublishedScreenTitlesUseCase(titleRepository);
        ScreenTitleSearchResultDTO result = useCase.searchPublishedTitles("  Kiếm   Lai  ", 20);

        assertThat(result.query()).isEqualTo("Kiếm Lai");
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).id()).isEqualTo(pubId);
        assertThat(result.items().get(0).canonicalUrl()).isEqualTo("/screen/kiem-lai-phan-1");
        assertThat(result.items().get(0).structureLabel()).isEqualTo("Phim bộ");
        assertThat(result.items().get(0).presentationLabel()).isEqualTo("Hoạt hình 3D");
    }

    @Test
    void ranksExactPrefixContainsAcrossTitleAndOriginalTitleWithVietnameseDFoldingAndDeterministicTieBreaker() {
        Instant t1 = Instant.parse("2026-12-01T10:00:00Z");
        Instant t2 = Instant.parse("2026-12-05T10:00:00Z");

        ScreenTitle exactTitle = publishedTitle(UUID.fromString("00000000-0000-4000-8000-000000000001"), "dai-ly", "Đại Lý", null, t1);
        ScreenTitle exactOriginal = publishedTitle(UUID.fromString("00000000-0000-4000-8000-000000000002"), "other-1", "Truyền Kỳ", "Đại Lý", t2);
        ScreenTitle prefixTitleNewer = publishedTitle(UUID.fromString("00000000-0000-4000-8000-000000000003"), "dai-ly-2", "Đại Lý Kiếm", null, t2);
        ScreenTitle prefixTitleOlder = publishedTitle(UUID.fromString("00000000-0000-4000-8000-000000000004"), "dai-ly-1", "Đại Lý Truyện", null, t1);
        ScreenTitle containsOriginal = publishedTitle(UUID.fromString("00000000-0000-4000-8000-000000000005"), "other-2", "Phong Vân", "Bí Sử Đại Lý Quốc", t2);

        when(titleRepository.findPublishedSearchCandidates("dai ly", "dai ly", 20))
                .thenReturn(List.of(containsOriginal, prefixTitleOlder, exactOriginal, prefixTitleNewer, exactTitle));

        SearchPublishedScreenTitlesUseCase useCase = new SearchPublishedScreenTitlesUseCase(titleRepository);
        ScreenTitleSearchResultDTO result = useCase.searchPublishedTitles("dai ly", 20);

        assertThat(result.items())
                .extracting(item -> item.slug())
                .containsExactly("dai-ly", "other-1", "dai-ly-2", "dai-ly-1", "other-2");
    }

    @Test
    void enforcesBlankShortCircuitBoundedLimitsAndLikeEscaping() {
        SearchPublishedScreenTitlesUseCase useCase = new SearchPublishedScreenTitlesUseCase(titleRepository);

        assertThat(useCase.searchPublishedTitles("   ", 20).items()).isEmpty();
        assertThat(useCase.searchPublishedTitles(null, 20).items()).isEmpty();
        verify(titleRepository, never()).findPublishedSearchCandidates(anyString(), anyString(), anyInt());

        when(titleRepository.findPublishedSearchCandidates(eq("100%_test"), eq("100\\%\\_test"), eq(20)))
                .thenReturn(List.of());
        useCase.searchPublishedTitles("100%_test", 500); // clamped to MAX_LIMIT=20
        verify(titleRepository).findPublishedSearchCandidates("100%_test", "100\\%\\_test", 20);
    }
}
