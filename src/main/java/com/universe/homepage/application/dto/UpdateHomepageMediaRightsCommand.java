package com.universe.homepage.application.dto;

import com.universe.homepage.domain.HomepageRightsStatus;

import java.util.UUID;

/**
 * Command updating Homepage public usage-rights clearance (INT-F02).
 *
 * <p>{@code PUBLIC_RIGHTS_APPROVED} MUST specify an explicit {@code mediaVersionId}.
 * Omitting {@code mediaVersionId} is permitted only for non-approval states (e.g. asset-wide {@code REVOKED}).
 */
public record UpdateHomepageMediaRightsCommand(
        UUID mediaAssetId,
        UUID mediaVersionId,
        HomepageRightsStatus rightsStatus,
        String rightsNote,
        UUID actorUserId
) {

    public UpdateHomepageMediaRightsCommand(
            UUID mediaAssetId,
            HomepageRightsStatus rightsStatus,
            String rightsNote,
            UUID actorUserId
    ) {
        this(mediaAssetId, null, rightsStatus, rightsNote, actorUserId);
    }
}
