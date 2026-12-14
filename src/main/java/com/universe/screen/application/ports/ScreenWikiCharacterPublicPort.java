package com.universe.screen.application.ports;

import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchResultDTO;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * Screen-local application port for public, published-only Wiki character search and
 * lightweight summary resolution.
 *
 * <p>Strictly separated from {@link ScreenWikiCharacterAdminPort} so public Screen read paths
 * can never access Admin-only Wiki lifecycle diagnostics. Implementations handle batch chunking
 * transparently when {@code wikiArticleIds} exceeds the underlying Wiki contract batch limit.
 */
public interface ScreenWikiCharacterPublicPort {

    int DEFAULT_SEARCH_LIMIT = 20;
    int MAX_SEARCH_LIMIT = 20;

    /**
     * Searches published Wiki character articles by canonical title and aliases.
     */
    ScreenWikiCharacterSearchResultDTO searchPublishedCharacters(String query, int limit);

    default ScreenWikiCharacterSearchResultDTO searchPublishedCharacters(String query) {
        return searchPublishedCharacters(query, DEFAULT_SEARCH_LIMIT);
    }

    /**
     * Batch-resolves lightweight public summaries for stable Wiki character UUIDs.
     *
     * <p>Accepts arbitrary collection sizes by transparently chunking into bounded Wiki contract
     * batches without silent truncation. Missing, {@code DRAFT}, {@code ARCHIVED}, and
     * non-{@code CHARACTER} IDs are omitted.
     */
    Map<UUID, ScreenPublicWikiCharacterSummaryDTO> findPublishedCharactersByIds(Collection<UUID> wikiArticleIds);
}
