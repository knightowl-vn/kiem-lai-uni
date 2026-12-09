package com.universe.screen.domain;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure Screen-domain canonical rendition validator (zero Media imports).
 *
 * <p>Mirrors the exact 7-value canonical descending CSV set enforced by V107
 * {@code chk_screen_vid_repl_requested_renditions_v107}:
 * {@code 2160p}, {@code 1080p}, {@code 720p}, {@code 2160p,1080p}, {@code 2160p,720p},
 * {@code 1080p,720p}, {@code 2160p,1080p,720p}.
 */
public final class ScreenRequestedRenditions {

    public static final List<String> CANONICAL_DESCENDING_ORDER = List.of("2160p", "1080p", "720p");

    public static final Set<String> CANONICAL_CSV_VALUES = Set.of(
            "2160p",
            "1080p",
            "720p",
            "2160p,1080p",
            "2160p,720p",
            "1080p,720p",
            "2160p,1080p,720p"
    );

    private ScreenRequestedRenditions() {
    }

    /**
     * Normalizes an optional caller list of video rendition IDs into canonical descending CSV.
     * {@code null} returns {@code null} (legacy auto-ladder). Explicit empty list or unknown/blank
     * tokens throw {@link IllegalArgumentException}.
     */
    public static String normalizeCanonicalCsvOrNull(List<String> requestedIds) {
        if (requestedIds == null) {
            return null;
        }
        if (requestedIds.isEmpty()) {
            throw new IllegalArgumentException(
                    "Phải chọn ít nhất một mức chất lượng video (2160p, 1080p hoặc 720p)."
            );
        }
        Set<String> selected = new LinkedHashSet<>();
        for (String raw : requestedIds) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException(
                        "Mức chất lượng video không được để trống. Chỉ hỗ trợ: 2160p, 1080p, 720p."
                );
            }
            String trimmed = raw.trim();
            if (!CANONICAL_DESCENDING_ORDER.contains(trimmed)) {
                throw new IllegalArgumentException(
                        "Mức chất lượng video không được hỗ trợ: '" + trimmed + "'. Chỉ hỗ trợ: 2160p, 1080p, 720p."
                );
            }
            selected.add(trimmed);
        }
        List<String> ordered = new ArrayList<>(selected.size());
        for (String tier : CANONICAL_DESCENDING_ORDER) {
            if (selected.contains(tier)) {
                ordered.add(tier);
            }
        }
        String csv = String.join(",", ordered);
        if (!CANONICAL_CSV_VALUES.contains(csv)) {
            throw new IllegalArgumentException("Tổ hợp mức chất lượng không hợp lệ: " + csv);
        }
        return csv;
    }

    /**
     * Strictly validates a persisted canonical CSV value (exact 7-value binary membership or null).
     */
    public static String validatePersistedCanonicalCsvOrNull(String canonicalCsv) {
        if (canonicalCsv == null) {
            return null;
        }
        if (!CANONICAL_CSV_VALUES.contains(canonicalCsv)) {
            throw new IllegalArgumentException(
                    "Invalid persisted requested_renditions value: '" + canonicalCsv + "'."
            );
        }
        return canonicalCsv;
    }

    public static List<String> toCanonicalListOrNull(String canonicalCsv) {
        String valid = validatePersistedCanonicalCsvOrNull(canonicalCsv);
        if (valid == null) {
            return null;
        }
        return List.of(valid.split(","));
    }
}
