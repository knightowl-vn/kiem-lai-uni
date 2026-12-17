package com.universe.homepage.domain;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Controlled, additive per-device text-local readability backdrop configuration
 * (UIUX-HOME06C.2C-CLOSE08-TEXT-BACKDROP).
 *
 * <p>Stored optionally inside revision JSON payloads without requiring database schema changes.
 * {@code null} preserves the scene/theme/device inherited default behavior;
 * {@code enabled = false} explicitly disables the text-local backdrop without affecting
 * scene-wide Scrim, text shadows, CTA styling, media, or text motion.
 */
public record HomepageTextBackdropConfig(
        boolean enabled,
        String color,
        int opacityPercent,
        int softnessPercent,
        int extentPercent
) {

    public static final String DEFAULT_COLOR = "#0C1018";
    public static final int DEFAULT_OPACITY_PERCENT = 68;
    public static final int DEFAULT_SOFTNESS_PERCENT = 90;
    public static final int DEFAULT_EXTENT_PERCENT = 35;

    public static final int MIN_OPACITY_PERCENT = 0;
    public static final int MAX_OPACITY_PERCENT = 100;
    public static final int MIN_SOFTNESS_PERCENT = 0;
    public static final int MAX_SOFTNESS_PERCENT = 100;
    public static final int MIN_EXTENT_PERCENT = 0;
    public static final int MAX_EXTENT_PERCENT = 60;

    private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("^#[0-9A-Fa-f]{6}$");

    public static boolean isValidColor(String raw) {
        return raw != null && HEX_COLOR_PATTERN.matcher(raw.trim()).matches();
    }

    public HomepageTextBackdropConfig normalized() {
        String normColor = isValidColor(color) ? color.trim().toUpperCase(Locale.ROOT) : DEFAULT_COLOR;
        int normOpacity = Math.max(MIN_OPACITY_PERCENT, Math.min(MAX_OPACITY_PERCENT, opacityPercent));
        int normSoftness = Math.max(MIN_SOFTNESS_PERCENT, Math.min(MAX_SOFTNESS_PERCENT, softnessPercent));
        int normExtent = Math.max(MIN_EXTENT_PERCENT, Math.min(MAX_EXTENT_PERCENT, extentPercent));
        return new HomepageTextBackdropConfig(
                enabled,
                normColor,
                normOpacity,
                normSoftness,
                normExtent
        );
    }
}
