package com.universe.wiki.infrastructure.persistence.article;

import com.universe.wiki.application.article.query.character.WikiCharacterAliasCandidateRecord;
import com.universe.wiki.application.article.query.character.WikiCharacterDiagnosticRecord;
import com.universe.wiki.application.article.query.character.WikiCharacterSummaryRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("WikiArticleQueryAdapter Character Query Tests")
class WikiArticleQueryAdapterCharacterTest {

    @Mock
    private SpringDataWikiArticleJpaRepository articleRepository;

    @Mock
    private SpringDataWikiArticleAliasJpaRepository aliasRepository;

    private WikiArticleQueryAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new WikiArticleQueryAdapter(articleRepository, aliasRepository);
    }

    @Test
    @DisplayName("Short-circuits invalid search parameters and empty ID collections without repository calls")
    void shouldShortCircuitInvalidInputs() {
        assertThat(adapter.findPublishedCharacterTitleSearchCandidates("q", "", 10)).isEmpty();
        assertThat(adapter.findPublishedCharacterTitleSearchCandidates("q", "q", 0)).isEmpty();
        assertThat(adapter.findPublishedCharacterAliasSearchCandidates("q", "  ", 10)).isEmpty();
        assertThat(adapter.findPublishedCharacterAliasSearchCandidates("q", "q", -1)).isEmpty();
        assertThat(adapter.findPublishedCharacterSummariesByIds(null)).isEmpty();
        assertThat(adapter.findPublishedCharacterSummariesByIds(Set.of())).isEmpty();
        assertThat(adapter.findPublishedCharacterIdsByIds(Set.of())).isEmpty();
        assertThat(adapter.findCharacterDiagnosticsByIds(Set.of())).isEmpty();

        verifyNoInteractions(articleRepository);
        verifyNoInteractions(aliasRepository);
    }

    @Test
    @DisplayName("Maps published character title and alias search projections with bounded Pageable")
    void shouldMapTitleAndAliasSearchProjections() {
        UUID charId = UUID.randomUUID();
        UUID coverId = UUID.randomUUID();

        WikiCharacterSummaryProjection titleProj = mock(WikiCharacterSummaryProjection.class);
        when(titleProj.getId()).thenReturn(charId.toString());
        when(titleProj.getTitle()).thenReturn("Trần Bình An");
        when(titleProj.getSlug()).thenReturn("tran-binh-an");
        when(titleProj.getArticleType()).thenReturn("CHARACTER");
        when(titleProj.getStatus()).thenReturn("PUBLISHED");
        when(titleProj.getCoverMediaAssetId()).thenReturn(coverId.toString());
        when(titleProj.getCoverPositionX()).thenReturn(null);
        when(titleProj.getCoverPositionY()).thenReturn(70);

        when(articleRepository.findPublishedCharacterTitleSearchCandidates(eq("tran"), eq("tran"), any(Pageable.class)))
                .thenReturn(List.of(titleProj));

        List<WikiCharacterSummaryRecord> titleResults =
                adapter.findPublishedCharacterTitleSearchCandidates("tran", "tran", 12);

        verify(articleRepository).findPublishedCharacterTitleSearchCandidates("tran", "tran", PageRequest.of(0, 12));
        assertThat(titleResults).hasSize(1);
        assertThat(titleResults.get(0).id()).isEqualTo(charId);
        assertThat(titleResults.get(0).coverMediaAssetId()).isEqualTo(coverId);
        assertThat(titleResults.get(0).coverPositionX()).isEqualTo(50);
        assertThat(titleResults.get(0).coverPositionY()).isEqualTo(70);

        WikiCharacterAliasSearchMatchProjection aliasProj = mock(WikiCharacterAliasSearchMatchProjection.class);
        when(aliasProj.getArticleId()).thenReturn(charId.toString());
        when(aliasProj.getTitle()).thenReturn("Trần Bình An");
        when(aliasProj.getSlug()).thenReturn("tran-binh-an");
        when(aliasProj.getArticleType()).thenReturn("CHARACTER");
        when(aliasProj.getStatus()).thenReturn("PUBLISHED");
        when(aliasProj.getAlias()).thenReturn("Bình An");
        when(aliasProj.getCoverMediaAssetId()).thenReturn(null);
        when(aliasProj.getCoverPositionX()).thenReturn(25);
        when(aliasProj.getCoverPositionY()).thenReturn(null);

        when(aliasRepository.findPublishedCharacterAliasSearchCandidates(eq("binh"), eq("binh"), any(Pageable.class)))
                .thenReturn(List.of(aliasProj));

        List<WikiCharacterAliasCandidateRecord> aliasResults =
                adapter.findPublishedCharacterAliasSearchCandidates("binh", "binh", 8);

        verify(aliasRepository).findPublishedCharacterAliasSearchCandidates("binh", "binh", PageRequest.of(0, 8));
        assertThat(aliasResults).hasSize(1);
        assertThat(aliasResults.get(0).articleId()).isEqualTo(charId);
        assertThat(aliasResults.get(0).alias()).isEqualTo("Bình An");
        assertThat(aliasResults.get(0).coverPositionX()).isEqualTo(25);
        assertThat(aliasResults.get(0).coverPositionY()).isEqualTo(50);
    }

    @Test
    @DisplayName("Maps batch summary, eligible ID, and diagnostic projections accurately")
    void shouldMapBatchSummaryEligibleIdsAndDiagnostics() {
        UUID id1 = UUID.randomUUID();
        UUID id2 = UUID.randomUUID();
        Set<UUID> requested = new LinkedHashSet<>(List.of(id1, id2));

        WikiCharacterSummaryProjection summaryProj = mock(WikiCharacterSummaryProjection.class);
        when(summaryProj.getId()).thenReturn(id1.toString());
        when(summaryProj.getTitle()).thenReturn("Ninh Diêu");
        when(summaryProj.getSlug()).thenReturn("ninh-dieu");
        when(summaryProj.getArticleType()).thenReturn("CHARACTER");
        when(summaryProj.getStatus()).thenReturn("PUBLISHED");
        when(summaryProj.getCoverMediaAssetId()).thenReturn(null);
        when(summaryProj.getCoverPositionX()).thenReturn(50);
        when(summaryProj.getCoverPositionY()).thenReturn(50);
        when(articleRepository.findPublishedCharacterSummariesByIds(any())).thenReturn(List.of(summaryProj));

        List<WikiCharacterSummaryRecord> summaries = adapter.findPublishedCharacterSummariesByIds(requested);
        assertThat(summaries).hasSize(1);
        assertThat(summaries.get(0).id()).isEqualTo(id1);

        when(articleRepository.findPublishedCharacterIdsByIds(any())).thenReturn(List.of(id1.toString()));
        Set<UUID> eligibleIds = adapter.findPublishedCharacterIdsByIds(requested);
        assertThat(eligibleIds).containsExactly(id1);

        WikiCharacterDiagnosticProjection diagProj = mock(WikiCharacterDiagnosticProjection.class);
        when(diagProj.getId()).thenReturn(id2.toString());
        when(diagProj.getTitle()).thenReturn("Bài Nháp");
        when(diagProj.getArticleType()).thenReturn("CHARACTER");
        when(diagProj.getStatus()).thenReturn("DRAFT");
        when(articleRepository.findCharacterDiagnosticsByIds(any())).thenReturn(List.of(diagProj));

        Map<UUID, WikiCharacterDiagnosticRecord> diagnostics = adapter.findCharacterDiagnosticsByIds(requested);
        assertThat(diagnostics).containsOnlyKeys(id2);
        assertThat(diagnostics.get(id2).status()).isEqualTo("DRAFT");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<String>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(articleRepository).findCharacterDiagnosticsByIds(captor.capture());
        assertThat(captor.getValue()).containsExactly(id1.toString(), id2.toString());
    }
}
