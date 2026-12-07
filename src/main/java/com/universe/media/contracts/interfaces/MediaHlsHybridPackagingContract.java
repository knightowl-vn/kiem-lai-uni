package com.universe.media.contracts.interfaces;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Public cross-module contract for requesting asynchronous Hybrid HLS packaging and
 * inspecting durable job and typed package readiness status without invoking FFmpeg
 * inside HTTP requests or exposing Media persistence internals.
 */
public interface MediaHlsHybridPackagingContract {

    HybridPackagingRequestResultDTO requestHybridPackaging(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
    );

    HybridPackagingStatusDTO getHybridPackagingStatus(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
    );

    record ExpectedAudioTrackDTO(
            UUID audioMediaAssetId,
            String accessMode
    ) {
        public ExpectedAudioTrackDTO {
            Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
            if (accessMode == null || accessMode.isBlank()) {
                throw new IllegalArgumentException("accessMode cannot be blank.");
            }
            String normalized = accessMode.trim().toUpperCase(Locale.ROOT);
            if (!"PUBLIC".equals(normalized) && !"PRIVATE".equals(normalized)) {
                throw new IllegalArgumentException("Unsupported logical accessMode: " + accessMode);
            }
            accessMode = normalized;
        }
    }

    enum PackagingRequestOutcome {
        ENQUEUED,
        REUSED_ACTIVE_JOB,
        ALREADY_READY
    }

    record HybridPackagingRequestResultDTO(
            PackagingRequestOutcome outcome,
            UUID jobId,
            String jobStatus,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            HybridPackagingStatusDTO status
    ) {
    }

    record AudioTrackPackagingStatusDTO(
            UUID audioMediaAssetId,
            String accessMode,
            String expectedDestination,
            Integer currentAudioVersionNumber,
            boolean ready,
            boolean compatibleWithReadyVideo,
            UUID readyPackageId
    ) {
    }

    record HybridPackagingStatusDTO(
            UUID videoMediaAssetId,
            Integer currentVideoVersionNumber,
            boolean videoOnlyReady,
            UUID readyVideoPackageId,
            UUID latestJobId,
            String latestJobStatus,
            int latestJobAttemptCount,
            int latestJobMaxAttempts,
            String latestJobLastError,
            Instant latestJobUpdatedAt,
            List<AudioTrackPackagingStatusDTO> audioTracks,
            boolean hybridPlaybackArtifactsReady
    ) {
    }
}
