package com.universe.media.contracts.exceptions;

import java.util.UUID;

/**
 * Thrown fail-closed inside Hybrid HLS packaging request admission when an authoritative
 * consumer-owned candidate fence rejects or defers enqueueing a packaging job
 * (for example, when a staged replacement was concurrently cancelled, superseded, or disabled).
 */
public class MediaCandidatePackagingFencedException extends RuntimeException {

    private final UUID videoMediaAssetId;
    private final UUID packagingJobId;
    private final boolean deferred;

    public MediaCandidatePackagingFencedException(
            UUID videoMediaAssetId,
            UUID packagingJobId,
            boolean deferred,
            String message
    ) {
        super(message);
        this.videoMediaAssetId = videoMediaAssetId;
        this.packagingJobId = packagingJobId;
        this.deferred = deferred;
    }

    public UUID getVideoMediaAssetId() {
        return videoMediaAssetId;
    }

    public UUID getPackagingJobId() {
        return packagingJobId;
    }

    public boolean isDeferred() {
        return deferred;
    }
}
