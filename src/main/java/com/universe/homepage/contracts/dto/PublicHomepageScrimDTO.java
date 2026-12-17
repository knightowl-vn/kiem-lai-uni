package com.universe.homepage.contracts.dto;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Public rendering contract for per-device scene background scrim overlay
 * (UIUX-HOME06C.2C-CLOSE06 Addendum).
 */
public record PublicHomepageScrimDTO(
        boolean enabled,
        String color,
        int opacityPercent,
        String anchor,
        int heightPercent,
        int softnessPercent,
        int offsetPercent
) {

    private static final Pattern HEX_PATTERN = Pattern.compile("^#[0-9A-Fa-f]{6}$");

    /**
     * Produces a deterministic, injection-safe CSS background value shared identically
     * across Public SSR ({@code home.html}), Admin Preview modal, and Admin Editor canvas.
     */
    public String toCssBackground() {
        if (!enabled || opacityPercent <= 0) {
            return "none";
        }
        String safeHex = (color != null && HEX_PATTERN.matcher(color.trim()).matches())
                ? color.trim().toUpperCase(Locale.ROOT)
                : "#0C1018";
        int r = Integer.parseInt(safeHex.substring(1, 3), 16);
        int g = Integer.parseInt(safeHex.substring(3, 5), 16);
        int b = Integer.parseInt(safeHex.substring(5, 7), 16);

        int safeOpacity = Math.max(0, Math.min(100, opacityPercent));
        int safeHeight = Math.max(10, Math.min(85, heightPercent));
        int safeSoftness = Math.max(0, Math.min(100, softnessPercent));
        int safeOffset = Math.max(0, Math.min(30, offsetPercent));
        String normAnchor = normalizeAnchor(anchor);
        String dir = switch (normAnchor) {
            case "TOP" -> "180deg";
            case "LEFT" -> "90deg";
            case "RIGHT" -> "270deg";
            default -> "0deg";
        };
        double peakAlpha = safeOpacity / 100.0d;
        double midAlpha = peakAlpha * 0.38d;
        double end = Math.min(100.0d, safeOffset + safeHeight);
        double feather = safeHeight * (safeSoftness / 100.0d);
        double solidEnd = Math.max(safeOffset, end - feather);
        double mid = solidEnd + (end - solidEnd) * 0.55d;

        if (safeOffset == 0) {
            return String.format(
                    Locale.ROOT,
                    "linear-gradient(%s, rgba(%d,%d,%d,%.3f) 0%%, rgba(%d,%d,%d,%.3f) %.1f%%, rgba(%d,%d,%d,%.3f) %.1f%%, rgba(%d,%d,%d,0) %.1f%%, rgba(%d,%d,%d,0) 100%%)",
                    dir,
                    r, g, b, peakAlpha,
                    r, g, b, peakAlpha, solidEnd,
                    r, g, b, midAlpha, mid,
                    r, g, b, end,
                    r, g, b
            );
        }
        double leadIn = Math.max(0.0d, safeOffset - 2.0d);
        return String.format(
                Locale.ROOT,
                "linear-gradient(%s, rgba(%d,%d,%d,0) 0%%, rgba(%d,%d,%d,0) %.1f%%, rgba(%d,%d,%d,%.3f) %d%%, rgba(%d,%d,%d,%.3f) %.1f%%, rgba(%d,%d,%d,%.3f) %.1f%%, rgba(%d,%d,%d,0) %.1f%%, rgba(%d,%d,%d,0) 100%%)",
                dir,
                r, g, b,
                r, g, b, leadIn,
                r, g, b, peakAlpha, safeOffset,
                r, g, b, peakAlpha, solidEnd,
                r, g, b, midAlpha, mid,
                r, g, b, end,
                r, g, b
        );
    }

    private static String normalizeAnchor(String raw) {
        if (raw == null || raw.isBlank()) {
            return "BOTTOM";
        }
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "TOP", "BOTTOM", "LEFT", "RIGHT" -> up;
            default -> "BOTTOM";
        };
    }
}
