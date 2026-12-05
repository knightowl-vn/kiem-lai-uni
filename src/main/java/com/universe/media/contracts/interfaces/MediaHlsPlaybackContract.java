package com.universe.media.contracts.interfaces;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Public Media contract for Hybrid HLS playback readiness, exact source-version-pinned master
 * playlist composition, and private audio token renewal.
 */
public interface MediaHlsPlaybackContract {

    boolean isHybridPlaybackEnabled();

    boolean evaluatePlaybackReadiness(PlaybackReadinessQuery query);

    Optional<String> composeAuthorizedMasterPlaylist(MasterPlaylistCompositionRequest request);

    Optional<IssuedAudioTokenDTO> issuePrivateAudioToken(AudioTokenIssueRequest request);

    record AudioTrackPlaybackInput(
            UUID trackId,
            UUID audioMediaAssetId,
            int audioSourceVersionNumber,
            String languageCode,
            String displayLabel,
            boolean isDefault,
            boolean entitledPrivate,
            long revocationEpoch
    ) {
    }

    record PlaybackReadinessQuery(
            UUID entryId,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            List<AudioTrackPlaybackInput> audioTracks
    ) {
    }

    record MasterPlaylistCompositionRequest(
            UUID entryId,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            UUID viewerUserId,
            List<AudioTrackPlaybackInput> audioTracks,
            Instant now
    ) {
    }

    record AudioTokenIssueRequest(
            UUID viewerUserId,
            UUID entryId,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            UUID trackId,
            UUID audioMediaAssetId,
            int audioSourceVersionNumber,
            long revocationEpoch,
            Instant now
    ) {
    }

    record IssuedAudioTokenDTO(
            UUID trackId,
            String keyId,
            Instant expiresAt,
            String workerPlaylistUrl
    ) {
        @Override
        public String toString() {
            return "IssuedAudioTokenDTO[trackId=" + trackId + ", keyId=" + keyId + ", expiresAt=" + expiresAt + "]";
        }
    }
}
