package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.AudioTokenIssueRequest;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.AudioTrackPlaybackInput;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.MasterPlaylistCompositionRequest;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract.PlaybackReadinessQuery;
import com.universe.screen.application.ports.ScreenHybridPlaybackPort;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Component
public class ScreenHybridPlaybackAdapter implements ScreenHybridPlaybackPort {

    private final MediaHlsPlaybackContract playbackContract;

    public ScreenHybridPlaybackAdapter(MediaHlsPlaybackContract playbackContract) {
        this.playbackContract = Objects.requireNonNull(playbackContract, "playbackContract cannot be null.");
    }

    @Override
    public boolean isHybridPlaybackEnabled() {
        return playbackContract.isHybridPlaybackEnabled();
    }

    @Override
    public boolean evaluatePlaybackReadiness(
            UUID entryId,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            List<EntitledAudioTrackInput> audioTracks
    ) {
        return playbackContract.evaluatePlaybackReadiness(
                new PlaybackReadinessQuery(entryId, videoMediaAssetId, videoSourceVersionNumber, mapTracks(audioTracks))
        );
    }

    @Override
    public boolean supportsBatchPublicPlaybackReadiness() {
        return true;
    }

    @Override
    public Set<UUID> evaluateBatchPublicPlaybackReadiness(List<BatchPlaybackReadinessInput> inputs) {
        if (inputs == null || inputs.isEmpty()) {
            return Set.of();
        }
        List<PlaybackReadinessQuery> queries = inputs.stream()
                .filter(Objects::nonNull)
                .map(i -> new PlaybackReadinessQuery(
                        i.entryId(),
                        i.videoMediaAssetId(),
                        i.videoSourceVersionNumber(),
                        mapTracks(i.audioTracks())
                ))
                .toList();
        return playbackContract.evaluateBatchPublicPlaybackReadiness(queries);
    }

    @Override
    public Optional<String> composeAuthorizedMasterPlaylist(
            UUID entryId,
            UUID videoMediaAssetId,
            int videoSourceVersionNumber,
            UUID viewerUserId,
            List<EntitledAudioTrackInput> audioTracks,
            Instant now
    ) {
        return playbackContract.composeAuthorizedMasterPlaylist(
                new MasterPlaylistCompositionRequest(
                        entryId,
                        videoMediaAssetId,
                        videoSourceVersionNumber,
                        viewerUserId,
                        mapTracks(audioTracks),
                        now
                )
        );
    }

    @Override
    public Optional<IssuedPrivateAudioToken> issuePrivateAudioToken(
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
        return playbackContract.issuePrivateAudioToken(
                new AudioTokenIssueRequest(
                        viewerUserId,
                        entryId,
                        videoMediaAssetId,
                        videoSourceVersionNumber,
                        trackId,
                        audioMediaAssetId,
                        audioSourceVersionNumber,
                        revocationEpoch,
                        now
                )
        ).map(dto -> new IssuedPrivateAudioToken(
                dto.trackId(),
                dto.keyId(),
                dto.expiresAt(),
                dto.workerPlaylistUrl()
        ));
    }

    private static List<AudioTrackPlaybackInput> mapTracks(List<EntitledAudioTrackInput> audioTracks) {
        return audioTracks.stream()
                .map(t -> new AudioTrackPlaybackInput(
                        t.trackId(),
                        t.audioMediaAssetId(),
                        t.audioSourceVersionNumber(),
                        t.languageCode(),
                        t.displayLabel(),
                        t.isDefault(),
                        t.entitledPrivate(),
                        t.revocationEpoch()
                ))
                .toList();
    }
}
