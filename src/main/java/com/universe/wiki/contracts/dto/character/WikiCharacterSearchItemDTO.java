package com.universe.wiki.contracts.dto.character;

import java.util.Objects;

/**
 * Single hit returned by published Wiki character search.
 *
 * <p>Keeps search-specific metadata ({@code matchedAlias}) separated from the core
 * {@link WikiPublicCharacterSummaryDTO}.
 */
public record WikiCharacterSearchItemDTO(
        WikiPublicCharacterSummaryDTO character,
        String matchedAlias
) {
    public WikiCharacterSearchItemDTO {
        Objects.requireNonNull(character, "Thông tin nhân vật Wiki không được để trống.");
    }
}
