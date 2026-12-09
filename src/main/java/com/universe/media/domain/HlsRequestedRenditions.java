package com.universe.media.domain;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Immutable canonical representation of an explicit HLS video rendition selection.
 *
 * <p>Canonical persistence format is descending quality CSV matching V107's exact 7-value
 * binary CHECK constraint: {@code 2160p}, {@code 1080p}, {@code 720p}, {@code 2160p,1080p},
 * {@code 2160p,720p}, {@code 1080p,720p}, or {@code 2160p,1080p,720p}.
 *
 * <p>{@code null} (absence of this value object) preserves legacy auto-ladder semantics.
 */
public final class HlsRequestedRenditions {

    public static final Set<String> CANONICAL_CSV_VALUES = Set.of(
            "2160p",
            "1080p",
            "720p",
            "2160p,1080p",
            "2160p,720p",
            "1080p,720p",
            "2160p,1080p,720p"
    );

    private final List<HlsVideoRenditionTier> tiers;
    private final String canonicalCsv;

    private HlsRequestedRenditions(List<HlsVideoRenditionTier> tiers) {
        if (tiers == null || tiers.isEmpty()) {
            throw new IllegalArgumentException("At least one HLS video rendition tier must be selected.");
        }
        EnumSet<HlsVideoRenditionTier> unique = EnumSet.noneOf(HlsVideoRenditionTier.class);
        for (HlsVideoRenditionTier tier : tiers) {
            unique.add(Objects.requireNonNull(tier, "Rendition tier cannot be null."));
        }
        this.tiers = unique.stream()
                .sorted(Comparator.comparingInt(HlsVideoRenditionTier::canonicalOrder))
                .toList();
        this.canonicalCsv = this.tiers.stream()
                .map(HlsVideoRenditionTier::id)
                .collect(Collectors.joining(","));
        if (!CANONICAL_CSV_VALUES.contains(this.canonicalCsv)) {
            throw new IllegalStateException("Non-canonical rendition CSV generated: " + this.canonicalCsv);
        }
    }

    public static HlsRequestedRenditions ofTiers(Collection<HlsVideoRenditionTier> tiers) {
        if (tiers == null || tiers.isEmpty()) {
            throw new IllegalArgumentException("At least one HLS video rendition tier must be selected.");
        }
        return new HlsRequestedRenditions(new ArrayList<>(tiers));
    }

    /**
     * Normalizes an optional caller rendition list:
     * <ul>
     *   <li>{@code null} -> returns {@code null} (legacy auto-ladder preserved).</li>
     *   <li>Empty list {@code []} -> throws {@link IllegalArgumentException}.</li>
     *   <li>Unknown/null/blank/uppercase tokens -> throws {@link IllegalArgumentException}.</li>
     *   <li>Duplicates or arbitrary order -> deduplicated and sorted descending ({@code 2160p,1080p,720p}).</li>
     * </ul>
     */
    public static HlsRequestedRenditions fromRequestOrNull(List<String> requestedIds) {
        if (requestedIds == null) {
            return null;
        }
        if (requestedIds.isEmpty()) {
            throw new IllegalArgumentException(
                    "Phải chọn ít nhất một mức chất lượng video (2160p, 1080p hoặc 720p)."
            );
        }
        List<HlsVideoRenditionTier> parsed = new ArrayList<>(requestedIds.size());
        for (String raw : requestedIds) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException(
                        "Mức chất lượng video không được để trống. Hỗ trợ: 2160p, 1080p, 720p."
                );
            }
            HlsVideoRenditionTier tier = HlsVideoRenditionTier.fromTrimmedId(raw)
                    .orElseThrow(() -> new IllegalArgumentException(
                            "Mức chất lượng video không được hỗ trợ: '" + raw.trim()
                                    + "'. Chỉ hỗ trợ: 2160p, 1080p, 720p."
                    ));
            parsed.add(tier);
        }
        return new HlsRequestedRenditions(parsed);
    }

    /**
     * Strict parser for persisted canonical CSV column values (matches V107 exact 7-value binary check).
     */
    public static HlsRequestedRenditions fromCanonicalCsvOrNull(String canonicalCsv) {
        if (canonicalCsv == null) {
            return null;
        }
        if (!CANONICAL_CSV_VALUES.contains(canonicalCsv)) {
            throw new IllegalArgumentException(
                    "Invalid non-canonical persisted requested_renditions value: '" + canonicalCsv + "'."
            );
        }
        String[] parts = canonicalCsv.split(",", -1);
        List<HlsVideoRenditionTier> parsed = new ArrayList<>(parts.length);
        for (String part : parts) {
            parsed.add(HlsVideoRenditionTier.fromExactId(part)
                    .orElseThrow(() -> new IllegalArgumentException("Invalid persisted rendition tier: " + part)));
        }
        return new HlsRequestedRenditions(parsed);
    }

    public static String normalizeCanonicalCsvOrNull(List<String> requestedIds) {
        HlsRequestedRenditions parsed = fromRequestOrNull(requestedIds);
        return parsed != null ? parsed.toCanonicalCsv() : null;
    }

    public static List<String> toCanonicalIdsOrNull(String canonicalCsv) {
        HlsRequestedRenditions parsed = fromCanonicalCsvOrNull(canonicalCsv);
        return parsed != null ? parsed.toCanonicalIds() : null;
    }

    public List<HlsVideoRenditionTier> tiers() {
        return tiers;
    }

    public List<String> toCanonicalIds() {
        return tiers.stream().map(HlsVideoRenditionTier::id).toList();
    }

    public String toCanonicalCsv() {
        return canonicalCsv;
    }

    public boolean contains(HlsVideoRenditionTier tier) {
        return tiers.contains(tier);
    }

    /**
     * Returns {@code true} iff {@code actualRenditionIds} contains the exact same set of canonical
     * rendition tiers as this selection (used for READY package reuse verification).
     */
    public boolean matchesActualRenditionIds(Collection<String> actualRenditionIds) {
        if (actualRenditionIds == null || actualRenditionIds.size() != tiers.size()) {
            return false;
        }
        EnumSet<HlsVideoRenditionTier> actual = EnumSet.noneOf(HlsVideoRenditionTier.class);
        for (String id : actualRenditionIds) {
            HlsVideoRenditionTier tier = HlsVideoRenditionTier.fromExactId(id).orElse(null);
            if (tier == null) {
                return false;
            }
            actual.add(tier);
        }
        return actual.size() == tiers.size() && actual.containsAll(tiers);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof HlsRequestedRenditions other)) return false;
        return canonicalCsv.equals(other.canonicalCsv);
    }

    @Override
    public int hashCode() {
        return canonicalCsv.hashCode();
    }

    @Override
    public String toString() {
        return canonicalCsv;
    }
}
