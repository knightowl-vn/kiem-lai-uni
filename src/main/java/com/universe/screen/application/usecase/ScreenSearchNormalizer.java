package com.universe.screen.application.usecase;

import java.text.Normalizer;
import java.util.Locale;

/**
 * Vietnamese & Unicode-safe query normalizer for public Screen catalog title search.
 * Mirrors WikiSearchNormalizer conventions (NFC clean, 200-char cap, Đ/đ + diacritic folding, LIKE escaping).
 */
public final class ScreenSearchNormalizer {

    public static final int MAX_QUERY_LENGTH = 200;

    private ScreenSearchNormalizer() {
    }

    public static String cleanQuery(String query) {
        if (query == null || query.isBlank()) {
            return "";
        }
        String trimmed = query.trim().replaceAll("\\s+", " ");
        String nfc = Normalizer.normalize(trimmed, Normalizer.Form.NFC);
        if (nfc.length() > MAX_QUERY_LENGTH) {
            nfc = nfc.substring(0, MAX_QUERY_LENGTH).trim();
        }
        return nfc;
    }

    public static String fold(String input) {
        if (input == null || input.isBlank()) {
            return "";
        }
        String cleaned = cleanQuery(input);
        if (cleaned.isEmpty()) {
            return "";
        }
        String dFolded = cleaned.replace('Đ', 'd').replace('đ', 'd');
        String nfd = Normalizer.normalize(dFolded, Normalizer.Form.NFD);
        String stripped = nfd.replaceAll("\\p{M}", "");
        return stripped.toLowerCase(Locale.ROOT).trim().replaceAll("\\s+", " ");
    }

    public static String escapeLike(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        return input
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }
}
