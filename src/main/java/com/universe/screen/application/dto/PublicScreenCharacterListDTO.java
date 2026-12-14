package com.universe.screen.application.dto;

import java.util.List;

/**
 * Pure Screen public application DTO representing resolved eligible Wiki character summaries
 * for a public Screen surface (Title Detail lazy characters tab or Watch page).
 *
 * <p>Explicitly separates a confirmed empty result ({@code unavailable == false, items.isEmpty()})
 * from an unavailable optional dependency ({@code unavailable == true, items.isEmpty()}) without
 * exposing any Admin diagnostics, concurrency revisions, or private Wiki metadata.
 */
public record PublicScreenCharacterListDTO(
        List<ScreenPublicWikiCharacterSummaryDTO> items,
        boolean unavailable
) {
    public PublicScreenCharacterListDTO {
        items = items != null ? List.copyOf(items) : List.of();
    }

    public static PublicScreenCharacterListDTO available(List<ScreenPublicWikiCharacterSummaryDTO> items) {
        return new PublicScreenCharacterListDTO(items, false);
    }

    public static PublicScreenCharacterListDTO empty() {
        return new PublicScreenCharacterListDTO(List.of(), false);
    }

    public static PublicScreenCharacterListDTO unavailableList() {
        return new PublicScreenCharacterListDTO(List.of(), true);
    }

    public boolean hasCharacters() {
        return !unavailable && !items.isEmpty();
    }

    public boolean isEmptyAvailable() {
        return !unavailable && items.isEmpty();
    }
}
