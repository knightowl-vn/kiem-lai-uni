package com.universe.wiki.application.article.query.character;

import java.util.UUID;

/**
 * Minimal internal read model for Admin stale-reference diagnostics.
 */
public record WikiCharacterDiagnosticRecord(
        UUID id,
        String title,
        String articleType,
        String status
) {
}
