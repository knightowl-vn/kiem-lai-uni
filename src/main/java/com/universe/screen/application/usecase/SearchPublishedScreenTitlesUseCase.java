package com.universe.screen.application.usecase;

import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.contracts.dto.search.ScreenTitleSearchItemDTO;
import com.universe.screen.contracts.dto.search.ScreenTitleSearchResultDTO;
import com.universe.screen.contracts.interfaces.ScreenPublicSearchContract;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenTitle;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Public navigational search over PUBLISHED {@link ScreenTitle} records.
 *
 * <p>Privacy &amp; Performance invariants:
 * <ul>
 *     <li>Searches ONLY {@link ScreenPublicationStatus#PUBLISHED} titles ({@code title} and {@code originalTitle}).</li>
 *     <li>Never searches DRAFT/ARCHIVED titles, entries, filenames, asset IDs, storage keys, subtitles, or comments.</li>
 *     <li>Single bounded repository query with zero N+1 follow-up lookups.</li>
 *     <li>Deterministic relevance ranking (exact title -> exact originalTitle -> prefix title -> prefix originalTitle
 *     -> contains title -> contains originalTitle) with stable tie-breaking ({@code publishedAt DESC}, {@code id ASC}).</li>
 * </ul>
 */
@Service
public class SearchPublishedScreenTitlesUseCase implements ScreenPublicSearchContract {

    private static final Comparator<RankedCandidate> DETERMINISTIC_COMPARATOR = Comparator
            .comparingInt(RankedCandidate::rank)
            .thenComparing(
                    c -> c.title().getPublishedAt(),
                    Comparator.nullsLast(Comparator.reverseOrder())
            )
            .thenComparing(c -> c.title().getId().toString());

    private final ScreenTitleRepositoryPort screenTitleRepositoryPort;

    public SearchPublishedScreenTitlesUseCase(ScreenTitleRepositoryPort screenTitleRepositoryPort) {
        this.screenTitleRepositoryPort = Objects.requireNonNull(
                screenTitleRepositoryPort,
                "ScreenTitleRepositoryPort cannot be null."
        );
    }

    @Override
    @Transactional(readOnly = true)
    public ScreenTitleSearchResultDTO searchPublishedTitles(String query, int limit) {
        if (query == null || query.isBlank()) {
            return ScreenTitleSearchResultDTO.empty();
        }
        String cleanedQuery = ScreenSearchNormalizer.cleanQuery(query);
        if (cleanedQuery.isEmpty()) {
            return ScreenTitleSearchResultDTO.empty();
        }
        String foldedQuery = ScreenSearchNormalizer.fold(cleanedQuery);
        if (foldedQuery.isEmpty()) {
            return new ScreenTitleSearchResultDTO(cleanedQuery, List.of());
        }

        int boundedLimit = boundLimit(limit);
        String escapedFoldedQuery = ScreenSearchNormalizer.escapeLike(foldedQuery);

        List<ScreenTitle> candidates = screenTitleRepositoryPort.findPublishedSearchCandidates(
                foldedQuery,
                escapedFoldedQuery,
                boundedLimit
        );
        if (candidates == null || candidates.isEmpty()) {
            return new ScreenTitleSearchResultDTO(cleanedQuery, List.of());
        }

        Map<UUID, RankedCandidate> deduplicated = new LinkedHashMap<>();
        for (ScreenTitle candidate : candidates) {
            if (candidate == null || candidate.getStatus() != ScreenPublicationStatus.PUBLISHED) {
                continue;
            }
            int rank = computeRelevanceRank(candidate, foldedQuery);
            if (rank <= 0) {
                continue;
            }
            deduplicated.merge(
                    candidate.getId(),
                    new RankedCandidate(candidate, rank),
                    (a, b) -> b.rank() < a.rank() ? b : a
            );
        }

        List<ScreenTitleSearchItemDTO> items = deduplicated.values().stream()
                .sorted(DETERMINISTIC_COMPARATOR)
                .limit(boundedLimit)
                .map(c -> toItemDTO(c.title()))
                .toList();

        return new ScreenTitleSearchResultDTO(cleanedQuery, items);
    }

    private static int computeRelevanceRank(ScreenTitle title, String foldedQuery) {
        String foldedTitle = ScreenSearchNormalizer.fold(title.getTitle());
        String foldedOriginal = title.getOriginalTitle() != null
                ? ScreenSearchNormalizer.fold(title.getOriginalTitle())
                : "";

        if (foldedTitle.equals(foldedQuery)) {
            return 1;
        }
        if (!foldedOriginal.isEmpty() && foldedOriginal.equals(foldedQuery)) {
            return 2;
        }
        if (foldedTitle.startsWith(foldedQuery)) {
            return 3;
        }
        if (!foldedOriginal.isEmpty() && foldedOriginal.startsWith(foldedQuery)) {
            return 4;
        }
        if (foldedTitle.contains(foldedQuery)) {
            return 5;
        }
        if (!foldedOriginal.isEmpty() && foldedOriginal.contains(foldedQuery)) {
            return 6;
        }
        return 0;
    }

    private static ScreenTitleSearchItemDTO toItemDTO(ScreenTitle title) {
        return new ScreenTitleSearchItemDTO(
                title.getId(),
                title.getTitle(),
                title.getOriginalTitle(),
                title.getSlug(),
                "/screen/" + title.getSlug(),
                title.getStructure().name(),
                title.getPresentation().name(),
                title.getReleaseYear(),
                title.getPosterMediaAssetId(),
                title.getPublishedAt()
        );
    }

    private static int boundLimit(int limit) {
        if (limit <= 0) {
            return ScreenPublicSearchContract.DEFAULT_LIMIT;
        }
        return Math.min(limit, ScreenPublicSearchContract.MAX_LIMIT);
    }

    private record RankedCandidate(ScreenTitle title, int rank) {
    }
}
