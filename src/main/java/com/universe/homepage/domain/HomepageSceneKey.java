package com.universe.homepage.domain;

import java.util.Arrays;
import java.util.Optional;

/**
 * Six fixed, non-reorderable semantic scenes of Kiem Lai Universe Homepage (HOME04 / Shared Contract v1.1).
 */
public enum HomepageSceneKey {

    HERO(
            0,
            "sceneHero",
            "Hero",
            "#sceneNovel",
            true,
            false,
            true,
            true,
            true,
            false,
            50, 48,
            50, 42,
            50, 6,
            50, 96,
            24, 24, 48, 0, 20, 0, 180
    ),
    NOVEL(
            1,
            "sceneNovel",
            "Tiểu thuyết",
            "/novel",
            true,
            true,
            true,
            true,
            false,
            true,
            64, 46,
            50, 22,
            0, 50,
            0, 96,
            32, 0, 0, 180, 28, 0, 180
    ),
    SCREEN(
            2,
            "sceneScreen",
            "Phim",
            "/screen",
            true,
            true,
            true,
            true,
            false,
            true,
            92, 34,
            50, 8,
            100, 50,
            0, 96,
            32, 0, 0, 180, 28, 0, 180
    ),
    WIKI(
            3,
            "sceneWiki",
            "Wiki",
            "/wiki",
            true,
            false,
            true,
            true,
            false,
            true,
            56, 36,
            50, 24,
            0, 94,
            0, 96,
            32, 0, 0, 180, 28, 0, 180
    ),
    COMMUNITY(
            4,
            "sceneCommunity",
            "Cộng đồng",
            "/community",
            true,
            false,
            true,
            true,
            false,
            true,
            54, 32,
            50, 34,
            0, 94,
            0, 96,
            32, 0, 0, 180, 28, 0, 180
    ),
    FOOTER(
            5,
            "sceneFooter",
            "Chân trang",
            "#sceneHero",
            false,
            false,
            false,
            false,
            false,
            false,
            50, 42,
            50, 42,
            null, null,
            null, null,
            36, 0, 48, 180, 0, 120, 0
    );

    private final int displayOrder;
    private final String domId;
    private final String displayName;
    private final String canonicalDestination;
    private final boolean supportsDesktopVideo;
    private final boolean supportsMobileVideo;
    private final boolean supportsContentPosition;
    private final boolean supportsTypography;
    private final boolean supportsSubtitleScale;
    private final boolean supportsDescriptionScale;
    private final int defaultFocalDesktopX;
    private final int defaultFocalDesktopY;
    private final int defaultFocalMobileX;
    private final int defaultFocalMobileY;
    private final Integer defaultContentDesktopX;
    private final Integer defaultContentDesktopY;
    private final Integer defaultContentMobileX;
    private final Integer defaultContentMobileY;
    private final int maxHeadingLength;
    private final int maxSubtitleLength;
    private final int maxTaglineLength;
    private final int maxDescriptionLength;
    private final int maxCtaLabelLength;
    private final int maxCopyrightLineLength;
    private final int maxAltTextLength;

    HomepageSceneKey(
            int displayOrder,
            String domId,
            String displayName,
            String canonicalDestination,
            boolean supportsDesktopVideo,
            boolean supportsMobileVideo,
            boolean supportsContentPosition,
            boolean supportsTypography,
            boolean supportsSubtitleScale,
            boolean supportsDescriptionScale,
            int defaultFocalDesktopX,
            int defaultFocalDesktopY,
            int defaultFocalMobileX,
            int defaultFocalMobileY,
            Integer defaultContentDesktopX,
            Integer defaultContentDesktopY,
            Integer defaultContentMobileX,
            Integer defaultContentMobileY,
            int maxHeadingLength,
            int maxSubtitleLength,
            int maxTaglineLength,
            int maxDescriptionLength,
            int maxCtaLabelLength,
            int maxCopyrightLineLength,
            int maxAltTextLength
    ) {
        this.displayOrder = displayOrder;
        this.domId = domId;
        this.displayName = displayName;
        this.canonicalDestination = canonicalDestination;
        this.supportsDesktopVideo = supportsDesktopVideo;
        this.supportsMobileVideo = supportsMobileVideo;
        this.supportsContentPosition = supportsContentPosition;
        this.supportsTypography = supportsTypography;
        this.supportsSubtitleScale = supportsSubtitleScale;
        this.supportsDescriptionScale = supportsDescriptionScale;
        this.defaultFocalDesktopX = defaultFocalDesktopX;
        this.defaultFocalDesktopY = defaultFocalDesktopY;
        this.defaultFocalMobileX = defaultFocalMobileX;
        this.defaultFocalMobileY = defaultFocalMobileY;
        this.defaultContentDesktopX = defaultContentDesktopX;
        this.defaultContentDesktopY = defaultContentDesktopY;
        this.defaultContentMobileX = defaultContentMobileX;
        this.defaultContentMobileY = defaultContentMobileY;
        this.maxHeadingLength = maxHeadingLength;
        this.maxSubtitleLength = maxSubtitleLength;
        this.maxTaglineLength = maxTaglineLength;
        this.maxDescriptionLength = maxDescriptionLength;
        this.maxCtaLabelLength = maxCtaLabelLength;
        this.maxCopyrightLineLength = maxCopyrightLineLength;
        this.maxAltTextLength = maxAltTextLength;
    }

    public int displayOrder() { return displayOrder; }
    public String domId() { return domId; }
    public String displayName() { return displayName; }
    public String canonicalDestination() { return canonicalDestination; }
    public boolean supportsDesktopVideo() { return supportsDesktopVideo; }
    public boolean supportsMobileVideo() { return supportsMobileVideo; }
    public boolean supportsContentPosition() { return supportsContentPosition; }
    public boolean supportsTypography() { return supportsTypography; }
    public boolean supportsSubtitleScale() { return supportsSubtitleScale; }
    public boolean supportsDescriptionScale() { return supportsDescriptionScale; }
    public int defaultFocalDesktopX() { return defaultFocalDesktopX; }
    public int defaultFocalDesktopY() { return defaultFocalDesktopY; }
    public int defaultFocalMobileX() { return defaultFocalMobileX; }
    public int defaultFocalMobileY() { return defaultFocalMobileY; }
    public Integer defaultContentDesktopX() { return defaultContentDesktopX; }
    public Integer defaultContentDesktopY() { return defaultContentDesktopY; }
    public Integer defaultContentMobileX() { return defaultContentMobileX; }
    public Integer defaultContentMobileY() { return defaultContentMobileY; }
    public int maxHeadingLength() { return maxHeadingLength; }
    public int maxSubtitleLength() { return maxSubtitleLength; }
    public int maxTaglineLength() { return maxTaglineLength; }
    public int maxDescriptionLength() { return maxDescriptionLength; }
    public int maxCtaLabelLength() { return maxCtaLabelLength; }
    public int maxCopyrightLineLength() { return maxCopyrightLineLength; }
    public int maxAltTextLength() { return maxAltTextLength; }

    public static Optional<HomepageSceneKey> fromKeyOrDomId(String raw) {
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        String trimmed = raw.trim();
        return Arrays.stream(values())
                .filter(k -> k.name().equalsIgnoreCase(trimmed) || k.domId.equals(trimmed))
                .findFirst();
    }
}
