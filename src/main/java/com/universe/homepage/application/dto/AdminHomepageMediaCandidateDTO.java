package com.universe.homepage.application.dto;

import java.util.UUID;

public record AdminHomepageMediaCandidateDTO(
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
        boolean protectedMediaSource,
        String rightsStatus,
        boolean publishEligible
) {
}
