package com.universe.wiki.infrastructure.persistence.article;

/**
 * Lightweight Spring Data projection for published Wiki character search and batch public summaries.
 *
 * <p>Excludes article body {@code content}, {@code summary}, and audit/version columns.
 */
public interface WikiCharacterSummaryProjection {

    String getId();

    String getTitle();

    String getSlug();

    String getArticleType();

    String getStatus();

    String getCoverMediaAssetId();

    Integer getCoverPositionX();

    Integer getCoverPositionY();
}
