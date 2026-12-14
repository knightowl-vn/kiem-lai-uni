package com.universe.wiki.contracts.interfaces;

import com.universe.wiki.contracts.dto.character.WikiCharacterSearchResultDTO;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;

/**
 * Public published-only Wiki character contract for cross-module consumers.
 *
 * <p>Exposes only eligible published character articles
 * ({@code ArticleType.CHARACTER} and {@code ArticleStatus.PUBLISHED}).
 * Never exposes unpublished drafts, archived articles, non-character articles,
 * or Admin diagnostic metadata.
 */
public interface WikiCharacterPublicContract {

    int DEFAULT_SEARCH_LIMIT = 20;
    int MAX_SEARCH_LIMIT = 20;
    int MAX_BATCH_IDS = 100;

    /**
     * Searches published Wiki character articles by canonical title and aliases.
     *
     * <p>{@code CHARACTER} and {@code PUBLISHED} filtering is applied before result limiting.
     * Blank or {@code null} queries short-circuit without repository or Media work.
     *
     * @param query raw search query
     * @param limit requested maximum results (values {@code <= 0} default to {@link #DEFAULT_SEARCH_LIMIT};
     *              values above {@link #MAX_SEARCH_LIMIT} are clamped to {@link #MAX_SEARCH_LIMIT})
     * @return bounded, deduplicated, deterministically ranked search results
     */
    WikiCharacterSearchResultDTO searchPublishedCharacters(String query, int limit);

    /**
     * Searches published Wiki character articles with the default limit ({@link #DEFAULT_SEARCH_LIMIT}).
     */
    default WikiCharacterSearchResultDTO searchPublishedCharacters(String query) {
        return searchPublishedCharacters(query, DEFAULT_SEARCH_LIMIT);
    }

    /**
     * Batch-resolves lightweight public summaries for stable Wiki character UUIDs.
     *
     * <p>Input and batch semantics:
     * <ul>
     *   <li>{@code null}, empty, or all-{@code null} collections return an empty map without repository or Media calls.</li>
     *   <li>{@code null} elements are ignored; duplicate UUIDs are deduplicated preserving first-seen order.</li>
     *   <li>Exceeding {@link #MAX_BATCH_IDS} distinct non-null IDs throws {@link IllegalArgumentException}
     *       (never silently truncates; callers with larger collections must explicitly chunk).</li>
     *   <li>Missing, {@code DRAFT}, {@code ARCHIVED}, and non-{@code CHARACTER} IDs are omitted.</li>
     * </ul>
     *
     * @param articleIds stable Wiki article UUIDs to resolve
     * @return unmodifiable map keyed by eligible character UUID
     */
    Map<UUID, WikiPublicCharacterSummaryDTO> findPublishedCharactersByIds(Collection<UUID> articleIds);
}
