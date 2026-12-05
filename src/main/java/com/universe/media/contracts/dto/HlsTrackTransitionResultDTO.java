package com.universe.media.contracts.dto;

import java.util.UUID;

public record HlsTrackTransitionResultDTO(
        boolean transitioned,
        String transitionStatus,
        String requestedAccessMode,
        String resolvedDestination,
        UUID activePackageUuid,
        UUID sourcePackageId,
        String activeBasePrefix,
        String entryManifestKey,
        String entryManifestSha256,
        long totalSizeBytes,
        int objectCount,
        boolean readyPackageVerified,
        boolean priorPublicUrlsRemainAccessible,
        boolean revocationOutboxEnqueued,
        String errorCode,
        String note
) {
    public HlsTrackTransitionResultDTO(
            boolean transitioned,
            String resolvedDestination,
            UUID activePackageUuid,
            String activeBasePrefix,
            String entryManifestKey,
            String entryManifestSha256,
            long totalSizeBytes,
            int objectCount,
            boolean revocationOutboxEnqueued,
            String note
    ) {
        this(
                transitioned,
                transitioned ? "COMPLETED" : "NO_OP",
                "PRIVATE_HLS".equals(resolvedDestination) ? "PRIVATE" : "PUBLIC",
                resolvedDestination,
                activePackageUuid,
                null,
                activeBasePrefix,
                entryManifestKey,
                entryManifestSha256,
                totalSizeBytes,
                objectCount,
                activePackageUuid != null,
                "PUBLIC_HLS".equals(resolvedDestination),
                revocationOutboxEnqueued,
                null,
                note
        );
    }
}
