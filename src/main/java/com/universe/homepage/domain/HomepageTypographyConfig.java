package com.universe.homepage.domain;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Pure domain value object representing per-device typography overrides for one Homepage scene.
 */
public record HomepageTypographyConfig(
        String fontFamily,
        Integer headingScale,
        Integer subtitleScale,
        Integer descriptionScale,
        String fontWeight,
        String textColor,
        String textAlign
) {

    public static final String FONT_SOURCE_SERIF_4 = "SOURCE_SERIF_4";
    public static final String FONT_BE_VIETNAM_PRO = "BE_VIETNAM_PRO";

    public static final String WEIGHT_REGULAR = "REGULAR";
    public static final String WEIGHT_MEDIUM = "MEDIUM";
    public static final String WEIGHT_BOLD = "BOLD";

    public static final String ALIGN_LEFT = "LEFT";
    public static final String ALIGN_CENTER = "CENTER";
    public static final String ALIGN_RIGHT = "RIGHT";

    public static final int DESKTOP_HEADING_MIN = 75;
    public static final int DESKTOP_HEADING_MAX = 150;
    public static final int DESKTOP_SUPPORT_MIN = 75;
    public static final int DESKTOP_SUPPORT_MAX = 140;

    public static final int MOBILE_HEADING_MIN = 75;
    public static final int MOBILE_HEADING_MAX = 125;
    public static final int MOBILE_SUPPORT_MIN = 75;
    public static final int MOBILE_SUPPORT_MAX = 120;

    private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("^#[0-9A-Fa-f]{6}$");

    public static boolean isAllowedFontFamily(String value) {
        return value == null || FONT_SOURCE_SERIF_4.equals(value) || FONT_BE_VIETNAM_PRO.equals(value);
    }

    public static boolean isAllowedFontWeight(String value) {
        return value == null || WEIGHT_REGULAR.equals(value) || WEIGHT_MEDIUM.equals(value) || WEIGHT_BOLD.equals(value);
    }

    public static boolean isAllowedTextAlign(String value) {
        return value == null || ALIGN_LEFT.equals(value) || ALIGN_CENTER.equals(value) || ALIGN_RIGHT.equals(value);
    }

    public static boolean isValidHexColor(String value) {
        return value == null || HEX_COLOR_PATTERN.matcher(value).matches();
    }

    public HomepageTypographyConfig normalized() {
        String normColor = textColor != null && !textColor.isBlank()
                ? textColor.trim().toUpperCase(Locale.ROOT)
                : null;
        String normFont = blankToNull(fontFamily);
        String normWeight = blankToNull(fontWeight);
        String normAlign = blankToNull(textAlign);
        return new HomepageTypographyConfig(
                normFont,
                headingScale,
                subtitleScale,
                descriptionScale,
                normWeight,
                normColor,
                normAlign
        );
    }

    public boolean isAllDefault() {
        return fontFamily == null
                && (headingScale == null || headingScale == 100)
                && (subtitleScale == null || subtitleScale == 100)
                && (descriptionScale == null || descriptionScale == 100)
                && fontWeight == null
                && textColor == null
                && textAlign == null;
    }

    public Integer resolvedHeadingWeightNumber() {
        if (fontWeight == null) {
            return null;
        }
        return switch (fontWeight) {
            case WEIGHT_REGULAR -> 400;
            case WEIGHT_MEDIUM -> FONT_BE_VIETNAM_PRO.equals(fontFamily) ? 500 : 600;
            case WEIGHT_BOLD -> 700;
            default -> null;
        };
    }

    private static String blankToNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return raw.trim();
    }
}
