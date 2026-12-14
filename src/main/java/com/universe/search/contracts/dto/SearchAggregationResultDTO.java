package com.universe.search.contracts.dto;

import com.universe.novel.contracts.dto.locator.NovelChapterLocatorResultDTO;
import com.universe.screen.contracts.dto.search.ScreenTitleSearchResultDTO;
import com.universe.wiki.contracts.dto.search.WikiNavigationalSearchResultDTO;

import java.util.Objects;

/**
 * Result DTO containing grouped results for Wiki, Novel, Screen, and Community bounded contexts.
 * Preserves separate bounded-context results without cross-context ranking.
 */
public record SearchAggregationResultDTO(
        String query,
        SearchScope scope,
        WikiNavigationalSearchResultDTO wiki,
        NovelChapterLocatorResultDTO novel,
        CommunityProfileSearchResultDTO community,
        ScreenTitleSearchResultDTO screen
) {
    public SearchAggregationResultDTO {
        Objects.requireNonNull(query, "query must not be null");
        Objects.requireNonNull(scope, "scope must not be null");
        Objects.requireNonNull(wiki, "wiki must not be null");
        Objects.requireNonNull(novel, "novel must not be null");
        Objects.requireNonNull(community, "community must not be null");
        Objects.requireNonNull(screen, "screen must not be null");
    }

    /**
     * Backward-compatible 5-arg constructor defaulting {@code screen} to an explicit empty result.
     */
    public SearchAggregationResultDTO(
            String query,
            SearchScope scope,
            WikiNavigationalSearchResultDTO wiki,
            NovelChapterLocatorResultDTO novel,
            CommunityProfileSearchResultDTO community
    ) {
        this(query, scope, wiki, novel, community, ScreenTitleSearchResultDTO.empty());
    }
}
