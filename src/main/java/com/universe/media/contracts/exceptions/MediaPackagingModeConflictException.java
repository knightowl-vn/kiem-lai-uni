package com.universe.media.contracts.exceptions;

import java.util.UUID;

/**
 * Thrown fail-closed when an active HLS packaging job already exists for a source version
 * under an incompatible packaging mode (e.g., an active LEGACY job blocks a HYBRID request
 * or vice versa under {@code uq_hls_job_one_active}).
 */
public class MediaPackagingModeConflictException extends RuntimeException {

    private final UUID assetId;
    private final UUID sourceVersionId;
    private final String requestedMode;
    private final String existingActiveMode;
    private final UUID existingJobId;

    public MediaPackagingModeConflictException(
            UUID assetId,
            UUID sourceVersionId,
            String requestedMode,
            String existingActiveMode,
            UUID existingJobId,
            String message
    ) {
        super(message);
        this.assetId = assetId;
        this.sourceVersionId = sourceVersionId;
        this.requestedMode = requestedMode;
        this.existingActiveMode = existingActiveMode;
        this.existingJobId = existingJobId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public UUID getSourceVersionId() {
        return sourceVersionId;
    }

    public String getRequestedMode() {
        return requestedMode;
    }

    public String getExistingActiveMode() {
        return existingActiveMode;
    }

    public UUID getExistingJobId() {
        return existingJobId;
    }
}
