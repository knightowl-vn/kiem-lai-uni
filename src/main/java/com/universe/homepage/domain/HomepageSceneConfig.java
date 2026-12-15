package com.universe.homepage.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * Pure immutable configuration for one fixed Homepage scene (schemaVersion = 2).
 */
public record HomepageSceneConfig(
        HomepageSceneKey sceneKey,
        UUID desktopImageAssetId,
        UUID desktopImageVersionId,
        UUID mobileImageAssetId,
        UUID mobileImageVersionId,
        boolean desktopVideoEnabled,
        UUID desktopVideoAssetId,
        UUID desktopVideoVersionId,
        boolean mobileVideoEnabled,
        UUID mobileVideoAssetId,
        UUID mobileVideoVersionId,
        int focalDesktopX,
        int focalDesktopY,
        int focalMobileX,
        int focalMobileY,
        Integer contentDesktopX,
        Integer contentDesktopY,
        Integer contentMobileX,
        Integer contentMobileY,
        String heading,
        String subtitle,
        String tagline,
        String description,
        String ctaLabel,
        String copyrightLine,
        String altText,
        HomepageTypographyConfig typographyDesktop,
        HomepageTypographyConfig typographyMobile
) {

    public HomepageSceneConfig {
        Objects.requireNonNull(sceneKey, "sceneKey must not be null");
    }

    public boolean isDesktopContentDefault() {
        if (!sceneKey.supportsContentPosition()) {
            return true;
        }
        return Objects.equals(contentDesktopX, sceneKey.defaultContentDesktopX())
                && Objects.equals(contentDesktopY, sceneKey.defaultContentDesktopY());
    }

    public boolean isMobileContentDefault() {
        if (!sceneKey.supportsContentPosition()) {
            return true;
        }
        return Objects.equals(contentMobileX, sceneKey.defaultContentMobileX())
                && Objects.equals(contentMobileY, sceneKey.defaultContentMobileY());
    }

    public HomepageTypographyConfig effectiveDesktopTypography() {
        if (!sceneKey.supportsTypography() || typographyDesktop == null || typographyDesktop.isAllDefault()) {
            return null;
        }
        return typographyDesktop.normalized();
    }

    public HomepageTypographyConfig effectiveMobileTypography() {
        if (!sceneKey.supportsTypography() || typographyMobile == null || typographyMobile.isAllDefault()) {
            return null;
        }
        return typographyMobile.normalized();
    }
}
