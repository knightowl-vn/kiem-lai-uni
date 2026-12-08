package com.universe.screen.application.ports;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

public interface ScreenHybridPlaybackPort {

    boolean isHybridPlaybackEnabled();

    default boolean evaluatePlaybackReadiness(
            UUID entryId,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            List<EntitledAudioTrackInput> audioTracks
    ) {
        return false;
    }

    default boolean supportsBatchPublicPlaybackReadiness() {
        return false;
    }

    default Set<UUID> evaluateBatchPublicPlaybackReadiness(List<BatchPlaybackReadinessInput> inputs) {
        if (inputs == null || inputs.isEmpty() || !isHybridPlaybackEnabled()) {
            return Set.of();
        }
        Set<UUID> readyIds = new LinkedHashSet<>();
        for (BatchPlaybackReadinessInput input : inputs) {
            if (input != null && input.entryId() != null && evaluatePlaybackReadiness(
                    input.entryId(),
                    input.videoMediaAssetId(),
                    input.videoSourceVersionNumber(),
                    input.audioTracks()
            )) {
                readyIds.add(input.entryId());
            }
        }
        return readyIds;
    }

    record BatchPlaybackReadinessInput(
            UUID entryId,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            List<EntitledAudioTrackInput> audioTracks
    ) {
    }

    Optional<String> composeAuthorizedMasterPlaylist(
            UUID entryId,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            UUID viewerUserId,
            List<EntitledAudioTrackInput> audioTracks,
            Instant now
    );

    Optional<IssuedPrivateAudioToken> issuePrivateAudioToken(
            UUID viewerUserId,
            UUID entryId,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            UUID trackId,
            UUID audioMediaAssetId,
            int audioSourceVersionNumber,
            long revocationEpoch,
            Instant now
    );

    record EntitledAudioTrackInput(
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

    record IssuedPrivateAudioToken(
            UUID trackId,
            String keyId,
            Instant expiresAt,
            String workerPlaylistUrl
    ) {
    }
}
