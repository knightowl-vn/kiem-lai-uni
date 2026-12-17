package com.universe.homepage.contracts.dto;

/**
 * Grouped per-device typography override contract shared between Admin Track and Public Track (v1.1).
 *
 * <p>A {@code null} object or an object whose fields are all default ({@code null} / {@code 100})
 * represents no override and emits zero typography DOM attributes, preserving exact locked HOME04 styling.
 */
public record PublicHomepageTypographyDTO(
        HomepageFontFamily fontFamily,
        Integer headingScale,
        Integer subtitleScale,
        Integer descriptionScale,
        HomepageFontWeight fontWeight,
        String textColor,
        HomepageTextAlign textAlign
) {

    public boolean isAllDefault() {
        return fontFamily == null
                && (headingScale == null || headingScale == 100)
                && (subtitleScale == null || subtitleScale == 100)
                && (descriptionScale == null || descriptionScale == 100)
                && fontWeight == null
                && textColor == null
                && textAlign == null;
    }

    /**
     * Resolves the verified self-hosted WOFF2 numeric heading weight (zero synthesized weights).
     */
    public Integer resolvedHeadingWeightNumber() {
        if (fontWeight == null) {
            return null;
        }
        return switch (fontWeight) {
            case REGULAR -> 400;
            case MEDIUM -> fontFamily == HomepageFontFamily.BE_VIETNAM_PRO ? 500 : 600;
            case BOLD -> 700;
        };
    }
}
