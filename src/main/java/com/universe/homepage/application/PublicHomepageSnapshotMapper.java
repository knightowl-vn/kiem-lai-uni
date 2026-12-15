package com.universe.homepage.application;

import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.contracts.dto.HomepageFontFamily;
import com.universe.homepage.contracts.dto.HomepageFontWeight;
import com.universe.homepage.contracts.dto.HomepageTextAlign;
import com.universe.homepage.contracts.dto.PublicHomepageSceneDTO;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.contracts.dto.PublicHomepageTypographyDTO;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageMediaEligibilitySnapshot;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageTypographyConfig;

import java.util.Map;
import java.util.UUID;

/**
 * Pure mapper assembling immutable {@link PublicHomepageSnapshotDTO} from exact pinned media versions
 * or built-in HOME04 defaults.
 */
public final class PublicHomepageSnapshotMapper {

    private PublicHomepageSnapshotMapper() {
    }

    public static PublicHomepageSnapshotDTO builtInDefaultsSnapshot() {
        HomepageConfigurationPayload defaults = HomepageDefaultsFactory.defaultPayload();
        return new PublicHomepageSnapshotDTO(
                null,
                0,
                true,
                toDefaultSceneDto(defaults.scene(HomepageSceneKey.HERO)),
                toDefaultSceneDto(defaults.scene(HomepageSceneKey.NOVEL)),
                toDefaultSceneDto(defaults.scene(HomepageSceneKey.SCREEN)),
                toDefaultSceneDto(defaults.scene(HomepageSceneKey.WIKI)),
                toDefaultSceneDto(defaults.scene(HomepageSceneKey.COMMUNITY)),
                toDefaultSceneDto(defaults.scene(HomepageSceneKey.FOOTER))
        );
    }

    /**
     * Maps a published revision to {@link PublicHomepageSnapshotDTO} resolving every slot by its exact
     * pinned {@link HomepageAssetVersionKey}.
     *
     * <p>If any required pinned image version is missing, revoked, or lost public eligibility,
     * fails closed to {@link #builtInDefaultsSnapshot()} so ineligible or wrong-version media is never served.
     */
    public static PublicHomepageSnapshotDTO toPublishedSnapshotOrSafeDefaultByVersion(
            HomepageRevision revision,
            Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey,
            Map<UUID, HomepageRightsStatus> rightsById
    ) {
        if (revision == null || revision.payload() == null) {
            return builtInDefaultsSnapshot();
        }
        HomepageConfigurationPayload payload = revision.payload();
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> safeMedia =
                mediaByVersionKey == null ? Map.of() : mediaByVersionKey;
        Map<UUID, HomepageRightsStatus> safeRights = rightsById == null ? Map.of() : rightsById;

        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig cfg = payload.scene(key);
            if (!isSlotEligibleForPublicDelivery(cfg.desktopImageAssetId(), cfg.desktopImageVersionId(), HomepageMediaSlotKey.DESKTOP_IMAGE, safeMedia, safeRights)
                    || !isSlotEligibleForPublicDelivery(cfg.mobileImageAssetId(), cfg.mobileImageVersionId(), HomepageMediaSlotKey.MOBILE_IMAGE, safeMedia, safeRights)) {
                return builtInDefaultsSnapshot();
            }
        }

        return new PublicHomepageSnapshotDTO(
                revision.id(),
                revision.revisionNumber(),
                false,
                toSceneDto(payload.scene(HomepageSceneKey.HERO), safeMedia, safeRights, false),
                toSceneDto(payload.scene(HomepageSceneKey.NOVEL), safeMedia, safeRights, false),
                toSceneDto(payload.scene(HomepageSceneKey.SCREEN), safeMedia, safeRights, false),
                toSceneDto(payload.scene(HomepageSceneKey.WIKI), safeMedia, safeRights, false),
                toSceneDto(payload.scene(HomepageSceneKey.COMMUNITY), safeMedia, safeRights, false),
                toSceneDto(payload.scene(HomepageSceneKey.FOOTER), safeMedia, safeRights, false)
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
            Map<UUID, HomepageRightsStatus> rightsById
    ) {
        HomepageConfigurationPayload effective = payload != null ? payload : HomepageDefaultsFactory.defaultPayload();
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> safeMedia =
                mediaByVersionKey == null ? Map.of() : mediaByVersionKey;
        Map<UUID, HomepageRightsStatus> safeRights = rightsById == null ? Map.of() : rightsById;
        return new PublicHomepageSnapshotDTO(
                revisionId,
                revisionNumber,
                revisionId == null,
                toSceneDto(effective.scene(HomepageSceneKey.HERO), safeMedia, safeRights, true),
                toSceneDto(effective.scene(HomepageSceneKey.NOVEL), safeMedia, safeRights, true),
                toSceneDto(effective.scene(HomepageSceneKey.SCREEN), safeMedia, safeRights, true),
                toSceneDto(effective.scene(HomepageSceneKey.WIKI), safeMedia, safeRights, true),
                toSceneDto(effective.scene(HomepageSceneKey.COMMUNITY), safeMedia, safeRights, true),
                toSceneDto(effective.scene(HomepageSceneKey.FOOTER), safeMedia, safeRights, true)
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
            Map<UUID, HomepageRightsStatus> rightsById
    ) {
        if (assetId == null || versionId == null) {
            return false;
        }
        HomepageMediaAssetInfo info = lookupSlotMedia(assetId, versionId, mediaByVersionKey);
        if (info == null) {
            return false;
        }
        HomepageRightsStatus rights = rightsById.getOrDefault(assetId, HomepageRightsStatus.PENDING_RIGHTS);
        HomepageMediaEligibilitySnapshot snap = info.toEligibilitySnapshot(rights);
        return snap.isEligibleForSlot(slotKey, versionId);
    }

    private static PublicHomepageSceneDTO toDefaultSceneDto(HomepageSceneConfig cfg) {
        return new PublicHomepageSceneDTO(
                cfg.sceneKey().domId(),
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
                null
        );
    }

    private static PublicHomepageSceneDTO toSceneDto(
            HomepageSceneConfig cfg,
            Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey,
            Map<UUID, HomepageRightsStatus> rightsById,
            boolean previewMode
    ) {
        HomepageMediaAssetInfo deskImg = lookupSlotMedia(cfg.desktopImageAssetId(), cfg.desktopImageVersionId(), mediaByVersionKey);
        HomepageMediaAssetInfo mobImg = lookupSlotMedia(cfg.mobileImageAssetId(), cfg.mobileImageVersionId(), mediaByVersionKey);

        boolean deskVidEligible = cfg.sceneKey().supportsDesktopVideo()
                && cfg.desktopVideoEnabled()
                && (previewMode
                ? (lookupSlotMedia(cfg.desktopVideoAssetId(), cfg.desktopVideoVersionId(), mediaByVersionKey) != null)
                : isSlotEligibleForPublicDelivery(cfg.desktopVideoAssetId(), cfg.desktopVideoVersionId(), HomepageMediaSlotKey.DESKTOP_VIDEO, mediaByVersionKey, rightsById));
        HomepageMediaAssetInfo deskVid = deskVidEligible
                ? lookupSlotMedia(cfg.desktopVideoAssetId(), cfg.desktopVideoVersionId(), mediaByVersionKey)
                : null;

        boolean mobVidEligible = cfg.sceneKey().supportsMobileVideo()
                && cfg.mobileVideoEnabled()
                && (previewMode
                ? (lookupSlotMedia(cfg.mobileVideoAssetId(), cfg.mobileVideoVersionId(), mediaByVersionKey) != null)
                : isSlotEligibleForPublicDelivery(cfg.mobileVideoAssetId(), cfg.mobileVideoVersionId(), HomepageMediaSlotKey.MOBILE_VIDEO, mediaByVersionKey, rightsById));
        HomepageMediaAssetInfo mobVid = mobVidEligible
                ? lookupSlotMedia(cfg.mobileVideoAssetId(), cfg.mobileVideoVersionId(), mediaByVersionKey)
                : null;

        return new PublicHomepageSceneDTO(
                cfg.sceneKey().domId(),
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
                toTypographyDto(cfg.effectiveMobileTypography())
        );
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
}
