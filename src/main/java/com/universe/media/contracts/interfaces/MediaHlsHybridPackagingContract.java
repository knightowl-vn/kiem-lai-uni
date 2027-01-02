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
     * Requests asynchronous Hybrid HLS packaging with optional explicit canonical video renditions
     * ({@code null} preserves legacy auto-ladder; non-null list must contain 1..3 valid tiers from
     * {@code 2160p, 1080p, 720p}).
     */
    default HybridPackagingRequestResultDTO requestHybridPackaging(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            List<String> requestedVideoRenditions
    ) {
        return requestHybridPackaging(videoMediaAssetId, expectedAudioTracks);
    }

    /**
     * Requests asynchronous Hybrid HLS packaging with optional explicit canonical video renditions
     * and optional explicit encoding profile ({@code efficient-h264-v1} or {@code compat-h264-v1};
     * {@code null}/blank preserves the configured backend default for backward compatibility).
     */
    default HybridPackagingRequestResultDTO requestHybridPackaging(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        return requestHybridPackaging(videoMediaAssetId, expectedAudioTracks, requestedVideoRenditions);
    }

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
     * Durable preallocated-job-ID Hybrid packaging admission with optional explicit video renditions (CP06-A).
     */
    default HybridPackagingRequestResultDTO requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            List<String> requestedVideoRenditions
    ) {
        return requestHybridPackagingWithJobId(preallocatedJobId, videoMediaAssetId, expectedAudioTracks);
    }

    /**
     * Durable preallocated-job-ID Hybrid packaging admission with optional explicit video renditions
     * and optional explicit encoding profile ({@code efficient-h264-v1} or {@code compat-h264-v1}).
     */
    default HybridPackagingRequestResultDTO requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        return requestHybridPackagingWithJobId(
                preallocatedJobId, videoMediaAssetId, expectedAudioTracks, requestedVideoRenditions
        );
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

    /**
     * Cancels ONLY the exact packaging job identified by {@code jobId} on {@code videoMediaAssetId}
     * under Global Lock Order ({@code MediaAsset -> Job}) without affecting any other job or healthy
     * {@code READY} package on the same asset.
     */
    default boolean cancelExactPackagingJob(UUID videoMediaAssetId, UUID jobId, String reason) {
        return false;
    }

    /**
     * Pre-locks T2 {@code media_video_packaging_jobs} for {@code videoMediaAssetId} in {@code id ASC}
     * order inside an already-active transaction holding T1 {@code MediaAsset FOR UPDATE}, preserving
     * Global Lock Order ({@code T1 -> T2 -> T3/T4 -> ... -> T7}) before consumer archive/detach/replace.
     */
    default void preLockPackagingJobsForAssetInCurrentTransaction(UUID videoMediaAssetId) {
        // default no-op for legacy stubs
    }

    /**
     * Cancels active {@code PENDING}/{@code LEASED} packaging jobs and abandons in-flight
     * {@code PROCESSING} packages for {@code videoMediaAssetId} inside the current transaction
     * without superseding healthy {@code READY} packages.
     */
    default void cancelActivePackagingJobsForAssetInCurrentTransaction(UUID videoMediaAssetId, String reason) {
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

    record PackagingTierProgressDTO(
            String id,
            Integer completedSegments,
            int uploadedSegments,
            String state
    ) {
    }

    record PackagingProgressDTO(
            String phase,
            Integer overallPercent,
            Integer encodePercent,
            Double encodedSeconds,
            Double totalDurationSeconds,
            Double encodeSpeed,
            Double encodeFps,
            Long etaSeconds,
            List<String> requestedRenditions,
            List<PackagingTierProgressDTO> tiers,
            int uploadedFiles,
            long uploadedBytes,
            int spoolPendingFiles,
            long spoolPendingBytes,
            int inFlightUploads,
            boolean sourceFenced,
            Long updatedAtEpochMs,
            Long encodeProgressUpdatedAtEpochMs,
            String detailStage,
            boolean checkpointRetained,
            String failedPhase
    ) {
        public PackagingProgressDTO(
                String phase,
                Integer overallPercent,
                Integer encodePercent,
                Double encodedSeconds,
                Double totalDurationSeconds,
                Double encodeSpeed,
                Double encodeFps,
                Long etaSeconds,
                List<String> requestedRenditions,
                List<PackagingTierProgressDTO> tiers,
                int uploadedFiles,
                long uploadedBytes,
                int spoolPendingFiles,
                long spoolPendingBytes,
                int inFlightUploads,
                boolean sourceFenced,
                Long updatedAtEpochMs,
                Long encodeProgressUpdatedAtEpochMs
        ) {
            this(
                    phase, overallPercent, encodePercent, encodedSeconds, totalDurationSeconds,
                    encodeSpeed, encodeFps, etaSeconds, requestedRenditions, tiers,
                    uploadedFiles, uploadedBytes, spoolPendingFiles, spoolPendingBytes,
                    inFlightUploads, sourceFenced, updatedAtEpochMs, encodeProgressUpdatedAtEpochMs,
                    null, false, null
            );
        }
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
            Instant completedAt,
            List<String> requestedVideoRenditions,
            Instant heartbeatAt,
            Instant leaseExpiresAt,
            PackagingProgressDTO progress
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
            boolean hybridPlaybackArtifactsReady,
            List<String> latestJobRequestedRenditions,
            List<String> readyVideoRenditions,
            String readyVideoBasePrefix,
            Instant latestJobHeartbeatAt,
            Instant latestJobLeaseExpiresAt,
            PackagingProgressDTO latestJobProgress
    ) {
        public HybridPackagingStatusDTO(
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
            this(
                    videoMediaAssetId,
                    currentVideoVersionNumber,
                    videoOnlyReady,
                    readyVideoPackageId,
                    latestJobId,
                    latestJobStatus,
                    latestJobAttemptCount,
                    latestJobMaxAttempts,
                    latestJobLastError,
                    latestJobUpdatedAt,
                    audioTracks,
                    hybridPlaybackArtifactsReady,
                    null,
                    List.of(),
                    null,
                    null,
                    null,
                    null
            );
        }
    }
}
