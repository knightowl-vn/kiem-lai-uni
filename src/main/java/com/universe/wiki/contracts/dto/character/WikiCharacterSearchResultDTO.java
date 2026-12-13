package com.universe.wiki.contracts.dto.character;

import java.util.List;

/**
 * Bounded result container for published Wiki character search.
 */
public record WikiCharacterSearchResultDTO(
        String query,
        List<WikiCharacterSearchItemDTO> items
) {
    public WikiCharacterSearchResultDTO {
        query = query != null ? query : "";
        items = items != null ? List.copyOf(items) : List.of();
    }
}
