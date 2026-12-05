package com.universe.media.contracts.dto;

import java.time.Instant;
import java.util.UUID;

public record HlsTrackTransitionRequestDTO(
        UUID trackId,
        UUID entryId,
        UUID audioAssetId,
        int sourceVersionNumber,
        String targetAccessMode,
        long newRevocationEpoch,
        Instant requestedAt,
        String idempotencyKey,
        UUID expectedSourcePackageId,
        boolean deferSourceSupersession,
        boolean trackPublishedPublic
) {
    public HlsTrackTransitionRequestDTO(
            UUID trackId,
            UUID entryId,
            UUID audioAssetId,
            int sourceVersionNumber,
            String targetAccessMode,
            long newRevocationEpoch,
            Instant requestedAt
    ) {
        this(
                trackId,
                entryId,
                audioAssetId,
                sourceVersionNumber,
                targetAccessMode,
                newRevocationEpoch,
                requestedAt,
                null,
                null,
                false,
                false
        );
    }
}
