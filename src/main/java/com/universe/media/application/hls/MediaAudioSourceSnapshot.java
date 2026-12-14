package com.universe.media.application.hls;

import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;

import java.util.Objects;
import java.util.UUID;

/**
 * Immutable validated metadata snapshot identifying the exact authoritative source AUDIO
 * version bound to a Hybrid HLS {@code AUDIO_ONLY} packaging step.
 */
public record MediaAudioSourceSnapshot(
        UUID assetId,
        UUID sourceVersionId,
        int sourceVersionNumber,
        MediaVisibility visibility,
        StorageProviderId storageProviderId,
        StorageKey storageKey,
        ContentHash expectedContentHash,
        ContentHashStatus contentHashStatus,
        long expectedSizeBytes,
        MimeType mimeType
) {

    public MediaAudioSourceSnapshot {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        Objects.requireNonNull(sourceVersionId, "sourceVersionId cannot be null.");
        if (sourceVersionNumber < 1) {
            throw new IllegalArgumentException("sourceVersionNumber must be >= 1, got: " + sourceVersionNumber);
        }
        Objects.requireNonNull(visibility, "visibility cannot be null.");
        Objects.requireNonNull(storageProviderId, "storageProviderId cannot be null.");
        Objects.requireNonNull(storageKey, "storageKey cannot be null.");
        Objects.requireNonNull(expectedContentHash, "expectedContentHash cannot be null.");
        if (expectedSizeBytes <= 0L) {
            throw new IllegalArgumentException("expectedSizeBytes must be > 0, got: " + expectedSizeBytes);
        }
        Objects.requireNonNull(mimeType, "mimeType cannot be null.");
    }

    public MediaVideoSourceSnapshot toDownloadMetadataSnapshot() {
        return new MediaVideoSourceSnapshot(
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                storageProviderId,
                storageKey,
                expectedContentHash,
                contentHashStatus,
                expectedSizeBytes,
                mimeType
        );
    }
}
