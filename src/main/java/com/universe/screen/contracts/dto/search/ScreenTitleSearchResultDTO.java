package com.universe.screen.contracts.dto.search;

import java.util.List;
import java.util.Objects;

/**
 * Grouped public search result returned by the Screen bounded context.
 */
public record ScreenTitleSearchResultDTO(
        String query,
        List<ScreenTitleSearchItemDTO> items
) {
    public ScreenTitleSearchResultDTO {
        Objects.requireNonNull(query, "query must not be null");
        items = items != null ? List.copyOf(items) : List.of();
    }

    public static ScreenTitleSearchResultDTO empty() {
        return new ScreenTitleSearchResultDTO("", List.of());
    }
}
