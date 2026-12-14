package com.universe.screen.application.dto;

import java.util.Objects;
import java.util.UUID;

/**
 * Screen-owned Admin diagnostic snapshot for an existing Wiki character reference.
 */
public record ScreenWikiCharacterAdminDiagnosticDTO(
        UUID wikiArticleId,
        ScreenWikiCharacterDiagnosticState state,
        String title,
        String articleType,
        String status
) {
    public ScreenWikiCharacterAdminDiagnosticDTO {
        Objects.requireNonNull(wikiArticleId, "ID bài viết Wiki không được để trống.");
        Objects.requireNonNull(state, "Trạng thái chẩn đoán nhân vật Wiki không được để trống.");
    }

    public boolean isEligible() {
        return state == ScreenWikiCharacterDiagnosticState.ELIGIBLE;
    }
}
