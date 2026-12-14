package com.universe.wiki.infrastructure.persistence.article;

import com.universe.wiki.application.ports.WikiArticleQueryPort;
import com.universe.wiki.contracts.dto.WikiArticleDTO;
import com.universe.wiki.contracts.dto.WikiArticleEligibilitySnapshot;
import com.universe.wiki.contracts.dto.WikiArticleListItemDTO;
import com.universe.wiki.contracts.dto.WikiArticlePageDTO;
import com.universe.wiki.application.article.query.character.WikiCharacterAliasCandidateRecord;
import com.universe.wiki.application.article.query.character.WikiCharacterDiagnosticRecord;
import com.universe.wiki.application.article.query.character.WikiCharacterSummaryRecord;
import com.universe.wiki.application.article.query.search.WikiArticleAliasSearchMatchDTO;
import com.universe.wiki.contracts.dto.PublishedWikiArticleDTO;
import com.universe.wiki.contracts.dto.PublishedWikiArticleListItemDTO;
import com.universe.wiki.contracts.dto.PublishedWikiArticlePageDTO;
import com.universe.wiki.domain.article.Slug;
import com.universe.wiki.domain.article.ArticleStatus;
import com.universe.wiki.domain.article.ArticleType;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Component
public class WikiArticleQueryAdapter
        implements WikiArticleQueryPort {

    private final SpringDataWikiArticleJpaRepository repository;
    private final SpringDataWikiArticleAliasJpaRepository aliasRepository;

    @Autowired
    public WikiArticleQueryAdapter(
            SpringDataWikiArticleJpaRepository repository,
            SpringDataWikiArticleAliasJpaRepository aliasRepository
    ) {
        this.repository = Objects.requireNonNull(
                repository,
                "SpringDataWikiArticleJpaRepository không được để trống."
        );
        this.aliasRepository = Objects.requireNonNull(
                aliasRepository,
                "SpringDataWikiArticleAliasJpaRepository không được để trống."
        );
    }

    @Override
    public Optional<WikiArticleEligibilitySnapshot> findEligibilityById(
            UUID articleId
    ) {
        if (articleId == null) {
            return Optional.empty();
        }

        return repository
                .findEligibilityById(articleId.toString())
                .map(p -> new WikiArticleEligibilitySnapshot(
                        UUID.fromString(p.getId()),
                        p.getArticleType(),
                        p.getStatus()
                ));
    }

    @Override
    public Optional<WikiArticleDTO> findDetailById(
            UUID articleId
    ) {
        if (articleId == null) {
            return Optional.empty();
        }

        return repository
                .findById(
                        articleId.toString()
                )
                .map(this::toDTO);
    }

    @Override
    public Optional<PublishedWikiArticleDTO> findPublishedById(
            UUID articleId
    ) {
        if (articleId == null) {
            return Optional.empty();
        }

        return repository
                .findByIdAndStatus(
                        articleId.toString(),
                        ArticleStatus.PUBLISHED.name()
                )
                .map(this::toPublishedDTO);
    }

    @Override
    public boolean isPublished(UUID articleId) {
        if (articleId == null) {
            return false;
        }

        return repository.existsByIdAndStatus(
                articleId.toString(),
                ArticleStatus.PUBLISHED.name()
        );
    }
    @Override
    public Optional<PublishedWikiArticleDTO>
            findPublishedByArticleTypeAndSlug(
                    ArticleType articleType,
                    Slug slug
            ) {

        if (articleType == null
                || slug == null) {

            return Optional.empty();
        }

        return repository
                .findByArticleTypeAndSlugAndStatus(
                        articleType.name(),
                        slug.value(),
                        ArticleStatus.PUBLISHED.name()
                )
                .map(this::toPublishedDTO);
    }

    @Override
    public PublishedWikiArticlePageDTO findPublishedPage(
            String keyword,
            ArticleType articleType,
            int page,
            int size
    ) {
        Pageable pageable =
                PageRequest.of(
                        page,
                        size,
                        Sort.by(
                                Sort.Direction.DESC,
                                "updatedAt"
                        ).and(
                                Sort.by(
                                        Sort.Direction.DESC,
                                        "publishedAt"
                                )
                        )
                );

        String articleTypeValue =
                articleType == null
                        ? null
                        : articleType.name();

        Page<WikiArticleJpaEntity> entityPage =
                repository.findPublishedPage(
                        keyword,
                        articleTypeValue,
                        ArticleStatus.PUBLISHED.name(),
                        pageable
                );

        List<PublishedWikiArticleListItemDTO> items =
                entityPage
                        .getContent()
                        .stream()
                        .map(this::toPublishedListItemDTO)
                        .toList();

        return new PublishedWikiArticlePageDTO(
                items,
                entityPage.getNumber(),
                entityPage.getSize(),
                entityPage.getTotalElements(),
                entityPage.getTotalPages(),
                entityPage.isFirst(),
                entityPage.isLast()
        );
    }

    @Override
    public WikiArticlePageDTO findPage(
            String keyword,
            ArticleType articleType,
            ArticleStatus status,
            int page,
            int size
    ) {
        Pageable pageable =
                PageRequest.of(
                        page,
                        size,
                        Sort.by(
                                Sort.Direction.DESC,
                                "updatedAt"
                        ).and(
                                Sort.by(
                                        Sort.Direction.DESC,
                                        "createdAt"
                                )
                        )
                );

        String articleTypeValue =
                articleType == null
                        ? null
                        : articleType.name();

        String statusValue =
                status == null
                        ? null
                        : status.name();

        Page<WikiArticleJpaEntity> entityPage =
                repository.findPage(
                        keyword,
                        articleTypeValue,
                        statusValue,
                        pageable
                );

        List<WikiArticleListItemDTO> items =
                entityPage
                        .getContent()
                        .stream()
                        .map(this::toListItemDTO)
                        .toList();

        return new WikiArticlePageDTO(
                items,
                entityPage.getNumber(),
                entityPage.getSize(),
                entityPage.getTotalElements(),
                entityPage.getTotalPages(),
                entityPage.isFirst(),
                entityPage.isLast()
        );
    }

    @Override
    public List<PublishedWikiArticleListItemDTO> findPublishedContextualMatches(
            String query,
            int maxResults
    ) {
        if (query == null || query.isBlank() || maxResults <= 0) {
            return List.of();
        }

        String rawQuery = query.trim();
        String escapedQuery = escapeLikeWildcards(rawQuery);

        Pageable pageable = PageRequest.of(0, maxResults);
        List<WikiArticleJpaEntity> entities = repository.findPublishedContextualMatches(
                rawQuery,
                escapedQuery,
                pageable
        );

        return entities.stream()
                .map(this::toPublishedListItemDTO)
                .toList();
    }

    @Override
    public List<PublishedWikiArticleListItemDTO> findPublishedArticlesByNormalizedAlias(
            String normalizedAlias,
            int maxResults
    ) {
        if (normalizedAlias == null || normalizedAlias.isBlank() || maxResults <= 0) {
            return List.of();
        }

        Pageable pageable = PageRequest.of(0, maxResults);
        List<WikiArticleJpaEntity> entities = repository.findPublishedArticlesByNormalizedAlias(
                normalizedAlias.trim(),
                pageable
        );

        return entities.stream()
                .map(this::toPublishedListItemDTO)
                .toList();
    }

    @Override
    public List<WikiArticleListItemDTO> findPublishedTitleSearchCandidates(
            String foldedQuery,
            String escapedFoldedQuery,
            int maxCandidates
    ) {
        if (escapedFoldedQuery == null || escapedFoldedQuery.isBlank() || maxCandidates <= 0) {
            return List.of();
        }

        String effectiveFoldedQuery = foldedQuery != null ? foldedQuery : "";
        Pageable pageable = PageRequest.of(0, maxCandidates);
        List<WikiArticleListItemProjection> projections =
                repository.findPublishedTitleSearchCandidates(effectiveFoldedQuery, escapedFoldedQuery, pageable);

        return projections.stream()
                .map(this::toListItemDTO)
                .toList();
    }

    @Override
    public List<WikiArticleAliasSearchMatchDTO> findPublishedAliasSearchCandidates(
            String foldedQuery,
            String escapedFoldedQuery,
            int maxCandidates
    ) {
        if (escapedFoldedQuery == null || escapedFoldedQuery.isBlank() || maxCandidates <= 0) {
            return List.of();
        }

        String effectiveFoldedQuery = foldedQuery != null ? foldedQuery : "";
        Pageable pageable = PageRequest.of(0, maxCandidates);
        List<WikiArticleAliasSearchMatchProjection> projections =
                aliasRepository.findPublishedAliasSearchCandidates(effectiveFoldedQuery, escapedFoldedQuery, pageable);

        return projections.stream()
                .map(p -> new WikiArticleAliasSearchMatchDTO(
                        UUID.fromString(p.getArticleId()),
                        p.getTitle(),
                        p.getSlug(),
                        ArticleType.valueOf(p.getArticleType()),
                        p.getAlias(),
                        p.getSummary(),
                        p.getUpdatedAt(),
                        toNullableUuid(p.getCoverMediaAssetId()),
                        p.getCoverPositionX() != null ? p.getCoverPositionX() : 50,
                        p.getCoverPositionY() != null ? p.getCoverPositionY() : 50
                ))
                .toList();
    }

    @Override
    public List<WikiCharacterSummaryRecord> findPublishedCharacterTitleSearchCandidates(
            String foldedQuery,
            String escapedFoldedQuery,
            int maxCandidates
    ) {
        if (escapedFoldedQuery == null || escapedFoldedQuery.isBlank() || maxCandidates <= 0) {
            return List.of();
        }

        String effectiveFoldedQuery = foldedQuery != null ? foldedQuery : "";
        Pageable pageable = PageRequest.of(0, maxCandidates);
        List<WikiCharacterSummaryProjection> projections =
                repository.findPublishedCharacterTitleSearchCandidates(
                        effectiveFoldedQuery,
                        escapedFoldedQuery,
                        pageable
                );

        return projections.stream()
                .map(this::toCharacterSummaryRecord)
                .toList();
    }

    @Override
    public List<WikiCharacterAliasCandidateRecord> findPublishedCharacterAliasSearchCandidates(
            String foldedQuery,
            String escapedFoldedQuery,
            int maxCandidates
    ) {
        if (escapedFoldedQuery == null || escapedFoldedQuery.isBlank() || maxCandidates <= 0) {
            return List.of();
        }

        String effectiveFoldedQuery = foldedQuery != null ? foldedQuery : "";
        Pageable pageable = PageRequest.of(0, maxCandidates);
        List<WikiCharacterAliasSearchMatchProjection> projections =
                aliasRepository.findPublishedCharacterAliasSearchCandidates(
                        effectiveFoldedQuery,
                        escapedFoldedQuery,
                        pageable
                );

        return projections.stream()
                .map(p -> new WikiCharacterAliasCandidateRecord(
                        UUID.fromString(p.getArticleId()),
                        p.getTitle(),
                        p.getSlug(),
                        p.getArticleType(),
                        p.getStatus(),
                        p.getAlias(),
                        toNullableUuid(p.getCoverMediaAssetId()),
                        p.getCoverPositionX() != null ? p.getCoverPositionX() : 50,
                        p.getCoverPositionY() != null ? p.getCoverPositionY() : 50
                ))
                .toList();
    }

    @Override
    public List<WikiCharacterSummaryRecord> findPublishedCharacterSummariesByIds(Set<UUID> articleIds) {
        Set<String> idStrings = toNonNullIdStrings(articleIds);
        if (idStrings.isEmpty()) {
            return List.of();
        }

        return repository.findPublishedCharacterSummariesByIds(idStrings).stream()
                .map(this::toCharacterSummaryRecord)
                .toList();
    }

    @Override
    public Set<UUID> findPublishedCharacterIdsByIds(Set<UUID> articleIds) {
        Set<String> idStrings = toNonNullIdStrings(articleIds);
        if (idStrings.isEmpty()) {
            return Set.of();
        }

        return repository.findPublishedCharacterIdsByIds(idStrings).stream()
                .map(UUID::fromString)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    @Override
    public Map<UUID, WikiCharacterDiagnosticRecord> findCharacterDiagnosticsByIds(Set<UUID> articleIds) {
        Set<String> idStrings = toNonNullIdStrings(articleIds);
        if (idStrings.isEmpty()) {
            return Map.of();
        }

        return repository.findCharacterDiagnosticsByIds(idStrings).stream()
                .map(p -> new WikiCharacterDiagnosticRecord(
                        UUID.fromString(p.getId()),
                        p.getTitle(),
                        p.getArticleType(),
                        p.getStatus()
                ))
                .collect(Collectors.toMap(
                        WikiCharacterDiagnosticRecord::id,
                        record -> record,
                        (existing, replacement) -> existing,
                        LinkedHashMap::new
                ));
    }

    private Set<String> toNonNullIdStrings(Set<UUID> articleIds) {
        if (articleIds == null || articleIds.isEmpty()) {
            return Set.of();
        }
        return articleIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private WikiCharacterSummaryRecord toCharacterSummaryRecord(
            WikiCharacterSummaryProjection projection
    ) {
        return new WikiCharacterSummaryRecord(
                UUID.fromString(projection.getId()),
                projection.getTitle(),
                projection.getSlug(),
                projection.getArticleType(),
                projection.getStatus(),
                toNullableUuid(projection.getCoverMediaAssetId()),
                projection.getCoverPositionX() != null ? projection.getCoverPositionX() : 50,
                projection.getCoverPositionY() != null ? projection.getCoverPositionY() : 50
        );
    }

    private String escapeLikeWildcards(String input) {
        if (input == null) {
            return "";
        }
        return input
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }
    private PublishedWikiArticleDTO toPublishedDTO(
            WikiArticleJpaEntity entity
    ) {
        return new PublishedWikiArticleDTO(
                UUID.fromString(
                        entity.getId()
                ),
                entity.getTitle(),
                entity.getSlug(),
                entity.getArticleType(),
                entity.getSummary(),
                entity.getContent(),
                entity.getPublishedAt(),
                entity.getUpdatedAt(),
                toNullableUuid(
                        entity.getCoverMediaAssetId()
                ),
                Byte.toUnsignedInt(entity.getCoverPositionX()),
                Byte.toUnsignedInt(entity.getCoverPositionY()),
                entity.getContentVersion(),
                toNullableUuid(entity.getCreatedBy()),
                toNullableUuid(entity.getUpdatedBy())
        );
    }
    private PublishedWikiArticleListItemDTO
    toPublishedListItemDTO(
            WikiArticleJpaEntity entity
    ) {

        return new PublishedWikiArticleListItemDTO(
                UUID.fromString(
                        entity.getId()
                ),
                entity.getTitle(),
                entity.getSlug(),
                entity.getArticleType(),
                entity.getSummary(),
                entity.getPublishedAt(),
                entity.getUpdatedAt(),
                toNullableUuid(
                        entity.getCoverMediaAssetId()
                ),
                Byte.toUnsignedInt(entity.getCoverPositionX()),
                Byte.toUnsignedInt(entity.getCoverPositionY())
        );
    }

    private WikiArticleDTO toDTO(
            WikiArticleJpaEntity entity
    ) {
        return new WikiArticleDTO(
                UUID.fromString(
                        entity.getId()
                ),
                entity.getTitle(),
                entity.getSlug(),
                entity.getArticleType(),
                entity.getSummary(),
                entity.getContent(),
                entity.getStatus(),
                UUID.fromString(
                        entity.getCreatedBy()
                ),
                toNullableUuid(
                        entity.getUpdatedBy()
                ),
                toNullableUuid(
                        entity.getPublishedBy()
                ),
                toNullableUuid(
                        entity.getArchivedBy()
                ),
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                entity.getPublishedAt(),
                entity.getArchivedAt(),
                entity.getAggregateVersion(),
                entity.getContentVersion(),
                toNullableUuid(
                        entity.getCoverMediaAssetId()
                ),
                Byte.toUnsignedInt(entity.getCoverPositionX()),
                Byte.toUnsignedInt(entity.getCoverPositionY())
        );
    }

    private WikiArticleListItemDTO toListItemDTO(
            WikiArticleJpaEntity entity
    ) {
        return new WikiArticleListItemDTO(
                UUID.fromString(
                        entity.getId()
                ),
                entity.getTitle(),
                entity.getSlug(),
                entity.getArticleType(),
                entity.getStatus(),
                entity.getSummary(),
                toNullableUuid(
                        entity.getUpdatedBy()
                ),
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                entity.getContentVersion(),
                toNullableUuid(
                        entity.getCoverMediaAssetId()
                ),
                Byte.toUnsignedInt(entity.getCoverPositionX()),
                Byte.toUnsignedInt(entity.getCoverPositionY())
        );
    }

    @Override
    public Map<UUID, WikiArticleListItemDTO> findListItemsByIds(Set<UUID> articleIds) {
        if (articleIds == null || articleIds.isEmpty()) {
            return Map.of();
        }

        Set<String> idStrings = articleIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .collect(Collectors.toSet());

        if (idStrings.isEmpty()) {
            return Map.of();
        }

        return repository.findListItemsByIds(idStrings).stream()
                .map(this::toListItemDTO)
                .collect(Collectors.toMap(
                        WikiArticleListItemDTO::id,
                        dto -> dto,
                        (existing, replacement) -> existing,
                        LinkedHashMap::new
                ));
    }

    private WikiArticleListItemDTO toListItemDTO(
            WikiArticleListItemProjection projection
    ) {
        return new WikiArticleListItemDTO(
                UUID.fromString(
                        projection.getId()
                ),
                projection.getTitle(),
                projection.getSlug(),
                projection.getArticleType(),
                projection.getStatus(),
                projection.getSummary(),
                toNullableUuid(
                        projection.getUpdatedBy()
                ),
                projection.getCreatedAt(),
                projection.getUpdatedAt(),
                projection.getContentVersion(),
                toNullableUuid(
                        projection.getCoverMediaAssetId()
                ),
                projection.getCoverPositionX() != null ? projection.getCoverPositionX() : 50,
                projection.getCoverPositionY() != null ? projection.getCoverPositionY() : 50
        );
    }

    private UUID toNullableUuid(
            String value
    ) {
        if (value == null
                || value.isBlank()) {

            return null;
        }

        return UUID.fromString(value);
    }
}
