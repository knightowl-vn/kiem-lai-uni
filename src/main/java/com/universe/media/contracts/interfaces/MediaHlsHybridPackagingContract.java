package com.universe.media.contracts.interfaces;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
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

    /**
     * Durable preallocated-job-ID Hybrid packaging admission and terminal-job reconciliation (CP04-B B4).
     * Reconciles cleanly by {@code preallocatedJobId} primary key even if the job already reached
     * {@code SUCCEEDED}, {@code FAILED}, or {@code CANCELLED}.
     */
    default HybridPackagingRequestResultDTO requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
    ) {
        return requestHybridPackaging(videoMediaAssetId, expectedAudioTracks);
    }

    /**
     * Read-only lookup of a specific packaging job by durable primary key (including terminal states).
     */
    default Optional<PackagingJobSnapshotDTO> findPackagingJobById(UUID jobId) {
        return Optional.empty();
    }

    /**
     * Best-effort cancellation of active packaging jobs/attempts for a cancelled candidate video asset.
     */
    default void cancelPackagingForAsset(UUID videoMediaAssetId, String reason) {
        // default no-op for legacy stubs
    }

    HybridPackagingStatusDTO getHybridPackagingStatus(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
    );

    /**
     * Locking current-read ({@code LOCK IN SHARE MODE}) status snapshot for authoritative under-lock
     * publication and cutover readiness checks inside an active transaction.
     */
    default HybridPackagingStatusDTO getHybridPackagingStatusForShare(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
    ) {
        return getHybridPackagingStatus(videoMediaAssetId, expectedAudioTracks);
    }

    record PackagingJobSnapshotDTO(
            UUID jobId,
            UUID videoMediaAssetId,
            int sourceVersionNumber,
            String packagingMode,
            String status,
            int attemptCount,
            int maxAttempts,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt
    ) {
    }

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
