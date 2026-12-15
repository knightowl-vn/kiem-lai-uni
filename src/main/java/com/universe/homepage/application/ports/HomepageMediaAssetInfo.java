package com.universe.homepage.application.ports;

import com.universe.homepage.domain.HomepageMediaEligibilitySnapshot;
import com.universe.homepage.domain.HomepageRightsStatus;

import java.util.UUID;

/**
 * Consumer-neutral media metadata projection resolved for either an exact pinned version
 * or an asset's current version (when selecting a new unpinned asset).
 */
public record HomepageMediaAssetInfo(
        UUID assetId,
        UUID currentVersionId,
        int currentVersionNumber,
        boolean pinnedVersionExists,
        String mediaType,
        String visibility,
        String status,
        String originalFilename,
        String mimeType,
        long sizeBytes,
        String publicDeliveryUrl,
        String thumbnailUrl,
        boolean protectedMediaSource
) {

    public HomepageMediaAssetInfo(
            UUID assetId,
            UUID currentVersionId,
            int currentVersionNumber,
            String mediaType,
            String visibility,
            String status,
            String originalFilename,
            String mimeType,
            long sizeBytes,
            String publicDeliveryUrl,
            String thumbnailUrl,
            boolean protectedMediaSource
    ) {
        this(
                assetId,
                currentVersionId,
                currentVersionNumber,
                currentVersionId != null,
                mediaType,
                visibility,
                status,
                originalFilename,
                mimeType,
                sizeBytes,
                publicDeliveryUrl,
                thumbnailUrl,
                protectedMediaSource
        );
    }

    public HomepageMediaEligibilitySnapshot toEligibilitySnapshot(HomepageRightsStatus rightsStatus) {
        return new HomepageMediaEligibilitySnapshot(
                assetId,
                currentVersionId,
                true,
                pinnedVersionExists,
                "ACTIVE".equals(status),
                "PUBLIC".equals(visibility),
                "IMAGE".equals(mediaType),
                "VIDEO".equals(mediaType),
                protectedMediaSource,
                publicDeliveryUrl != null && !publicDeliveryUrl.isBlank(),
                rightsStatus != null ? rightsStatus : HomepageRightsStatus.PENDING_RIGHTS
        );
    }
}
