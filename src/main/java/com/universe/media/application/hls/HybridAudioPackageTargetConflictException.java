package com.universe.media.application.hls;

import java.util.UUID;

/**
 * Non-retryable fail-closed conflict thrown when publishing an {@code AUDIO_ONLY} Hybrid HLS
 * package would supersede an existing {@code READY} package bound to a different target video
 * package that is still referenced or cannot be proven safe to supersede under V101's
 * single-target {@code uq_hls_track_pkg_one_ready} schema constraint.
 */
public class HybridAudioPackageTargetConflictException extends RuntimeException {

    private final UUID audioAssetId;
    private final UUID existingPackageId;
    private final UUID existingTargetVideoPackageId;
    private final UUID requestedTargetVideoPackageId;

    public HybridAudioPackageTargetConflictException(
            UUID audioAssetId,
            UUID existingPackageId,
            UUID existingTargetVideoPackageId,
            UUID requestedTargetVideoPackageId,
            String message
    ) {
        super(message);
        this.audioAssetId = audioAssetId;
        this.existingPackageId = existingPackageId;
        this.existingTargetVideoPackageId = existingTargetVideoPackageId;
        this.requestedTargetVideoPackageId = requestedTargetVideoPackageId;
    }

    public UUID getAudioAssetId() {
        return audioAssetId;
    }

    public UUID getExistingPackageId() {
        return existingPackageId;
    }

    public UUID getExistingTargetVideoPackageId() {
        return existingTargetVideoPackageId;
    }

    public UUID getRequestedTargetVideoPackageId() {
        return requestedTargetVideoPackageId;
    }
}
