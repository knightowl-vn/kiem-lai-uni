package com.universe.homepage.domain;

import java.util.UUID;

/**
 * Pure domain snapshot of a media asset/version's eligibility facts evaluated during Homepage validation.
 *
 * <p>Supports historical pinned versions: a pinned immutable {@code versionId} belonging to an {@code ACTIVE}
 * and {@code PUBLIC} asset remains valid and publishable even after a newer version becomes current on the asset.
 */
public record HomepageMediaEligibilitySnapshot(
        UUID assetId,
        UUID resolvedVersionId,
        boolean exists,
        boolean pinnedVersionExists,
        boolean active,
        boolean publicVisibility,
        boolean imageType,
        boolean videoType,
        boolean protectedMediaSource,
        boolean hasPublicDeliveryUrl,
        HomepageRightsStatus rightsStatus
) {

    public boolean isEligibleForSlot(HomepageMediaSlotKey slotKey, UUID pinnedVersionId) {
        if (!exists || !active || !publicVisibility || protectedMediaSource) {
            return false;
        }
        if (rightsStatus != HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED) {
            return false;
        }
        if (slotKey.isVideoSlot()) {
            if (!videoType) {
                return false;
            }
        } else {
            if (!imageType) {
                return false;
            }
        }
        if (!hasPublicDeliveryUrl) {
            return false;
        }
        if (pinnedVersionId != null) {
            return pinnedVersionExists && pinnedVersionId.equals(resolvedVersionId);
        }
        return resolvedVersionId != null;
    }
}
