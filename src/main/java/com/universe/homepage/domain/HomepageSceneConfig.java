package com.universe.homepage.domain;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Pure immutable configuration for one Homepage scene — core or administrator-created custom scene (v1.3).
 */
public record HomepageSceneConfig(
        String sceneIdKey,
        boolean custom,
        boolean enabled,
        String adminName,
        String navLabel,
        String ctaDestination,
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
        HomepageTypographyConfig typographyMobile,
        HomepageTextMotionConfig motionDesktop,
        HomepageTextMotionConfig motionMobile,
        HomepagePosterProvenance desktopPosterProvenance,
        HomepagePosterProvenance mobilePosterProvenance,
        HomepageScrimConfig scrimDesktop,
        HomepageScrimConfig scrimMobile,
        HomepageTextBackdropConfig textBackdropDesktop,
        HomepageTextBackdropConfig textBackdropMobile
) {

    public static final int CUSTOM_MAX_ADMIN_NAME_LENGTH = 60;
    public static final int CUSTOM_MAX_NAV_LABEL_LENGTH = 24;
    public static final int CUSTOM_MAX_HEADING_LENGTH = 80;
    public static final int CUSTOM_MAX_SUBTITLE_LENGTH = 60;
    public static final int CUSTOM_MAX_TAGLINE_LENGTH = 80;
    public static final int CUSTOM_MAX_DESCRIPTION_LENGTH = 260;
    public static final int CUSTOM_MAX_CTA_LABEL_LENGTH = 32;
    public static final int CUSTOM_MAX_ALT_TEXT_LENGTH = 180;

    public static final int CUSTOM_DEFAULT_FOCAL_DESKTOP_X = 50;
    public static final int CUSTOM_DEFAULT_FOCAL_DESKTOP_Y = 50;
    public static final int CUSTOM_DEFAULT_FOCAL_MOBILE_X = 50;
    public static final int CUSTOM_DEFAULT_FOCAL_MOBILE_Y = 45;
    public static final int CUSTOM_DEFAULT_CONTENT_DESKTOP_X = 24;
    public static final int CUSTOM_DEFAULT_CONTENT_DESKTOP_Y = 52;
    public static final int CUSTOM_DEFAULT_CONTENT_MOBILE_X = 50;
    public static final int CUSTOM_DEFAULT_CONTENT_MOBILE_Y = 66;

    public HomepageSceneConfig {
        sceneIdKey = HomepageSceneId.requireValidKey(sceneIdKey);
        Optional<HomepageSceneKey> coreOpt = HomepageSceneId.toCoreKey(sceneIdKey);
        if (coreOpt.isPresent()) {
            if (custom) {
                throw new IllegalArgumentException("Core scene cannot be marked custom: " + sceneIdKey);
            }
            HomepageSceneKey ck = coreOpt.get();
            if (adminName == null || adminName.isBlank()) {
                adminName = ck.displayName();
            }
            if (navLabel == null || navLabel.isBlank()) {
                navLabel = HomepageDestinationRegistry.defaultCoreNavLabel(ck);
            }
            if (ctaDestination == null || ctaDestination.isBlank()) {
                ctaDestination = HomepageDestinationRegistry.defaultCoreHref(ck);
            }
        } else {
            custom = true;
            ctaDestination = HomepageDestinationRegistry.normalize(ctaDestination);
        }
        if (desktopPosterProvenance != null) {
            desktopPosterProvenance = desktopPosterProvenance.normalized();
        }
        if (mobilePosterProvenance != null) {
            mobilePosterProvenance = mobilePosterProvenance.normalized();
        }
    }

    /**
     * Backward-compatible 39-arg constructor (CLOSE06/CLOSE07 callers & tests without text backdrop config).
     */
    public HomepageSceneConfig(
            String sceneIdKey,
            boolean custom,
            boolean enabled,
            String adminName,
            String navLabel,
            String ctaDestination,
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
            HomepageTypographyConfig typographyMobile,
            HomepageTextMotionConfig motionDesktop,
            HomepageTextMotionConfig motionMobile,
            HomepagePosterProvenance desktopPosterProvenance,
            HomepagePosterProvenance mobilePosterProvenance,
            HomepageScrimConfig scrimDesktop,
            HomepageScrimConfig scrimMobile
    ) {
        this(
                sceneIdKey, custom, enabled, adminName, navLabel, ctaDestination,
                desktopImageAssetId, desktopImageVersionId,
                mobileImageAssetId, mobileImageVersionId,
                desktopVideoEnabled, desktopVideoAssetId, desktopVideoVersionId,
                mobileVideoEnabled, mobileVideoAssetId, mobileVideoVersionId,
                focalDesktopX, focalDesktopY, focalMobileX, focalMobileY,
                contentDesktopX, contentDesktopY, contentMobileX, contentMobileY,
                heading, subtitle, tagline, description, ctaLabel, copyrightLine, altText,
                typographyDesktop, typographyMobile, motionDesktop, motionMobile,
                desktopPosterProvenance, mobilePosterProvenance,
                scrimDesktop, scrimMobile,
                null, null
        );
    }

    /**
     * Backward-compatible 37-arg constructor (CLOSE05 callers & tests without scrim config).
     */
    public HomepageSceneConfig(
            String sceneIdKey,
            boolean custom,
            boolean enabled,
            String adminName,
            String navLabel,
            String ctaDestination,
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
            HomepageTypographyConfig typographyMobile,
            HomepageTextMotionConfig motionDesktop,
            HomepageTextMotionConfig motionMobile,
            HomepagePosterProvenance desktopPosterProvenance,
            HomepagePosterProvenance mobilePosterProvenance
    ) {
        this(
                sceneIdKey, custom, enabled, adminName, navLabel, ctaDestination,
                desktopImageAssetId, desktopImageVersionId,
                mobileImageAssetId, mobileImageVersionId,
                desktopVideoEnabled, desktopVideoAssetId, desktopVideoVersionId,
                mobileVideoEnabled, mobileVideoAssetId, mobileVideoVersionId,
                focalDesktopX, focalDesktopY, focalMobileX, focalMobileY,
                contentDesktopX, contentDesktopY, contentMobileX, contentMobileY,
                heading, subtitle, tagline, description, ctaLabel, copyrightLine, altText,
                typographyDesktop, typographyMobile, motionDesktop, motionMobile,
                desktopPosterProvenance, mobilePosterProvenance,
                null, null
        );
    }

    /**
     * Backward-compatible 35-arg constructor (v1.3 callers & tests without poster provenance).
     */
    public HomepageSceneConfig(
            String sceneIdKey,
            boolean custom,
            boolean enabled,
            String adminName,
            String navLabel,
            String ctaDestination,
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
            HomepageTypographyConfig typographyMobile,
            HomepageTextMotionConfig motionDesktop,
            HomepageTextMotionConfig motionMobile
    ) {
        this(
                sceneIdKey, custom, enabled, adminName, navLabel, ctaDestination,
                desktopImageAssetId, desktopImageVersionId,
                mobileImageAssetId, mobileImageVersionId,
                desktopVideoEnabled, desktopVideoAssetId, desktopVideoVersionId,
                mobileVideoEnabled, mobileVideoAssetId, mobileVideoVersionId,
                focalDesktopX, focalDesktopY, focalMobileX, focalMobileY,
                contentDesktopX, contentDesktopY, contentMobileX, contentMobileY,
                heading, subtitle, tagline, description, ctaLabel, copyrightLine, altText,
                typographyDesktop, typographyMobile, motionDesktop, motionMobile,
                null, null,
                null, null
        );
    }

    /**
     * Backward-compatible 28-arg constructor for core scenes (v1.2 callers & tests).
     */
    public HomepageSceneConfig(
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
        this(
                Objects.requireNonNull(sceneKey, "sceneKey must not be null").name(),
                false,
                true,
                sceneKey.displayName(),
                HomepageDestinationRegistry.defaultCoreNavLabel(sceneKey),
                HomepageDestinationRegistry.defaultCoreHref(sceneKey),
                desktopImageAssetId,
                desktopImageVersionId,
                mobileImageAssetId,
                mobileImageVersionId,
                desktopVideoEnabled,
                desktopVideoAssetId,
                desktopVideoVersionId,
                mobileVideoEnabled,
                mobileVideoAssetId,
                mobileVideoVersionId,
                focalDesktopX,
                focalDesktopY,
                focalMobileX,
                focalMobileY,
                contentDesktopX,
                contentDesktopY,
                contentMobileX,
                contentMobileY,
                heading,
                subtitle,
                tagline,
                description,
                ctaLabel,
                copyrightLine,
                altText,
                typographyDesktop,
                typographyMobile,
                null,
                null,
                null,
                null
        );
    }

    public HomepageSceneKey sceneKey() {
        return HomepageSceneId.toCoreKey(sceneIdKey).orElse(null);
    }

    public Optional<HomepageSceneKey> coreKey() {
        return HomepageSceneId.toCoreKey(sceneIdKey);
    }

    public String domId() {
        return HomepageSceneId.toDomId(sceneIdKey);
    }

    public String displayLabel() {
        if (adminName != null && !adminName.isBlank()) {
            return adminName;
        }
        return coreKey().map(HomepageSceneKey::displayName).orElse(sceneIdKey);
    }

    public boolean supportsDesktopVideo() {
        return custom || coreKey().map(HomepageSceneKey::supportsDesktopVideo).orElse(false);
    }

    public boolean supportsMobileVideo() {
        return custom || coreKey().map(HomepageSceneKey::supportsMobileVideo).orElse(false);
    }

    public boolean supportsContentPosition() {
        return custom || coreKey().map(HomepageSceneKey::supportsContentPosition).orElse(false);
    }

    public boolean supportsTypography() {
        return custom || coreKey().map(HomepageSceneKey::supportsTypography).orElse(false);
    }

    public boolean supportsTextMotion() {
        return custom || coreKey().map(k -> k != HomepageSceneKey.FOOTER).orElse(false);
    }

    public boolean supportsSubtitleScale() {
        return custom || coreKey().map(HomepageSceneKey::supportsSubtitleScale).orElse(false);
    }

    public boolean supportsDescriptionScale() {
        return custom || coreKey().map(HomepageSceneKey::supportsDescriptionScale).orElse(false);
    }

    public Integer defaultContentDesktopX() {
        return custom ? CUSTOM_DEFAULT_CONTENT_DESKTOP_X : coreKey().map(HomepageSceneKey::defaultContentDesktopX).orElse(null);
    }

    public Integer defaultContentDesktopY() {
        return custom ? CUSTOM_DEFAULT_CONTENT_DESKTOP_Y : coreKey().map(HomepageSceneKey::defaultContentDesktopY).orElse(null);
    }

    public Integer defaultContentMobileX() {
        return custom ? CUSTOM_DEFAULT_CONTENT_MOBILE_X : coreKey().map(HomepageSceneKey::defaultContentMobileX).orElse(null);
    }

    public Integer defaultContentMobileY() {
        return custom ? CUSTOM_DEFAULT_CONTENT_MOBILE_Y : coreKey().map(HomepageSceneKey::defaultContentMobileY).orElse(null);
    }

    public boolean isDesktopContentDefault() {
        if (!supportsContentPosition()) {
            return true;
        }
        return Objects.equals(contentDesktopX, defaultContentDesktopX())
                && Objects.equals(contentDesktopY, defaultContentDesktopY());
    }

    public boolean isMobileContentDefault() {
        if (!supportsContentPosition()) {
            return true;
        }
        return Objects.equals(contentMobileX, defaultContentMobileX())
                && Objects.equals(contentMobileY, defaultContentMobileY());
    }

    public HomepageTypographyConfig effectiveDesktopTypography() {
        if (!supportsTypography() || typographyDesktop == null || typographyDesktop.isAllDefault()) {
            return null;
        }
        return typographyDesktop.normalized();
    }

    public HomepageTypographyConfig effectiveMobileTypography() {
        if (!supportsTypography() || typographyMobile == null || typographyMobile.isAllDefault()) {
            return null;
        }
        return typographyMobile.normalized();
    }

    public HomepageTextMotionConfig effectiveDesktopMotion() {
        if (!supportsTextMotion()) {
            return null;
        }
        if (motionDesktop == null) {
            return null;
        }
        HomepageTextMotionConfig n = motionDesktop.normalized();
        return (!custom && n.isNativeDefault()) ? null : n;
    }

    public HomepageTextMotionConfig effectiveMobileMotion() {
        if (!supportsTextMotion()) {
            return null;
        }
        if (motionMobile == null) {
            return null;
        }
        HomepageTextMotionConfig n = motionMobile.normalized();
        return (!custom && n.isNativeDefault()) ? null : n;
    }

    public int maxHeadingLength() {
        return custom ? CUSTOM_MAX_HEADING_LENGTH : coreKey().map(HomepageSceneKey::maxHeadingLength).orElse(0);
    }

    public int maxSubtitleLength() {
        return custom ? CUSTOM_MAX_SUBTITLE_LENGTH : coreKey().map(HomepageSceneKey::maxSubtitleLength).orElse(0);
    }

    public int maxTaglineLength() {
        return custom ? CUSTOM_MAX_TAGLINE_LENGTH : coreKey().map(HomepageSceneKey::maxTaglineLength).orElse(0);
    }

    public int maxDescriptionLength() {
        return custom ? CUSTOM_MAX_DESCRIPTION_LENGTH : coreKey().map(HomepageSceneKey::maxDescriptionLength).orElse(0);
    }

    public int maxCtaLabelLength() {
        return custom ? CUSTOM_MAX_CTA_LABEL_LENGTH : coreKey().map(HomepageSceneKey::maxCtaLabelLength).orElse(0);
    }

    public int maxCopyrightLineLength() {
        return custom ? 0 : coreKey().map(HomepageSceneKey::maxCopyrightLineLength).orElse(0);
    }

    public int maxAltTextLength() {
        return custom ? CUSTOM_MAX_ALT_TEXT_LENGTH : coreKey().map(HomepageSceneKey::maxAltTextLength).orElse(0);
    }

    public boolean supportsScrim() {
        return supportsContentPosition();
    }

    public boolean supportsTextBackdrop() {
        return supportsContentPosition();
    }

    public HomepageSceneConfig withMotion(HomepageTextMotionConfig desktop, HomepageTextMotionConfig mobile) {
        return new HomepageSceneConfig(
                sceneIdKey, custom, enabled, adminName, navLabel, ctaDestination,
                desktopImageAssetId, desktopImageVersionId,
                mobileImageAssetId, mobileImageVersionId,
                desktopVideoEnabled, desktopVideoAssetId, desktopVideoVersionId,
                mobileVideoEnabled, mobileVideoAssetId, mobileVideoVersionId,
                focalDesktopX, focalDesktopY, focalMobileX, focalMobileY,
                contentDesktopX, contentDesktopY, contentMobileX, contentMobileY,
                heading, subtitle, tagline, description, ctaLabel, copyrightLine, altText,
                typographyDesktop, typographyMobile,
                desktop, mobile,
                desktopPosterProvenance, mobilePosterProvenance,
                scrimDesktop, scrimMobile,
                textBackdropDesktop, textBackdropMobile
        );
    }
}
