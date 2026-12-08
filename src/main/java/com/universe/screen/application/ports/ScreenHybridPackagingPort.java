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

    HybridPackagingStatusView getHybridPackagingStatus(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks
    );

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
            boolean hasUnpublishedPublicAudio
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
                    false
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
                    hasUnpublishedPublicAudio
            );
        }
    }
}
