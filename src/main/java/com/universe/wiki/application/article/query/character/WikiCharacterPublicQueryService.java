package com.universe.wiki.application.article.query.character;

import com.universe.media.contracts.support.MediaDeliveryUrlSupport;
import com.universe.wiki.application.article.query.search.WikiSearchNormalizer;
import com.universe.wiki.application.ports.WikiArticleQueryPort;
import com.universe.wiki.application.ports.WikiPublicCoverImageDeliveryPort;
import com.universe.wiki.contracts.dto.character.WikiCharacterSearchItemDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterSearchResultDTO;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;
import com.universe.wiki.contracts.path.ArticleTypePathMapper;
import com.universe.wiki.domain.article.ArticleStatus;
import com.universe.wiki.domain.article.ArticleType;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Public published-only Wiki character query service implementing {@link WikiCharacterPublicContract}.
 *
 * <p>Enforces {@code ArticleType.CHARACTER && ArticleStatus.PUBLISHED} at both the persistence
 * query layer (before result limiting) and defensive service mapping layer. Resolves approved
 * public portrait URLs in a single batched Media call only when eligible cover assets exist.
 */
@Service
public class WikiCharacterPublicQueryService implements WikiCharacterPublicContract {

    public static final int COVER_TARGET_WIDTH = 300;

    private static final Comparator<SearchCandidate> DETERMINISTIC_SEARCH_COMPARATOR = Comparator
            .comparingInt(SearchCandidate::rank)
            .thenComparing(c -> c.id().toString());

    private final WikiArticleQueryPort wikiArticleQueryPort;
    private final ArticleTypePathMapper articleTypePathMapper;
    private final WikiPublicCoverImageDeliveryPort wikiPublicCoverImageDeliveryPort;

    public WikiCharacterPublicQueryService(
            WikiArticleQueryPort wikiArticleQueryPort,
            ArticleTypePathMapper articleTypePathMapper,
            WikiPublicCoverImageDeliveryPort wikiPublicCoverImageDeliveryPort
    ) {
        this.wikiArticleQueryPort = Objects.requireNonNull(
                wikiArticleQueryPort,
                "WikiArticleQueryPort không được để trống."
        );
        this.articleTypePathMapper = Objects.requireNonNull(
                articleTypePathMapper,
                "ArticleTypePathMapper không được để trống."
        );
        this.wikiPublicCoverImageDeliveryPort = Objects.requireNonNull(
                wikiPublicCoverImageDeliveryPort,
                "WikiPublicCoverImageDeliveryPort không được để trống."
        );
    }

    @Override
    @Transactional(readOnly = true)
    public WikiCharacterSearchResultDTO searchPublishedCharacters(String query, int limit) {
        if (query == null || query.isBlank()) {
            return new WikiCharacterSearchResultDTO("", List.of());
        }

        String cleanedQuery = WikiSearchNormalizer.cleanQuery(query);
        if (cleanedQuery.isEmpty()) {
            return new WikiCharacterSearchResultDTO("", List.of());
        }

        String foldedQuery = WikiSearchNormalizer.fold(cleanedQuery);
        if (foldedQuery.isEmpty()) {
            return new WikiCharacterSearchResultDTO(cleanedQuery, List.of());
        }

        int boundedLimit = boundSearchLimit(limit);
        String escapedFoldedQuery = WikiSearchNormalizer.escapeLike(foldedQuery);

        List<WikiCharacterSummaryRecord> titleCandidates =
                wikiArticleQueryPort.findPublishedCharacterTitleSearchCandidates(
                        foldedQuery,
                        escapedFoldedQuery,
                        boundedLimit
                );

        List<WikiCharacterAliasCandidateRecord> aliasCandidates =
                wikiArticleQueryPort.findPublishedCharacterAliasSearchCandidates(
                        foldedQuery,
                        escapedFoldedQuery,
                        boundedLimit
                );

        Map<UUID, SearchCandidate> deduplicated = new HashMap<>();

        if (titleCandidates != null) {
            for (WikiCharacterSummaryRecord item : titleCandidates) {
                if (!isEligiblePublishedCharacter(item)) {
                    continue;
                }
                String foldedTitle = WikiSearchNormalizer.fold(item.title());
                int rank = resolveTitleRank(foldedTitle, foldedQuery);
                if (rank < 0) {
                    continue;
                }
                SearchCandidate candidate = new SearchCandidate(
                        item.id(),
                        item.title(),
                        item.slug(),
                        rank,
                        null,
                        item.coverMediaAssetId(),
                        item.coverPositionX(),
                        item.coverPositionY()
                );
                deduplicated.merge(item.id(), candidate, this::mergeSearchCandidates);
            }
        }

        if (aliasCandidates != null) {
            for (WikiCharacterAliasCandidateRecord aliasItem : aliasCandidates) {
                if (!isEligiblePublishedCharacter(aliasItem)) {
                    continue;
                }
                String foldedAlias = WikiSearchNormalizer.fold(aliasItem.alias());
                int rank = resolveAliasRank(foldedAlias, foldedQuery);
                if (rank < 0) {
                    continue;
                }
                SearchCandidate candidate = new SearchCandidate(
                        aliasItem.articleId(),
                        aliasItem.title(),
                        aliasItem.slug(),
                        rank,
                        aliasItem.alias(),
                        aliasItem.coverMediaAssetId(),
                        aliasItem.coverPositionX(),
                        aliasItem.coverPositionY()
                );
                deduplicated.merge(aliasItem.articleId(), candidate, this::mergeSearchCandidates);
            }
        }

        List<SearchCandidate> ranked = deduplicated.values().stream()
                .sorted(DETERMINISTIC_SEARCH_COMPARATOR)
                .limit(boundedLimit)
                .toList();

        if (ranked.isEmpty()) {
            return new WikiCharacterSearchResultDTO(cleanedQuery, List.of());
        }

        Set<UUID> coverAssetIds = new LinkedHashSet<>();
        for (SearchCandidate candidate : ranked) {
            if (candidate.coverMediaAssetId() != null) {
                coverAssetIds.add(candidate.coverMediaAssetId());
            }
        }

        Map<UUID, String> directCoverUrls = resolveDirectCoverUrls(coverAssetIds);
        String characterTypePath = articleTypePathMapper.toPath(ArticleType.CHARACTER);

        List<WikiCharacterSearchItemDTO> items = ranked.stream()
                .map(candidate -> new WikiCharacterSearchItemDTO(
                        buildSummary(
                                candidate.id(),
                                candidate.title(),
                                candidate.slug(),
                                candidate.coverMediaAssetId(),
                                candidate.coverPositionX(),
                                candidate.coverPositionY(),
                                characterTypePath,
                                directCoverUrls
                        ),
                        candidate.matchedAlias()
                ))
                .toList();

        return new WikiCharacterSearchResultDTO(cleanedQuery, items);
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, WikiPublicCharacterSummaryDTO> findPublishedCharactersByIds(Collection<UUID> articleIds) {
        Set<UUID> distinctIds = WikiCharacterBatchIdNormalizer.normalize(articleIds, MAX_BATCH_IDS);
        if (distinctIds.isEmpty()) {
            return Map.of();
        }

        List<WikiCharacterSummaryRecord> rows = wikiArticleQueryPort.findPublishedCharacterSummariesByIds(distinctIds);
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }

        Map<UUID, WikiCharacterSummaryRecord> eligibleById = new HashMap<>();
        for (WikiCharacterSummaryRecord row : rows) {
            if (isEligiblePublishedCharacter(row) && distinctIds.contains(row.id())) {
                eligibleById.putIfAbsent(row.id(), row);
            }
        }

        if (eligibleById.isEmpty()) {
            return Map.of();
        }

        Set<UUID> coverAssetIds = new LinkedHashSet<>();
        for (UUID requestedId : distinctIds) {
            WikiCharacterSummaryRecord row = eligibleById.get(requestedId);
            if (row != null && row.coverMediaAssetId() != null) {
                coverAssetIds.add(row.coverMediaAssetId());
            }
        }

        Map<UUID, String> directCoverUrls = resolveDirectCoverUrls(coverAssetIds);
        String characterTypePath = articleTypePathMapper.toPath(ArticleType.CHARACTER);

        Map<UUID, WikiPublicCharacterSummaryDTO> result = new LinkedHashMap<>();
        for (UUID requestedId : distinctIds) {
            WikiCharacterSummaryRecord row = eligibleById.get(requestedId);
            if (row != null) {
                result.put(
                        requestedId,
                        buildSummary(
                                row.id(),
                                row.title(),
                                row.slug(),
                                row.coverMediaAssetId(),
                                row.coverPositionX(),
                                row.coverPositionY(),
                                characterTypePath,
                                directCoverUrls
                        )
                );
            }
        }

        return Collections.unmodifiableMap(result);
    }

    private Map<UUID, String> resolveDirectCoverUrls(Set<UUID> coverAssetIds) {
        if (coverAssetIds.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<UUID, String> resolved = wikiPublicCoverImageDeliveryPort.resolvePublicCoverUrls(
                coverAssetIds,
                COVER_TARGET_WIDTH,
                true
        );
        return resolved != null ? resolved : Collections.emptyMap();
    }

    private WikiPublicCharacterSummaryDTO buildSummary(
            UUID id,
            String title,
            String slug,
            UUID coverMediaAssetId,
            int coverPositionX,
            int coverPositionY,
            String characterTypePath,
            Map<UUID, String> directCoverUrls
    ) {
        String canonicalUrl = "/wiki/" + characterTypePath + "/" + slug;
        String fallbackCoverUrl = coverMediaAssetId != null
                ? MediaDeliveryUrlSupport.contentUrl(coverMediaAssetId)
                : null;
        String directCoverUrl = coverMediaAssetId != null
                ? directCoverUrls.get(coverMediaAssetId)
                : null;
        String displayCoverUrl = (directCoverUrl != null && !directCoverUrl.isBlank())
                ? directCoverUrl
                : fallbackCoverUrl;

        return new WikiPublicCharacterSummaryDTO(
                id,
                title,
                canonicalUrl,
                coverMediaAssetId,
                displayCoverUrl,
                fallbackCoverUrl,
                coverPositionX,
                coverPositionY
        );
    }

    private boolean isEligiblePublishedCharacter(WikiCharacterSummaryRecord row) {
        return row != null
                && row.id() != null
                && row.title() != null
                && row.slug() != null
                && ArticleType.CHARACTER.name().equals(row.articleType())
                && ArticleStatus.PUBLISHED.name().equals(row.status());
    }

    private boolean isEligiblePublishedCharacter(WikiCharacterAliasCandidateRecord row) {
        return row != null
                && row.articleId() != null
                && row.title() != null
                && row.slug() != null
                && row.alias() != null
                && ArticleType.CHARACTER.name().equals(row.articleType())
                && ArticleStatus.PUBLISHED.name().equals(row.status());
    }

    private int resolveTitleRank(String foldedTitle, String foldedQuery) {
        if (foldedTitle.equals(foldedQuery)) {
            return 1;
        }
        if (foldedTitle.startsWith(foldedQuery)) {
            return 3;
        }
        if (foldedTitle.contains(foldedQuery)) {
            return 5;
        }
        return -1;
    }

    private int resolveAliasRank(String foldedAlias, String foldedQuery) {
        if (foldedAlias.equals(foldedQuery)) {
            return 2;
        }
        if (foldedAlias.startsWith(foldedQuery)) {
            return 4;
        }
        if (foldedAlias.contains(foldedQuery)) {
            return 6;
        }
        return -1;
    }

    private SearchCandidate mergeSearchCandidates(SearchCandidate existing, SearchCandidate replacement) {
        if (replacement.rank() < existing.rank()) {
            return replacement;
        }
        if (existing.rank() < replacement.rank()) {
            return existing;
        }
        if (existing.matchedAlias() != null && replacement.matchedAlias() != null) {
            return existing.matchedAlias().compareTo(replacement.matchedAlias()) <= 0 ? existing : replacement;
        }
        return existing;
    }

    private int boundSearchLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_SEARCH_LIMIT;
        }
        return Math.min(limit, MAX_SEARCH_LIMIT);
    }

    private record SearchCandidate(
            UUID id,
            String title,
            String slug,
            int rank,
            String matchedAlias,
            UUID coverMediaAssetId,
            int coverPositionX,
            int coverPositionY
    ) {
    }
}
