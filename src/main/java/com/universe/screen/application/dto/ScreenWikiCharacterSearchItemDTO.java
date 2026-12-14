package com.universe.screen.application.dto;

import java.util.Objects;

/**
 * Screen-owned search hit for a published Wiki character article.
 */
public record ScreenWikiCharacterSearchItemDTO(
        ScreenPublicWikiCharacterSummaryDTO character,
        String matchedAlias
) {
    public ScreenWikiCharacterSearchItemDTO {
        Objects.requireNonNull(character, "Thông tin nhân vật Wiki không được để trống.");
    }
}
