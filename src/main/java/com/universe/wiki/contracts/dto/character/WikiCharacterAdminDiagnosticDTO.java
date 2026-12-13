package com.universe.wiki.contracts.dto.character;

import java.util.Objects;
import java.util.UUID;

/**
 * Minimal Admin-only diagnostic snapshot for an existing Wiki character reference.
 *
 * <p>Intentionally excludes article body content, summary, slug, revision history,
 * audit actor identifiers, and private Media delivery URLs.
 */
public record WikiCharacterAdminDiagnosticDTO(
        UUID articleId,
        WikiCharacterDiagnosticState state,
        String title,
        String articleType,
        String status
) {
    public WikiCharacterAdminDiagnosticDTO {
        Objects.requireNonNull(articleId, "ID bài viết Wiki không được để trống.");
        Objects.requireNonNull(state, "Trạng thái chẩn đoán nhân vật Wiki không được để trống.");
    }

    public boolean isEligible() {
        return state == WikiCharacterDiagnosticState.ELIGIBLE;
    }
}
