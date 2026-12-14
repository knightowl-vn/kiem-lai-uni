package com.universe.media.domain;

import java.util.Optional;

/**
 * Canonical supported HLS video rendition tiers in descending quality order.
 */
public enum HlsVideoRenditionTier {
    P2160("2160p", 3840, 2160, 0),
    P1080("1080p", 1920, 1080, 1),
    P720("720p", 1280, 720, 2);

    private final String id;
    private final int maxWidth;
    private final int maxHeight;
    private final int canonicalOrder;

    HlsVideoRenditionTier(String id, int maxWidth, int maxHeight, int canonicalOrder) {
        this.id = id;
        this.maxWidth = maxWidth;
        this.maxHeight = maxHeight;
        this.canonicalOrder = canonicalOrder;
    }

    public String id() {
        return id;
    }

    public int maxWidth() {
        return maxWidth;
    }

    public int maxHeight() {
        return maxHeight;
    }

    public int canonicalOrder() {
        return canonicalOrder;
    }

    /**
     * Exact case-sensitive lookup against canonical tier identifiers ({@code 2160p}, {@code 1080p}, {@code 720p}).
     */
    public static Optional<HlsVideoRenditionTier> fromExactId(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return switch (raw) {
            case "2160p" -> Optional.of(P2160);
            case "1080p" -> Optional.of(P1080);
            case "720p" -> Optional.of(P720);
            default -> Optional.empty();
        };
    }

    /**
     * Trimmed exact lookup for caller input validation. Rejects unknown labels and uppercase variants.
     */
    public static Optional<HlsVideoRenditionTier> fromTrimmedId(String raw) {
        if (raw == null) {
            return Optional.empty();
        }
        return fromExactId(raw.trim());
    }
}
