package com.universe.screen.entry.web;

import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Presentation view model for a single eligible public Wiki character card rendered on
 * public Screen SSR pages.
 */
public record PublicScreenCharacterView(
        UUID wikiArticleId,
        String title,
        String canonicalUrl,
        String primaryCoverImageUrl,
        String fallbackCoverImageUrl,
        String coverObjectPosition,
        String initials
) {

    public PublicScreenCharacterView {
        Objects.requireNonNull(wikiArticleId, "wikiArticleId cannot be null.");
        Objects.requireNonNull(title, "title cannot be null.");
        Objects.requireNonNull(canonicalUrl, "canonicalUrl cannot be null.");
        coverObjectPosition = (coverObjectPosition != null && !coverObjectPosition.isBlank())
                ? coverObjectPosition
                : "50% 50%";
        initials = (initials != null && !initials.isBlank()) ? initials : "?";
    }

    public static PublicScreenCharacterView fromDTO(ScreenPublicWikiCharacterSummaryDTO dto) {
        Objects.requireNonNull(dto, "ScreenPublicWikiCharacterSummaryDTO cannot be null.");

        String displayUrl = normalizeBlankToNull(dto.displayCoverImageUrl());
        String fallbackUrl = normalizeBlankToNull(dto.fallbackCoverImageUrl());
        String primaryUrl = displayUrl != null ? displayUrl : fallbackUrl;
        String distinctFallbackUrl = (displayUrl != null && fallbackUrl != null && !displayUrl.equals(fallbackUrl))
                ? fallbackUrl
                : null;

        return new PublicScreenCharacterView(
                dto.wikiArticleId(),
                dto.title(),
                dto.canonicalUrl(),
                primaryUrl,
                distinctFallbackUrl,
                dto.coverObjectPosition(),
                extractInitials(dto.title())
        );
    }

    public boolean hasCoverImage() {
        return primaryCoverImageUrl != null && !primaryCoverImageUrl.isBlank();
    }

    public boolean hasDistinctFallbackCoverImage() {
        return fallbackCoverImageUrl != null && !fallbackCoverImageUrl.isBlank();
    }

    private static String normalizeBlankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    static String extractInitials(String title) {
        if (title == null || title.isBlank()) {
            return "?";
        }
        String[] words = title.trim().split("\\s+");
        if (words.length == 1) {
            String single = words[0];
            int end = Math.min(2, single.length());
            return single.substring(0, end).toUpperCase(Locale.ROOT);
        }
        String first = words[0];
        String last = words[words.length - 1];
        return (first.substring(0, 1) + last.substring(0, 1)).toUpperCase(Locale.ROOT);
    }
}
