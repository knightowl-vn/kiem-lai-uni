package com.universe.wiki.infrastructure.persistence.article;

/**
 * Lightweight Spring Data projection for published Wiki character alias search candidates.
 *
 * <p>Excludes article body {@code content}, {@code summary}, and {@code updatedAt}.
 */
public interface WikiCharacterAliasSearchMatchProjection {

    String getArticleId();

    String getTitle();

    String getSlug();

    String getArticleType();

    String getStatus();

    String getAlias();

    String getCoverMediaAssetId();

    Integer getCoverPositionX();

    Integer getCoverPositionY();
}
