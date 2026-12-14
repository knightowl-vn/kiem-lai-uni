package com.universe.wiki.infrastructure.persistence.article;

/**
 * Minimal Spring Data projection for Admin stale-reference character diagnostics.
 *
 * <p>Selects only {@code id}, {@code title}, {@code articleType}, and {@code status}.
 */
public interface WikiCharacterDiagnosticProjection {

    String getId();

    String getTitle();

    String getArticleType();

    String getStatus();
}
