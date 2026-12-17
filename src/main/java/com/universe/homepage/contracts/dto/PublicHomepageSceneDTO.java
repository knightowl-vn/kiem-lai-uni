package com.universe.homepage.contracts.dto;

import java.util.UUID;

/**
 * Immutable public rendering contract for one Homepage scene — core or custom (Shared Contract v1.3).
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
        PublicHomepageTypographyDTO typographyMobile,
        String sceneKey,
        boolean custom,
        String navLabel,
        String ctaHref,
        String tone,
        PublicHomepageTextMotionDTO motionDesktop,
        PublicHomepageTextMotionDTO motionMobile,
        PublicHomepageScrimDTO scrimDesktop,
        PublicHomepageScrimDTO scrimMobile,
        PublicHomepageTextBackdropDTO textBackdropDesktop,
        PublicHomepageTextBackdropDTO textBackdropMobile
) {

    /**
     * Backward-compatible 44-arg constructor (CLOSE06/CLOSE07 callers without text backdrop).
     */
    public PublicHomepageSceneDTO(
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
            PublicHomepageTypographyDTO typographyMobile,
            String sceneKey,
            boolean custom,
            String navLabel,
            String ctaHref,
            String tone,
            PublicHomepageTextMotionDTO motionDesktop,
            PublicHomepageTextMotionDTO motionMobile,
            PublicHomepageScrimDTO scrimDesktop,
            PublicHomepageScrimDTO scrimMobile
    ) {
        this(
                sceneId, heading, subtitle, tagline, description, ctaLabel, copyrightLine, altText,
                desktopImageUrl, desktopImageVersionId, desktopImageWidth, desktopImageHeight,
                mobileImageUrl, mobileImageSrcset, mobileImageVersionId, mobileImageWidth, mobileImageHeight,
                desktopVideoEnabled, desktopVideoUrl, desktopVideoVersionId,
                mobileVideoEnabled, mobileVideoUrl, mobileVideoVersionId,
                focalDesktopX, focalDesktopY, focalMobileX, focalMobileY,
                contentDesktopX, contentDesktopY, contentMobileX, contentMobileY,
                desktopContentDefault, mobileContentDefault,
                typographyDesktop, typographyMobile,
                sceneKey, custom, navLabel, ctaHref, tone,
                motionDesktop, motionMobile,
                scrimDesktop, scrimMobile,
                null, null
        );
    }

    /**
     * Backward-compatible 42-arg constructor (v1.3 callers & tests without scrim config).
     */
    public PublicHomepageSceneDTO(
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
            PublicHomepageTypographyDTO typographyMobile,
            String sceneKey,
            boolean custom,
            String navLabel,
            String ctaHref,
            String tone,
            PublicHomepageTextMotionDTO motionDesktop,
            PublicHomepageTextMotionDTO motionMobile
    ) {
        this(
                sceneId, heading, subtitle, tagline, description, ctaLabel, copyrightLine, altText,
                desktopImageUrl, desktopImageVersionId, desktopImageWidth, desktopImageHeight,
                mobileImageUrl, mobileImageSrcset, mobileImageVersionId, mobileImageWidth, mobileImageHeight,
                desktopVideoEnabled, desktopVideoUrl, desktopVideoVersionId,
                mobileVideoEnabled, mobileVideoUrl, mobileVideoVersionId,
                focalDesktopX, focalDesktopY, focalMobileX, focalMobileY,
                contentDesktopX, contentDesktopY, contentMobileX, contentMobileY,
                desktopContentDefault, mobileContentDefault,
                typographyDesktop, typographyMobile,
                sceneKey, custom, navLabel, ctaHref, tone,
                motionDesktop, motionMobile,
                null, null
        );
    }

    /**
     * Backward-compatible 35-arg constructor for v1.1/v1.2 callers & tests.
     */
    public PublicHomepageSceneDTO(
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
        this(
                sceneId, heading, subtitle, tagline, description, ctaLabel, copyrightLine, altText,
                desktopImageUrl, desktopImageVersionId, desktopImageWidth, desktopImageHeight,
                mobileImageUrl, mobileImageSrcset, mobileImageVersionId, mobileImageWidth, mobileImageHeight,
                desktopVideoEnabled, desktopVideoUrl, desktopVideoVersionId,
                mobileVideoEnabled, mobileVideoUrl, mobileVideoVersionId,
                focalDesktopX, focalDesktopY, focalMobileX, focalMobileY,
                contentDesktopX, contentDesktopY, contentMobileX, contentMobileY,
                desktopContentDefault, mobileContentDefault,
                typographyDesktop, typographyMobile,
                inferKeyFromDomId(sceneId),
                sceneId != null && sceneId.startsWith("sceneCustom_"),
                inferNavLabelFromDomId(sceneId, heading),
                inferHrefFromDomId(sceneId),
                inferToneFromDomId(sceneId),
                null,
                null,
                null,
                null
        );
    }

    private static String inferKeyFromDomId(String sceneId) {
        if (sceneId == null) return null;
        return switch (sceneId) {
            case "sceneHero" -> "HERO";
            case "sceneNovel" -> "NOVEL";
            case "sceneScreen" -> "SCREEN";
            case "sceneWiki" -> "WIKI";
            case "sceneCommunity" -> "COMMUNITY";
            case "sceneFooter" -> "FOOTER";
            default -> sceneId.startsWith("sceneCustom_") ? "CUSTOM_" + sceneId.substring("sceneCustom_".length()) : sceneId;
        };
    }

    private static String inferNavLabelFromDomId(String sceneId, String heading) {
        if (sceneId == null) return heading;
        return switch (sceneId) {
            case "sceneHero" -> "Mở đầu";
            case "sceneNovel" -> "Tiểu thuyết";
            case "sceneScreen" -> "Phim";
            case "sceneWiki" -> "Wiki";
            case "sceneCommunity" -> "Cộng đồng";
            case "sceneFooter" -> "Thông tin";
            default -> heading;
        };
    }

    private static String inferHrefFromDomId(String sceneId) {
        if (sceneId == null) return null;
        return switch (sceneId) {
            case "sceneNovel" -> "/novel";
            case "sceneScreen" -> "/screen";
            case "sceneWiki" -> "/wiki";
            case "sceneCommunity" -> "/community";
            default -> null;
        };
    }

    private static String inferToneFromDomId(String sceneId) {
        if ("sceneHero".equals(sceneId) || "sceneNovel".equals(sceneId)) {
            return "light";
        }
        return "dark";
    }
}
