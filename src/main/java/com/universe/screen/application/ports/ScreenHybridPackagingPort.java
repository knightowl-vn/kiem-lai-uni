package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenTrackAccessMode;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Screen-owned outbound port bridging Screen entry packaging requests and status queries
 * to Media's public Hybrid HLS packaging contract without leaking Media internal types.
 */
public interface ScreenHybridPackagingPort {

    HybridPackagingRequestOutcomeView requestHybridPackaging(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks
    );

    default HybridPackagingRequestOutcomeView requestHybridPackaging(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks,
            List<String> requestedVideoRenditions
    ) {
        return requestHybridPackaging(videoMediaAssetId, expectedAudioTracks);
    }

    default HybridPackagingRequestOutcomeView requestHybridPackaging(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        return requestHybridPackaging(videoMediaAssetId, expectedAudioTracks, requestedVideoRenditions);
    }

    default HybridPackagingRequestOutcomeView requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks
    ) {
        return requestHybridPackaging(videoMediaAssetId, expectedAudioTracks);
    }

    default HybridPackagingRequestOutcomeView requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks,
            List<String> requestedVideoRenditions
    ) {
        return requestHybridPackagingWithJobId(preallocatedJobId, videoMediaAssetId, expectedAudioTracks);
    }

    default HybridPackagingRequestOutcomeView requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        return requestHybridPackagingWithJobId(
                preallocatedJobId, videoMediaAssetId, expectedAudioTracks, requestedVideoRenditions
        );
    }

    default java.util.Optional<PackagingJobView> findPackagingJobById(UUID jobId) {
        return java.util.Optional.empty();
    }

    default void cancelPackagingForAsset(UUID videoMediaAssetId, String reason) {
        // default no-op for legacy stubs
    }

    HybridPackagingStatusView getHybridPackagingStatus(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks
    );

    default HybridPackagingStatusView getHybridPackagingStatusForShare(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks
    ) {
        return getHybridPackagingStatus(videoMediaAssetId, expectedAudioTracks);
    }

    record PackagingTierProgressView(
            String id,
            Integer completedSegments,
            int uploadedSegments,
            String state
    ) {
    }

    record PackagingProgressView(
            String phase,
            Integer overallPercent,
            Integer encodePercent,
            Double encodedSeconds,
            Double totalDurationSeconds,
            Double encodeSpeed,
            Double encodeFps,
            Long etaSeconds,
            List<String> requestedRenditions,
            List<PackagingTierProgressView> tiers,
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
        public PackagingProgressView(
                String phase,
                Integer overallPercent,
                Integer encodePercent,
                Double encodedSeconds,
                Double totalDurationSeconds,
                Double encodeSpeed,
                Double encodeFps,
                Long etaSeconds,
                List<String> requestedRenditions,
                List<PackagingTierProgressView> tiers,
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

    record PackagingJobView(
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
            PackagingProgressView progress
    ) {
        public PackagingJobView(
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
            this(
                    jobId,
                    videoMediaAssetId,
                    sourceVersionNumber,
                    packagingMode,
                    status,
                    attemptCount,
                    maxAttempts,
                    lastError,
                    createdAt,
                    updatedAt,
                    completedAt,
                    null,
                    null,
                    null,
                    null
            );
        }
    }

    record AudioTrackPackagingExpectation(
            UUID audioMediaAssetId,
            ScreenTrackAccessMode accessMode
    ) {
    }

    record HybridPackagingRequestOutcomeView(
            String outcome,
            UUID jobId,
            String jobStatus,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            HybridPackagingStatusView status
    ) {
    }

    record AudioTrackPackagingStatusView(
            UUID audioMediaAssetId,
            String accessMode,
            String expectedDestination,
            Integer currentAudioVersionNumber,
            boolean ready,
            boolean compatibleWithReadyVideo,
            UUID readyPackageId
    ) {
    }

    record HybridPackagingStatusView(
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
            List<AudioTrackPackagingStatusView> audioTracks,
            boolean hybridPlaybackArtifactsReady,
            boolean publicPlaybackReady,
            String publicReadinessReason,
            boolean hasPendingOrUnreadyOptionalPrivateAudio,
            boolean hasUnpublishedPublicAudio,
            List<String> latestJobRequestedRenditions,
            List<String> readyVideoRenditions,
            String readyVideoBasePrefix,
            Instant latestJobHeartbeatAt,
            Instant latestJobLeaseExpiresAt,
            PackagingProgressView latestJobProgress
    ) {
        public HybridPackagingStatusView(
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
                List<AudioTrackPackagingStatusView> audioTracks,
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
                    false,
                    null,
                    false,
                    false,
                    null,
                    List.of(),
                    null,
                    null,
                    null,
                    null
            );
        }

        public HybridPackagingStatusView(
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
                List<AudioTrackPackagingStatusView> audioTracks,
                boolean hybridPlaybackArtifactsReady,
                boolean publicPlaybackReady,
                String publicReadinessReason,
                boolean hasPendingOrUnreadyOptionalPrivateAudio,
                boolean hasUnpublishedPublicAudio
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
                    publicPlaybackReady,
                    publicReadinessReason,
                    hasPendingOrUnreadyOptionalPrivateAudio,
                    hasUnpublishedPublicAudio,
                    null,
                    List.of(),
                    null,
                    null,
                    null,
                    null
            );
        }

        public HybridPackagingStatusView withPublicReadiness(
                boolean publicPlaybackReady,
                String publicReadinessReason,
                boolean hasPendingOrUnreadyOptionalPrivateAudio,
                boolean hasUnpublishedPublicAudio
        ) {
            return new HybridPackagingStatusView(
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
                    publicPlaybackReady,
                    publicReadinessReason,
                    hasPendingOrUnreadyOptionalPrivateAudio,
                    hasUnpublishedPublicAudio,
                    latestJobRequestedRenditions,
                    readyVideoRenditions,
                    readyVideoBasePrefix,
                    latestJobHeartbeatAt,
                    latestJobLeaseExpiresAt,
                    latestJobProgress
            );
        }
    }
}
