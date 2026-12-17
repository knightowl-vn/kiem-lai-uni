package com.universe.homepage.domain;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Controlled, additive per-device scene background scrim overlay configuration
 * (UIUX-HOME06C.2C-CLOSE06 Addendum).
 *
 * <p>Stored optionally inside revision JSON payloads without requiring database schema changes.
 * Absent ({@code null}) scrim config on legacy revisions falls back cleanly to the scene's
 * sanitized non-obstructing CSS default.
 */
public record HomepageScrimConfig(
        boolean enabled,
        String color,
        int opacityPercent,
        String anchor,
        int heightPercent,
        int softnessPercent,
        int offsetPercent
) {

    public static final String ANCHOR_TOP = "TOP";
    public static final String ANCHOR_BOTTOM = "BOTTOM";
    public static final String ANCHOR_LEFT = "LEFT";
    public static final String ANCHOR_RIGHT = "RIGHT";

    public static final String DEFAULT_COLOR = "#0C1018";
    public static final int DEFAULT_OPACITY_PERCENT = 55;
    public static final int DEFAULT_HEIGHT_PERCENT = 38;
    public static final int DEFAULT_SOFTNESS_PERCENT = 70;
    public static final int DEFAULT_OFFSET_PERCENT = 0;

    public static final int MIN_OPACITY_PERCENT = 0;
    public static final int MAX_OPACITY_PERCENT = 100;
    public static final int MIN_HEIGHT_PERCENT = 10;
    public static final int MAX_HEIGHT_PERCENT = 85;
    public static final int MIN_SOFTNESS_PERCENT = 0;
    public static final int MAX_SOFTNESS_PERCENT = 100;
    public static final int MIN_OFFSET_PERCENT = 0;
    public static final int MAX_OFFSET_PERCENT = 30;

    private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("^#[0-9A-Fa-f]{6}$");

    public static boolean isValidColor(String raw) {
        return raw != null && HEX_COLOR_PATTERN.matcher(raw.trim()).matches();
    }

    public static boolean isValidAnchor(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String norm = raw.trim().toUpperCase(Locale.ROOT);
        return ANCHOR_TOP.equals(norm)
                || ANCHOR_BOTTOM.equals(norm)
                || ANCHOR_LEFT.equals(norm)
                || ANCHOR_RIGHT.equals(norm);
    }

    public HomepageScrimConfig normalized() {
        String normColor = isValidColor(color) ? color.trim().toUpperCase(Locale.ROOT) : DEFAULT_COLOR;
        int normOpacity = Math.max(MIN_OPACITY_PERCENT, Math.min(MAX_OPACITY_PERCENT, opacityPercent));
        String normAnchor = isValidAnchor(anchor) ? anchor.trim().toUpperCase(Locale.ROOT) : ANCHOR_BOTTOM;
        int normHeight = Math.max(MIN_HEIGHT_PERCENT, Math.min(MAX_HEIGHT_PERCENT, heightPercent));
        int normSoftness = Math.max(MIN_SOFTNESS_PERCENT, Math.min(MAX_SOFTNESS_PERCENT, softnessPercent));
        int normOffset = Math.max(MIN_OFFSET_PERCENT, Math.min(MAX_OFFSET_PERCENT, offsetPercent));
        return new HomepageScrimConfig(
                enabled,
                normColor,
                normOpacity,
                normAnchor,
                normHeight,
                normSoftness,
                normOffset
        );
    }
}
