package com.universe.homepage.contracts.dto;

import java.util.UUID;

/**
 * Immutable public rendering contract for one fixed Homepage scene (v1.1).
 */
public record PublicHomepageSceneDTO(
        String sceneId,
        String heading,
        String subtitle,
        String tagline,
        String description,
        String ctaLabel,
        String copyrightLine,
        String altText,
        String desktopImageUrl,
        UUID desktopImageVersionId,
        Integer desktopImageWidth,
        Integer desktopImageHeight,
        String mobileImageUrl,
        String mobileImageSrcset,
        UUID mobileImageVersionId,
        Integer mobileImageWidth,
        Integer mobileImageHeight,
        boolean desktopVideoEnabled,
        String desktopVideoUrl,
        UUID desktopVideoVersionId,
        boolean mobileVideoEnabled,
        String mobileVideoUrl,
        UUID mobileVideoVersionId,
        int focalDesktopX,
        int focalDesktopY,
        int focalMobileX,
        int focalMobileY,
        Integer contentDesktopX,
        Integer contentDesktopY,
        Integer contentMobileX,
        Integer contentMobileY,
        boolean desktopContentDefault,
        boolean mobileContentDefault,
        PublicHomepageTypographyDTO typographyDesktop,
        PublicHomepageTypographyDTO typographyMobile
) {
}
