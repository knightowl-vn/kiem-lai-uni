package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.ExpectedAudioTrackDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingRequestOutcome;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.PackagingFailureDisposition;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("MS08 CP06-B2 — Selectable Rendition Verification, Safe Repackaging & Master Manifest Composition")
class HlsSelectableRenditionRepackagingAndPlaybackTest {

    private static final Instant T0 = Instant.parse("2026-12-09T11:00:00Z");

    @Test
    void masterManifestComposerHandlesOneTwoAndThreeVideoVariantsCleanly() {
        HlsMasterManifestComposer composer = new HlsMasterManifestComposer();
        var publicAudio = List.of(new HlsMasterManifestComposer.AudioRendition(
                HlsStorageDestination.PUBLIC_HLS,
                "zh",
                "Âm thanh gốc",
                true,
                true,
                "https://hls.kiemlaiuni.com/objects/hls/audio/a1/v1/p1/playlist.m3u8"
        ));

        var v720 = new HlsMasterManifestComposer.VideoVariant(2_800_000L, "1280x536", "avc1.64001f", "video/720p/playlist.m3u8");
        var v1080 = new HlsMasterManifestComposer.VideoVariant(5_000_000L, "1920x804", "avc1.640028", "video/1080p/playlist.m3u8");
        var v2160 = new HlsMasterManifestComposer.VideoVariant(14_000_000L, "3840x1608", "avc1.640033", "video/2160p/playlist.m3u8");

        String oneTier = composer.composeStaticPublicMaster(
                "https://hls.kiemlaiuni.com", "objects/hls/video/v1/v1/p1/", List.of(v1080), publicAudio
        );
        assertThat(oneTier.lines().filter(l -> l.startsWith("#EXT-X-STREAM-INF:")).count()).isEqualTo(1);
        assertThat(oneTier).contains("RESOLUTION=1920x804").contains("video/1080p/playlist.m3u8");

        String twoTier = composer.composeStaticPublicMaster(
                "https://hls.kiemlaiuni.com", "objects/hls/video/v1/v1/p1/", List.of(v1080, v2160), publicAudio
        );
        assertThat(twoTier.lines().filter(l -> l.startsWith("#EXT-X-STREAM-INF:")).count()).isEqualTo(2);
        assertThat(twoTier).contains("RESOLUTION=3840x1608").contains("RESOLUTION=1920x804");

        String threeTier = composer.composeStaticPublicMaster(
                "https://hls.kiemlaiuni.com", "objects/hls/video/v1/v1/p1/", List.of(v720, v1080, v2160), publicAudio
        );
        assertThat(threeTier.lines().filter(l -> l.startsWith("#EXT-X-STREAM-INF:")).count()).isEqualTo(3);
    }

    @Test
    void publishVideoOnlyReusesMatchingReadyAndSafelySupersedesMismatchedRenditionsWithoutRemoteDelete() {
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaVideoHlsPackageRepositoryPort legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        MediaHlsTrackPackagePort trackPkgPort = mock(MediaHlsTrackPackagePort.class);
        ClockPort clock = () -> T0.plusSeconds(30);

        CompleteVerifiedHybridHlsPackagingJobUseCase useCase = new CompleteVerifiedHybridHlsPackagingJobUseCase(
                assetRepo, null, jobRepo, legacyPkgRepo, trackPkgPort, clock
        );

        UUID videoAssetId = UUID.randomUUID();
        UUID sourceVerId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID attemptPkgId = UUID.randomUUID();

        MediaAsset videoAsset = MediaAsset.registerInitial(
                videoAssetId, MediaType.VIDEO, MediaVisibility.PRIVATE, "screen-ep1", T0
        );
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                jobId, videoAssetId, sourceVerId, 1, MediaVideoPackagingMode.HYBRID, "2160p,1080p", 3, T0
        );
        long gen = job.claimOrReclaimLease("worker-1", attemptPkgId, Duration.ofMinutes(5), T0);

        TrackPackageRecord existing1080Only = trackPkg(videoAssetId, sourceVerId, "[{\"tier\":\"1080p\"}]");
        TrackPackageRecord candidate4kAnd1080 = trackPkg(videoAssetId, sourceVerId, "[{\"tier\":\"2160p\"},{\"tier\":\"1080p\"}]");

        when(assetRepo.findByIdForUpdate(videoAssetId)).thenReturn(Optional.of(videoAsset));
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(job));
        when(trackPkgPort.findReadyPackageForUpdate(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(existing1080Only));
        when(trackPkgPort.saveNewReadyPackage(any())).thenAnswer(inv -> inv.getArgument(0));

        // 1. Mismatched renditions -> safely supersedes old READY without remote deletion and saves new READY
        TrackPackageRecord published = useCase.publishVerifiedVideoOnlyReadyPackage(
                videoAssetId, jobId, attemptPkgId, "worker-1", gen, sourceVerId, 1, candidate4kAnd1080
        );
        assertThat(published.id()).isEqualTo(candidate4kAnd1080.id());
        verify(trackPkgPort).markSupersededWithoutRemoteDelete(eq(existing1080Only.id()), eq(T0.plusSeconds(30)), any());
        verify(trackPkgPort).saveNewReadyPackage(any());

        // 2. Exact rendition match check
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                candidate4kAnd1080, videoAssetId, sourceVerId, 1, HlsRequestedRenditions.fromCanonicalCsvOrNull("2160p,1080p")
        )).isTrue();
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                existing1080Only, videoAssetId, sourceVerId, 1, HlsRequestedRenditions.fromCanonicalCsvOrNull("2160p,1080p")
        )).isFalse();
        // Null (omitted) preserves backward-compatible reuse
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                existing1080Only, videoAssetId, sourceVerId, 1, null
        )).isTrue();
    }

    @Test
    void publishVideoOnlyReusesExistingReadyPackageWhenRenditionsMatchWithoutSuperseding() {
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaVideoHlsPackageRepositoryPort legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        MediaHlsTrackPackagePort trackPkgPort = mock(MediaHlsTrackPackagePort.class);
        ClockPort clock = () -> T0.plusSeconds(30);

        CompleteVerifiedHybridHlsPackagingJobUseCase useCase = new CompleteVerifiedHybridHlsPackagingJobUseCase(
                assetRepo, null, jobRepo, legacyPkgRepo, trackPkgPort, clock
        );

        UUID videoAssetId = UUID.randomUUID();
        UUID sourceVerId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID attemptPkgId = UUID.randomUUID();

        MediaAsset videoAsset = MediaAsset.registerInitial(
                videoAssetId, MediaType.VIDEO, MediaVisibility.PRIVATE, "screen-ep1", T0
        );
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                jobId, videoAssetId, sourceVerId, 1, MediaVideoPackagingMode.HYBRID, "1080p,720p", 3, T0
        );
        long gen = job.claimOrReclaimLease("worker-1", attemptPkgId, Duration.ofMinutes(5), T0);

        TrackPackageRecord existingMatching = trackPkg(videoAssetId, sourceVerId, "[{\"tier\":\"1080p\"},{\"tier\":\"720p\"}]");
        TrackPackageRecord candidate = trackPkg(videoAssetId, sourceVerId, "[{\"tier\":\"1080p\"},{\"tier\":\"720p\"}]");

        when(assetRepo.findByIdForUpdate(videoAssetId)).thenReturn(Optional.of(videoAsset));
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(job));
        when(trackPkgPort.findReadyPackageForUpdate(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(existingMatching));

        TrackPackageRecord reused = useCase.publishVerifiedVideoOnlyReadyPackage(
                videoAssetId, jobId, attemptPkgId, "worker-1", gen, sourceVerId, 1, candidate
        );
        assertThat(reused.id()).isEqualTo(existingMatching.id());
        verify(trackPkgPort, never()).markSupersededWithoutRemoteDelete(any(), any(), any());
        verify(trackPkgPort, never()).saveNewReadyPackage(any());
    }

    @Test
    void corrective01R4RejectsInPlaceRepackagingWhenCompatibleReadyAudioDependsOnVideoPreservingLivePlayback() {
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort verRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaVideoHlsPackageRepositoryPort legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        MediaHlsTrackPackagePort trackPkgPort = mock(MediaHlsTrackPackagePort.class);
        CreateMediaVideoPackagingJobUseCase createJobUseCase = mock(CreateMediaVideoPackagingJobUseCase.class);
        ClockPort clock = () -> T0.plusSeconds(30);

        UUID videoAssetId = UUID.randomUUID();
        UUID videoVerId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID audioVerId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();

        MediaAsset videoAsset = MediaAsset.registerInitial(videoAssetId, MediaType.VIDEO, MediaVisibility.PRIVATE, "screen-ep1", T0);
        MediaAssetVersion videoVer = mock(MediaAssetVersion.class);
        when(videoVer.getId()).thenReturn(videoVerId);
        when(videoVer.getVersionNumber()).thenReturn(1);
        MediaAsset audioAsset = MediaAsset.registerInitial(audioAssetId, MediaType.AUDIO, MediaVisibility.PUBLIC, "screen-ep1-orig", T0);

        TrackPackageRecord liveVideoPkg = trackPkg(videoAssetId, videoVerId,
                "{\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":10},{\"label\":\"720p\",\"w\":1280,\"h\":536,\"segs\":10}],\"audio\":null}");
        TrackPackageRecord liveAudioPkg = audioPkg(audioAssetId, audioVerId, liveVideoPkg.id(), HlsStorageDestination.PUBLIC_HLS);

        when(assetRepo.findByIdForUpdate(videoAssetId)).thenReturn(Optional.of(videoAsset));
        when(assetRepo.findById(audioAssetId)).thenReturn(Optional.of(audioAsset));
        when(verRepo.findByAssetIdAndVersionNumber(videoAssetId, 1)).thenReturn(Optional.of(videoVer));
        when(jobRepo.findActiveBySourceVersionIdForUpdate(videoVerId)).thenReturn(Optional.empty());
        when(jobRepo.findLatestBySourceVersionIdAndPackagingMode(videoVerId, MediaVideoPackagingMode.HYBRID)).thenReturn(Optional.empty());
        when(trackPkgPort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(liveVideoPkg));
        when(trackPkgPort.findReadyPackage(audioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(liveAudioPkg));
        when(trackPkgPort.existsReadyAudioPackageTargetingVideoPackage(liveVideoPkg.id())).thenReturn(true);

        // 1. Live playback is READY and composes dynamic master cleanly
        HybridHlsPlaybackProperties playbackProps = new HybridHlsPlaybackProperties();
        playbackProps.setEnabled(true);
        playbackProps.setPublicCdnBaseUrl("https://hls.kiemlaiuni.com");
        MediaHlsPlaybackContractService playbackSvc = new MediaHlsPlaybackContractService(
                playbackProps, trackPkgPort, mock(HlsPlaybackTokenService.class)
        );
        var playbackQuery = new MediaHlsPlaybackContract.PlaybackReadinessQuery(
                entryId, videoAssetId, 1,
                List.of(new MediaHlsPlaybackContract.AudioTrackPlaybackInput(
                        trackId, audioAssetId, 1, "zh", "Gốc", true, false, 1L
                ))
        );
        assertThat(playbackSvc.evaluatePlaybackReadiness(playbackQuery)).isTrue();
        Optional<String> liveMasterBefore = playbackSvc.composeAuthorizedMasterPlaylist(
                new MediaHlsPlaybackContract.MasterPlaylistCompositionRequest(
                        entryId, videoAssetId, 1, null, playbackQuery.audioTracks(), T0
                )
        );
        assertThat(liveMasterBefore).isPresent();
        assertThat(liveMasterBefore.get()).contains("1920x804").contains("1280x536").contains(liveAudioPkg.entryManifestKey());

        // 2. Requesting rendition-changing in-place repackaging (adding 2160p) MUST FAIL CLOSED
        // and require staged replacement so live video+audio playback is NEVER broken!
        MediaHlsHybridPackagingContractService contractSvc = new MediaHlsHybridPackagingContractService(
                assetRepo, verRepo, jobRepo, trackPkgPort, createJobUseCase, true
        );
        assertThatThrownBy(() -> contractSvc.requestHybridPackaging(
                videoAssetId,
                List.of(new ExpectedAudioTrackDTO(audioAssetId, "PUBLIC")),
                List.of("2160p", "1080p", "720p")
        )).isInstanceOf(MediaPackagingModeConflictException.class)
                .hasMessageContaining("staged video replacement");
        verify(createJobUseCase, never()).execute(any(), any(), any(), org.mockito.ArgumentMatchers.anyInt());

        // 3. Matching-rendition re-request returns ALREADY_READY cleanly (no-op)
        var matchingRes = contractSvc.requestHybridPackaging(
                videoAssetId,
                List.of(new ExpectedAudioTrackDTO(audioAssetId, "PUBLIC")),
                List.of("1080p", "720p")
        );
        assertThat(matchingRes.outcome()).isEqualTo(PackagingRequestOutcome.ALREADY_READY);

        // 4. Legacy null-selection request also reuses existing READY video+audio cleanly
        var legacyNullRes = contractSvc.requestHybridPackaging(
                videoAssetId,
                List.of(new ExpectedAudioTrackDTO(audioAssetId, "PUBLIC")),
                null
        );
        assertThat(legacyNullRes.outcome()).isEqualTo(PackagingRequestOutcome.ALREADY_READY);

        // 5. Even at worker commit time (under FOR UPDATE locks), publishVerifiedVideoOnlyReadyPackage
        // MUST REFUSE superseding an audio-backed READY VIDEO_ONLY package!
        CompleteVerifiedHybridHlsPackagingJobUseCase commitUseCase = new CompleteVerifiedHybridHlsPackagingJobUseCase(
                assetRepo, null, jobRepo, legacyPkgRepo, trackPkgPort, clock
        );
        UUID jobId = UUID.randomUUID();
        UUID attemptPkgId = UUID.randomUUID();
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                jobId, videoAssetId, videoVerId, 1, MediaVideoPackagingMode.HYBRID, "2160p,1080p,720p", 3, T0
        );
        long gen = job.claimOrReclaimLease("worker-1", attemptPkgId, Duration.ofMinutes(5), T0);
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(job));
        when(trackPkgPort.findReadyPackageForUpdate(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(liveVideoPkg));

        TrackPackageRecord candidate4k = trackPkg(videoAssetId, videoVerId,
                "{\"video\":[{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":10},{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":10},{\"label\":\"720p\",\"w\":1280,\"h\":536,\"segs\":10}],\"audio\":null}");
        assertThatThrownBy(() -> commitUseCase.publishVerifiedVideoOnlyReadyPackage(
                videoAssetId, jobId, attemptPkgId, "worker-1", gen, videoVerId, 1, candidate4k
        )).isInstanceOf(MediaPackagingModeConflictException.class)
                .hasMessageContaining("staged video replacement");

        verify(trackPkgPort, never()).markSupersededWithoutRemoteDelete(any(), any(), any());
        verify(trackPkgPort, never()).saveNewReadyPackage(any());

        // 6. Failure classifier treats MediaPackagingModeConflictException as PERMANENT_NON_RETRYABLE
        var classified = HlsPackagingFailureClassifier.classify(
                new MediaPackagingModeConflictException(videoAssetId, videoVerId, "HYBRID", "HYBRID", jobId, "conflict"),
                1,
                HlsPackagingArtifactLimits.defaults()
        );
        assertThat(classified.disposition()).isEqualTo(PackagingFailureDisposition.PERMANENT_NON_RETRYABLE);

        // 7. Live video + audio playback remains 100% intact and playable after rejection!
        assertThat(playbackSvc.evaluatePlaybackReadiness(playbackQuery)).isTrue();
        assertThat(playbackSvc.composeAuthorizedMasterPlaylist(
                new MediaHlsPlaybackContract.MasterPlaylistCompositionRequest(
                        entryId, videoAssetId, 1, null, playbackQuery.audioTracks(), T0
                )
        )).isEqualTo(liveMasterBefore);
    }

    private static TrackPackageRecord audioPkg(UUID audioAssetId, UUID sourceVerId, UUID targetVideoPkgId, HlsStorageDestination dest) {
        UUID pkgUuid = UUID.randomUUID();
        String prefix = "objects/hls/audio/" + audioAssetId + "/v1/" + pkgUuid + "/";
        return new TrackPackageRecord(
                UUID.randomUUID(),
                audioAssetId,
                sourceVerId,
                1,
                pkgUuid,
                HlsPackageMode.AUDIO_ONLY,
                dest,
                "r2-hls",
                dest == HlsStorageDestination.PUBLIC_HLS ? "kiemlai-hls-public" : "kiemlai-hls-private",
                prefix,
                prefix + "playlist.m3u8",
                "b".repeat(64),
                targetVideoPkgId,
                6,
                120.0,
                48000,
                2,
                "{\"audio\":{\"codec\":\"aac-lc\",\"kbps\":128,\"ch\":2,\"hz\":48000,\"segs\":10}}",
                "{}",
                10_000L,
                4,
                "READY",
                T0,
                T0,
                T0
        );
    }

    private static TrackPackageRecord trackPkg(UUID videoAssetId, UUID sourceVerId, String renditionsJson) {
        UUID pkgUuid = UUID.randomUUID();
        String prefix = "objects/hls/video/" + videoAssetId + "/v1/" + pkgUuid + "/";
        return new TrackPackageRecord(
                UUID.randomUUID(),
                videoAssetId,
                sourceVerId,
                1,
                pkgUuid,
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS,
                "r2-hls",
                "kiemlai-hls-public",
                prefix,
                prefix + "master.m3u8",
                "a".repeat(64),
                null,
                6,
                120.0,
                null,
                null,
                renditionsJson,
                "{}",
                50_000L,
                6,
                "READY",
                T0,
                T0,
                T0
        );
    }
}
