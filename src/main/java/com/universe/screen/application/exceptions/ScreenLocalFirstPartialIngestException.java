package com.universe.screen.application.exceptions;

import java.util.UUID;

/**
 * Thrown when a multi-step Local-First ingest or dubbed-audio workflow fails AFTER one or more
 * bounded database mutations have already committed.
 *
 * <p>Carries truthful partial-completion metadata so the Admin UI can refresh authoritative
 * server state immediately and guide safe resumable retry without ever deleting source files
 * or remote packages as compensation.
 */
public class ScreenLocalFirstPartialIngestException extends RuntimeException {

    private final String failedStage;
    private final boolean videoAttached;
    private final UUID videoMediaAssetId;
    private final boolean originalAudioAttached;
    private final boolean dubbedAudioAttached;
    private final boolean packagingEnqueued;
    private final boolean recoverableByRetry;

    public ScreenLocalFirstPartialIngestException(
            String failedStage,
            boolean videoAttached,
            UUID videoMediaAssetId,
            boolean originalAudioAttached,
            boolean dubbedAudioAttached,
            boolean packagingEnqueued,
            boolean recoverableByRetry,
            String message,
            Throwable cause
    ) {
        super(message, cause);
        this.failedStage = failedStage;
        this.videoAttached = videoAttached;
        this.videoMediaAssetId = videoMediaAssetId;
        this.originalAudioAttached = originalAudioAttached;
        this.dubbedAudioAttached = dubbedAudioAttached;
        this.packagingEnqueued = packagingEnqueued;
        this.recoverableByRetry = recoverableByRetry;
    }

    public String getFailedStage() {
        return failedStage;
    }

    public boolean isVideoAttached() {
        return videoAttached;
    }

    public UUID getVideoMediaAssetId() {
        return videoMediaAssetId;
    }

    public boolean isOriginalAudioAttached() {
        return originalAudioAttached;
    }

    public boolean isDubbedAudioAttached() {
        return dubbedAudioAttached;
    }

    public boolean isPackagingEnqueued() {
        return packagingEnqueued;
    }

    public boolean isRecoverableByRetry() {
        return recoverableByRetry;
    }
}
