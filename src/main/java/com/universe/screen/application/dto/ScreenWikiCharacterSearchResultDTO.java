package com.universe.screen.application.dto;

import java.util.List;

/**
 * Screen-owned bounded result container for published Wiki character search.
 */
public record ScreenWikiCharacterSearchResultDTO(
        String query,
        List<ScreenWikiCharacterSearchItemDTO> items
) {
    public ScreenWikiCharacterSearchResultDTO {
        query = query != null ? query : "";
        items = items != null ? List.copyOf(items) : List.of();
    }
}
