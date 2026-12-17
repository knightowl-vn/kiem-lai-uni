package com.universe.homepage.application;

import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.contracts.dto.HomepageFontFamily;
import com.universe.homepage.contracts.dto.HomepageFontWeight;
import com.universe.homepage.contracts.dto.HomepageMotionEasing;
import com.universe.homepage.contracts.dto.HomepageMotionPreset;
import com.universe.homepage.contracts.dto.HomepageMotionReplayMode;
import com.universe.homepage.contracts.dto.HomepageTextAlign;
import com.universe.homepage.contracts.dto.PublicHomepageSceneDTO;
import com.universe.homepage.contracts.dto.PublicHomepageScrimDTO;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.contracts.dto.PublicHomepageTextBackdropDTO;
import com.universe.homepage.contracts.dto.PublicHomepageTextMotionDTO;
import com.universe.homepage.contracts.dto.PublicHomepageTypographyDTO;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageDestinationRegistry;
import com.universe.homepage.domain.HomepageMediaEligibilitySnapshot;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageScrimConfig;
import com.universe.homepage.domain.HomepageTextBackdropConfig;
import com.universe.homepage.domain.HomepageTextMotionConfig;
import com.universe.homepage.domain.HomepageTypographyConfig;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Pure mapper assembling immutable {@link PublicHomepageSnapshotDTO} from exact pinned media versions
 * or built-in HOME04 defaults (Shared Contract v1.3).
 */
public final class PublicHomepageSnapshotMapper {

    private PublicHomepageSnapshotMapper() {
    }

    public static PublicHomepageSnapshotDTO builtInDefaultsSnapshot() {
        HomepageConfigurationPayload defaults = HomepageDefaultsFactory.defaultPayload();
        PublicHomepageSceneDTO hero = toDefaultSceneDto(defaults.scene(HomepageSceneKey.HERO));
        PublicHomepageSceneDTO novel = toDefaultSceneDto(defaults.scene(HomepageSceneKey.NOVEL));
        PublicHomepageSceneDTO screen = toDefaultSceneDto(defaults.scene(HomepageSceneKey.SCREEN));
        PublicHomepageSceneDTO wiki = toDefaultSceneDto(defaults.scene(HomepageSceneKey.WIKI));
        PublicHomepageSceneDTO community = toDefaultSceneDto(defaults.scene(HomepageSceneKey.COMMUNITY));
        PublicHomepageSceneDTO footer = toDefaultSceneDto(defaults.scene(HomepageSceneKey.FOOTER));
        return new PublicHomepageSnapshotDTO(
                null,
                0,
                true,
                hero, novel, screen, wiki, community, footer,
                List.of(hero, novel, screen, wiki, community, footer)
        );
    }

    /**
     * Maps a published revision to {@link PublicHomepageSnapshotDTO} resolving every slot and revocation check
     * by its exact pinned {@link HomepageAssetVersionKey} (v1.3 + CLOSE01 policy).
     *
     * <p>Only enabled scenes are rendered publicly. If any enabled scene's required pinned image version
     * is missing, revoked, or lost public eligibility, fails closed to {@link #builtInDefaultsSnapshot()}.
     */
    public static PublicHomepageSnapshotDTO toPublishedSnapshotOrSafeDefaultByVersion(
            HomepageRevision revision,
            Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey,
            Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByVersionKey
    ) {
        if (revision == null || revision.payload() == null) {
            return builtInDefaultsSnapshot();
        }
        HomepageConfigurationPayload payload = revision.payload();
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> safeMedia =
                mediaByVersionKey == null ? Map.of() : mediaByVersionKey;
        Map<HomepageAssetVersionKey, HomepageRightsStatus> safeRights =
                rightsByVersionKey == null ? Map.of() : rightsByVersionKey;

        List<HomepageSceneConfig> enabledScenes = payload.enabledOrderedScenes();
        if (enabledScenes.size() < HomepageSceneKey.values().length) {
            return builtInDefaultsSnapshot();
        }

        for (HomepageSceneConfig cfg : enabledScenes) {
            if (!isSlotEligibleForPublicDelivery(cfg.desktopImageAssetId(), cfg.desktopImageVersionId(), HomepageMediaSlotKey.DESKTOP_IMAGE, safeMedia, safeRights)
                    || !isSlotEligibleForPublicDelivery(cfg.mobileImageAssetId(), cfg.mobileImageVersionId(), HomepageMediaSlotKey.MOBILE_IMAGE, safeMedia, safeRights)) {
                return builtInDefaultsSnapshot();
            }
        }

        List<PublicHomepageSceneDTO> rendered = new ArrayList<>(enabledScenes.size());
        EnumMap<HomepageSceneKey, PublicHomepageSceneDTO> coreMap = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneConfig cfg : enabledScenes) {
            PublicHomepageSceneDTO dto = toSceneDto(cfg, safeMedia, safeRights, false);
            rendered.add(dto);
            cfg.coreKey().ifPresent(k -> coreMap.put(k, dto));
        }

        if (coreMap.size() != HomepageSceneKey.values().length) {
            return builtInDefaultsSnapshot();
        }

        return new PublicHomepageSnapshotDTO(
                revision.id(),
                revision.revisionNumber(),
                false,
                coreMap.get(HomepageSceneKey.HERO),
                coreMap.get(HomepageSceneKey.NOVEL),
                coreMap.get(HomepageSceneKey.SCREEN),
                coreMap.get(HomepageSceneKey.WIKI),
                coreMap.get(HomepageSceneKey.COMMUNITY),
                coreMap.get(HomepageSceneKey.FOOTER),
                rendered
        );
    }

    /**
     * Maps any payload (working unsaved state, saved draft, or historical revision) for authorized Admin preview,
     * resolving each slot by exact pinned {@link HomepageAssetVersionKey}.
     */
    public static PublicHomepageSnapshotDTO toAdminPreviewSnapshotByVersion(
            UUID revisionId,
            int revisionNumber,
            HomepageConfigurationPayload payload,
            Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey,
            Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByVersionKey
    ) {
        HomepageConfigurationPayload effective = payload != null ? payload : HomepageDefaultsFactory.defaultPayload();
        boolean matchesBuiltInDefaults = effective.orderedScenes()
                .equals(HomepageDefaultsFactory.defaultPayload().orderedScenes());
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> safeMedia =
                mediaByVersionKey == null ? Map.of() : mediaByVersionKey;
        Map<HomepageAssetVersionKey, HomepageRightsStatus> safeRights =
                rightsByVersionKey == null ? Map.of() : rightsByVersionKey;

        List<HomepageSceneConfig> enabledScenes = effective.enabledOrderedScenes();
        List<PublicHomepageSceneDTO> rendered = new ArrayList<>(enabledScenes.size());
        EnumMap<HomepageSceneKey, PublicHomepageSceneDTO> coreMap = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneConfig cfg : enabledScenes) {
            PublicHomepageSceneDTO dto = toSceneDto(cfg, safeMedia, safeRights, true);
            rendered.add(dto);
            cfg.coreKey().ifPresent(k -> coreMap.put(k, dto));
        }
        // Fallback fill if any core missing (should not happen for validated payloads)
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            coreMap.computeIfAbsent(key, k -> toDefaultSceneDto(HomepageDefaultsFactory.defaultScene(k)));
        }

        return new PublicHomepageSnapshotDTO(
                revisionId,
                revisionNumber,
                matchesBuiltInDefaults,
                coreMap.get(HomepageSceneKey.HERO),
                coreMap.get(HomepageSceneKey.NOVEL),
                coreMap.get(HomepageSceneKey.SCREEN),
                coreMap.get(HomepageSceneKey.WIKI),
                coreMap.get(HomepageSceneKey.COMMUNITY),
                coreMap.get(HomepageSceneKey.FOOTER),
                rendered
        );
    }

    private static HomepageMediaAssetInfo lookupSlotMedia(
            UUID assetId,
            UUID versionId,
            Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey
    ) {
        if (assetId == null) {
            return null;
        }
        return mediaByVersionKey.get(HomepageAssetVersionKey.of(assetId, versionId));
    }

    private static boolean isSlotEligibleForPublicDelivery(
            UUID assetId,
            UUID versionId,
            HomepageMediaSlotKey slotKey,
            Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey,
            Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByVersionKey
    ) {
        if (assetId == null || versionId == null) {
            return false;
        }
        HomepageMediaAssetInfo info = lookupSlotMedia(assetId, versionId, mediaByVersionKey);
        if (info == null) {
            return false;
        }
        HomepageRightsStatus rights = rightsByVersionKey.getOrDefault(
                HomepageAssetVersionKey.of(assetId, versionId),
                HomepageRightsStatus.PENDING_RIGHTS
        );
        HomepageMediaEligibilitySnapshot snap = info.toEligibilitySnapshot(rights);
        return snap.isEligibleForSlot(slotKey, versionId);
    }

    private static PublicHomepageSceneDTO toDefaultSceneDto(HomepageSceneConfig cfg) {
        return new PublicHomepageSceneDTO(
                cfg.domId(),
                cfg.heading(),
                cfg.subtitle(),
                cfg.tagline(),
                cfg.description(),
                cfg.ctaLabel(),
                cfg.copyrightLine(),
                cfg.altText(),
                null, null, null, null,
                null, null, null, null, null,
                false, null, null,
                false, null, null,
                cfg.focalDesktopX(), cfg.focalDesktopY(),
                cfg.focalMobileX(), cfg.focalMobileY(),
                cfg.contentDesktopX(), cfg.contentDesktopY(),
                cfg.contentMobileX(), cfg.contentMobileY(),
                true,
                true,
                null,
                null,
                cfg.sceneIdKey(),
                cfg.custom(),
                cfg.navLabel(),
                resolvePublicCtaHref(cfg),
                resolveTone(cfg),
                null,
                null
        );
    }

    private static PublicHomepageSceneDTO toSceneDto(
            HomepageSceneConfig cfg,
            Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey,
            Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByVersionKey,
            boolean previewMode
    ) {
        HomepageMediaAssetInfo deskImg = lookupSlotMedia(cfg.desktopImageAssetId(), cfg.desktopImageVersionId(), mediaByVersionKey);
        HomepageMediaAssetInfo mobImg = lookupSlotMedia(cfg.mobileImageAssetId(), cfg.mobileImageVersionId(), mediaByVersionKey);

        boolean deskVidEligible = cfg.supportsDesktopVideo()
                && cfg.desktopVideoEnabled()
                && (previewMode
                ? (lookupSlotMedia(cfg.desktopVideoAssetId(), cfg.desktopVideoVersionId(), mediaByVersionKey) != null)
                : isSlotEligibleForPublicDelivery(cfg.desktopVideoAssetId(), cfg.desktopVideoVersionId(), HomepageMediaSlotKey.DESKTOP_VIDEO, mediaByVersionKey, rightsByVersionKey));
        HomepageMediaAssetInfo deskVid = deskVidEligible
                ? lookupSlotMedia(cfg.desktopVideoAssetId(), cfg.desktopVideoVersionId(), mediaByVersionKey)
                : null;

        boolean mobVidEligible = cfg.supportsMobileVideo()
                && cfg.mobileVideoEnabled()
                && (previewMode
                ? (lookupSlotMedia(cfg.mobileVideoAssetId(), cfg.mobileVideoVersionId(), mediaByVersionKey) != null)
                : isSlotEligibleForPublicDelivery(cfg.mobileVideoAssetId(), cfg.mobileVideoVersionId(), HomepageMediaSlotKey.MOBILE_VIDEO, mediaByVersionKey, rightsByVersionKey));
        HomepageMediaAssetInfo mobVid = mobVidEligible
                ? lookupSlotMedia(cfg.mobileVideoAssetId(), cfg.mobileVideoVersionId(), mediaByVersionKey)
                : null;

        return new PublicHomepageSceneDTO(
                cfg.domId(),
                cfg.heading(),
                cfg.subtitle(),
                cfg.tagline(),
                cfg.description(),
                cfg.ctaLabel(),
                cfg.copyrightLine(),
                cfg.altText(),
                deskImg != null && deskImg.pinnedVersionExists() ? deskImg.publicDeliveryUrl() : null,
                cfg.desktopImageVersionId(),
                null,
                null,
                mobImg != null && mobImg.pinnedVersionExists() ? mobImg.publicDeliveryUrl() : null,
                null,
                cfg.mobileImageVersionId(),
                null,
                null,
                deskVidEligible && deskVid != null && deskVid.publicDeliveryUrl() != null,
                deskVid != null ? deskVid.publicDeliveryUrl() : null,
                deskVidEligible ? cfg.desktopVideoVersionId() : null,
                mobVidEligible && mobVid != null && mobVid.publicDeliveryUrl() != null,
                mobVid != null ? mobVid.publicDeliveryUrl() : null,
                mobVidEligible ? cfg.mobileVideoVersionId() : null,
                cfg.focalDesktopX(),
                cfg.focalDesktopY(),
                cfg.focalMobileX(),
                cfg.focalMobileY(),
                cfg.contentDesktopX(),
                cfg.contentDesktopY(),
                cfg.contentMobileX(),
                cfg.contentMobileY(),
                cfg.isDesktopContentDefault(),
                cfg.isMobileContentDefault(),
                toTypographyDto(cfg.effectiveDesktopTypography()),
                toTypographyDto(cfg.effectiveMobileTypography()),
                cfg.sceneIdKey(),
                cfg.custom(),
                cfg.navLabel(),
                resolvePublicCtaHref(cfg),
                resolveTone(cfg),
                toMotionDto(cfg.effectiveDesktopMotion()),
                toMotionDto(cfg.effectiveMobileMotion()),
                cfg.supportsScrim() ? toScrimDto(cfg.scrimDesktop()) : null,
                cfg.supportsScrim() ? toScrimDto(cfg.scrimMobile()) : null,
                cfg.supportsTextBackdrop() ? toTextBackdropDto(cfg.textBackdropDesktop()) : null,
                cfg.supportsTextBackdrop() ? toTextBackdropDto(cfg.textBackdropMobile()) : null
        );
    }

    private static String resolvePublicCtaHref(HomepageSceneConfig cfg) {
        if (!cfg.custom()) {
            return HomepageDestinationRegistry.defaultCoreHref(cfg.sceneKey());
        }
        return HomepageDestinationRegistry.resolvePublicHref(cfg.ctaDestination());
    }

    private static String resolveTone(HomepageSceneConfig cfg) {
        HomepageSceneKey core = cfg.sceneKey();
        if (core == HomepageSceneKey.HERO || core == HomepageSceneKey.NOVEL) {
            return "light";
        }
        return "dark";
    }

    public static PublicHomepageTypographyDTO toTypographyDto(HomepageTypographyConfig cfg) {
        if (cfg == null || cfg.isAllDefault()) {
            return null;
        }
        HomepageTypographyConfig n = cfg.normalized();
        return new PublicHomepageTypographyDTO(
                n.fontFamily() != null ? HomepageFontFamily.valueOf(n.fontFamily()) : null,
                n.headingScale(),
                n.subtitleScale(),
                n.descriptionScale(),
                n.fontWeight() != null ? HomepageFontWeight.valueOf(n.fontWeight()) : null,
                n.textColor(),
                n.textAlign() != null ? HomepageTextAlign.valueOf(n.textAlign()) : null
        );
    }

    public static PublicHomepageScrimDTO toScrimDto(HomepageScrimConfig cfg) {
        if (cfg == null) {
            return null;
        }
        HomepageScrimConfig n = cfg.normalized();
        return new PublicHomepageScrimDTO(
                n.enabled(),
                n.color(),
                n.opacityPercent(),
                n.anchor(),
                n.heightPercent(),
                n.softnessPercent(),
                n.offsetPercent()
        );
    }

    public static PublicHomepageTextBackdropDTO toTextBackdropDto(HomepageTextBackdropConfig cfg) {
        if (cfg == null) {
            return null;
        }
        HomepageTextBackdropConfig n = cfg.normalized();
        return new PublicHomepageTextBackdropDTO(
                n.enabled(),
                n.color(),
                n.opacityPercent(),
                n.softnessPercent(),
                n.extentPercent()
        );
    }

    public static PublicHomepageTextMotionDTO toMotionDto(HomepageTextMotionConfig cfg) {
        if (cfg == null) {
            return null;
        }
        HomepageTextMotionConfig n = cfg.normalized();
        return new PublicHomepageTextMotionDTO(
                HomepageMotionPreset.valueOf(n.preset()),
                n.durationMs() != null ? n.durationMs() : HomepageTextMotionConfig.DEFAULT_DURATION_MS,
                n.delayMs() != null ? n.delayMs() : HomepageTextMotionConfig.DEFAULT_DELAY_MS,
                n.distancePx() != null ? n.distancePx() : HomepageTextMotionConfig.DEFAULT_DISTANCE_PX,
                HomepageMotionEasing.valueOf(n.easing()),
                HomepageMotionReplayMode.valueOf(n.replayMode())
        );
    }
}
