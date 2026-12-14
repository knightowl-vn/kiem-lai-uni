package com.universe.media.contracts.interfaces;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Public Media contract for Hybrid HLS playback readiness, exact source-version-pinned master
 * playlist composition, and private audio token renewal.
 */
public interface MediaHlsPlaybackContract {

    boolean isHybridPlaybackEnabled();

    boolean evaluatePlaybackReadiness(PlaybackReadinessQuery query);

    /**
     * Evaluates public Hybrid HLS playback readiness for multiple entries in bounded batched
     * queries (eliminating N+1 package lookups on Public Title Detail; CP03-R3).
     * Returns the set of {@code entryId}s that have a pinned READY {@code VIDEO_ONLY} package
     * with valid variants AND at least one compatible pinned READY {@code AUDIO_ONLY} package.
     */
    default Set<UUID> evaluateBatchPublicPlaybackReadiness(List<PlaybackReadinessQuery> queries) {
        if (queries == null || queries.isEmpty() || !isHybridPlaybackEnabled()) {
            return Set.of();
        }
        Set<UUID> readyEntryIds = new LinkedHashSet<>();
        for (PlaybackReadinessQuery query : queries) {
            if (query != null && query.entryId() != null && evaluatePlaybackReadiness(query)) {
                readyEntryIds.add(query.entryId());
            }
        }
        return readyEntryIds;
    }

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
