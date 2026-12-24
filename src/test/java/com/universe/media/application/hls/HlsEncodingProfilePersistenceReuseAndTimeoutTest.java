package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobCandidate;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageLocation;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import com.universe.media.infrastructure.hls.LocalHlsPackageVerifier;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobJpaEntity;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobPersistenceAdapter;
import com.universe.media.infrastructure.persistence.SpringDataMediaVideoPackagingJobJpaRepository;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * TDD verification suite for MS08-VIDEO-OPTIMIZATION03:
 * - Deterministic job persistence, immutability, config-change isolation, legacy null compatibility
 * - Profile-aware package reuse & audio-backed supersession protection
 * - Verified bitstream metadata & accurate HLS master manifest codec/bandwidth signaling
 * - Deterministic fake-clock timeout & cancellation safety for long-running efficient encodes
 * - Additive V112 migration contract verification
 */
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class HlsEncodingProfilePersistenceReuseAndTimeoutTest {

    private static final Instant T0 = Instant.parse("2026-12-23T10:00:00Z");

    private static PlatformTransactionManager noopTxManager() {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
    }

    private static MediaAsset activeVideoAsset(UUID assetId) {
        return MediaAsset.rehydrate(
                assetId,
                MediaType.VIDEO,
                MediaVisibility.PUBLIC,
                com.universe.media.domain.MediaAssetStatus.ACTIVE,
                1,
                "screen-ep1",
                T0,
                T0
        );
    }

    private static MediaAssetVersion videoVersion(UUID assetId, UUID versionId) {
        return MediaAssetVersion.create(
                versionId,
                assetId,
                1,
                new StorageLocation(StorageProviderId.of("local-first"), StorageKey.of("E/KiemLaiSS1/ep1.mp4")),
                "local-first",
                ContentHash.of("a".repeat(64)),
                MimeType.of("video/mp4"),
                1_000_000L,
                "ep1.mp4",
                T0
        );
    }

    @Test
    @DisplayName("L/M/N/O: Persisted profile & segment policy stay deterministic across config changes, retries, and legacy null records")
    void shouldPersistProfileDeterministicallyAcrossConfigChangesAndLegacyNullRecords() {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        MediaAsset asset = activeVideoAsset(assetId);
        MediaAssetVersion version = videoVersion(assetId, versionId);

        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaVideoHlsPackageRepositoryPort pkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);

        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(asset));
        when(versionRepo.findByAssetIdAndVersionNumber(assetId, 1)).thenReturn(Optional.of(version));
        when(jobRepo.findActiveBySourceVersionIdForUpdate(versionId)).thenReturn(Optional.empty());
        when(jobRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(pkgRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        AtomicReference<Instant> clock = new AtomicReference<>(T0);
        ClockPort clockPort = clock::get;

        // 1. Enqueue job with efficient-h264-v1 (effective segment duration = 8s)
        CreateMediaVideoPackagingJobUseCase createUseCase = new CreateMediaVideoPackagingJobUseCase(
                assetRepo, versionRepo, jobRepo, pkgRepo, clockPort, HlsEncodingProfile.EFFICIENT_H264_V1, 6
        );
        MediaVideoPackagingJob created = createUseCase.execute(
                assetId, MediaVideoPackagingMode.HYBRID, "2160p,1080p", 3
        );
        assertThat(created.getEncodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(created.getEffectiveSegmentDurationSeconds()).isEqualTo(8);

        // 2. Simulate global worker default changing to compat/6s AFTER enqueue — claim MUST honor persisted 8s & efficient-h264-v1
        when(jobRepo.findClaimableCandidates(eq(MediaVideoPackagingMode.HYBRID), any(), anyInt()))
                .thenReturn(List.of(new MediaVideoPackagingJobCandidate(created.getId(), assetId)));
        when(jobRepo.findByIdForUpdate(created.getId())).thenReturn(Optional.of(created));

        ClaimMediaVideoPackagingJobUseCase claimUseCase = new ClaimMediaVideoPackagingJobUseCase(
                assetRepo, versionRepo, jobRepo, pkgRepo, clockPort, noopTxManager(), List.of()
        );
        ClaimedVideoPackagingLease attempt1 = claimUseCase.claimNext(
                "worker-1", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();

        assertThat(attempt1.encodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(attempt1.segmentDurationSeconds()).isEqualTo(8);

        // 3. Simulate lease expiry and retry (attempt 2) -> still deterministic efficient-h264-v1 & 8s
        clock.set(T0.plus(Duration.ofMinutes(10)));
        when(pkgRepo.findByIdForUpdate(attempt1.packageId())).thenReturn(Optional.empty());
        ClaimedVideoPackagingLease attempt2 = claimUseCase.claimNext(
                "worker-2", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(attempt2.attemptNumber()).isEqualTo(2);
        assertThat(attempt2.encodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(attempt2.segmentDurationSeconds()).isEqualTo(8);

        // 4. Legacy queued job with NULL profile & NULL effectiveSegmentDurationSeconds preserves legacy compat + 6s worker default
        MediaVideoPackagingJob legacyJob = MediaVideoPackagingJob.rehydrate(
                UUID.randomUUID(), assetId, versionId, 1, MediaVideoPackagingMode.HYBRID, "1080p",
                MediaVideoPackagingJobStatus.PENDING, 0L, null, 0, 3,
                null, null, null, null, null, null,
                T0, null, T0, T0, null, 1L
        );
        assertThat(legacyJob.getEncodingProfile()).isNull();
        assertThat(legacyJob.effectiveEncodingProfile()).isEqualTo(HlsEncodingProfile.COMPAT_H264_V1);
        assertThat(legacyJob.getEffectiveSegmentDurationSeconds()).isNull();

        when(jobRepo.findClaimableCandidates(eq(MediaVideoPackagingMode.HYBRID), any(), anyInt()))
                .thenReturn(List.of(new MediaVideoPackagingJobCandidate(legacyJob.getId(), assetId)));
        when(jobRepo.findByIdForUpdate(legacyJob.getId())).thenReturn(Optional.of(legacyJob));
        ClaimedVideoPackagingLease legacyLease = claimUseCase.claimNext(
                "worker-1", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 6, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(legacyLease.encodingProfile()).isNull();
        assertThat(legacyLease.effectiveEncodingProfile()).isEqualTo(HlsEncodingProfile.COMPAT_H264_V1);
        assertThat(legacyLease.segmentDurationSeconds()).isEqualTo(6);
    }

    @Test
    @DisplayName("L: Persistence adapter rejects unknown encoding_profile values fail-closed and enforces immutability")
    void shouldFailClosedOnUnknownPersistedEncodingProfile() {
        SpringDataMediaVideoPackagingJobJpaRepository jpaRepo = mock(SpringDataMediaVideoPackagingJobJpaRepository.class);
        MediaVideoPackagingJobPersistenceAdapter adapter = new MediaVideoPackagingJobPersistenceAdapter(jpaRepo);

        UUID jobId = UUID.randomUUID();
        MediaVideoPackagingJobJpaEntity corrupt = new MediaVideoPackagingJobJpaEntity();
        corrupt.setId(jobId.toString());
        corrupt.setAssetId(UUID.randomUUID().toString());
        corrupt.setSourceVersionId(UUID.randomUUID().toString());
        corrupt.setSourceVersionNumber(1);
        corrupt.setPackagingMode(MediaVideoPackagingMode.HYBRID);
        corrupt.setEncodingProfile("corrupt-av1-v99");
        corrupt.setStatus(MediaVideoPackagingJobStatus.PENDING);
        corrupt.setLeaseGeneration(0L);
        corrupt.setAttemptCount(0);
        corrupt.setMaxAttempts(3);
        corrupt.setNextAttemptAt(T0);
        corrupt.setCreatedAt(T0);
        corrupt.setUpdatedAt(T0);
        corrupt.setPersistenceVersion(0L);

        when(jpaRepo.findById(jobId.toString())).thenReturn(Optional.of(corrupt));
        assertThatThrownBy(() -> adapter.findById(jobId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported HLS encoding profile");
    }

    @Test
    @DisplayName("P/Q: Profile-aware reuse rejects compat/efficient cross-reuse and preserves audio-backed VIDEO_ONLY supersession block")
    void shouldEnforceProfileAwareReuseAndPreserveAudioDependencyProtection() {
        UUID videoAssetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID existingPkgId = UUID.randomUUID();

        TrackPackageRecord legacyCompatPkg = new TrackPackageRecord(
                existingPkgId, videoAssetId, versionId, 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", "hls/v/abc/", "hls/v/abc/master.m3u8", "a".repeat(64),
                null, 6, 60.0, null, null,
                "{\"video\":[{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":10}]}",
                "{}", 10_000L, 12, "READY", T0, T0, T0, null
        );
        TrackPackageRecord efficientPkg = new TrackPackageRecord(
                UUID.randomUUID(), videoAssetId, versionId, 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", "hls/v/def/", "hls/v/def/master.m3u8", "b".repeat(64),
                null, 8, 60.0, null, null,
                "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":[{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":8,\"bandwidth\":8500000,\"codecs\":\"avc1.640033\"}]}",
                "{}", 7_000L, 10, "READY", T0, T0, T0, "efficient-h264-v1", "slow"
        );

        HlsRequestedRenditions only4k = HlsRequestedRenditions.fromRequestOrNull(List.of("2160p"));

        // Matching renditions alone does NOT make compat(6s) reusable for efficient(8s)
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                legacyCompatPkg, videoAssetId, versionId, 1, only4k, HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow"
        )).isFalse();

        // Compat(6s) request MUST NOT silently reuse efficient(8s) package
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                efficientPkg, videoAssetId, versionId, 1, only4k, HlsEncodingProfile.COMPAT_H264_V1, 6, "veryfast"
        )).isFalse();

        // Unknown historical preset (NULL) MUST NOT satisfy an explicitly requested effective preset
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                legacyCompatPkg, videoAssetId, versionId, 1, only4k, HlsEncodingProfile.COMPAT_H264_V1, 6, "veryfast"
        )).isFalse();

        // Exact match (renditions + profile + segment duration + effective preset) IS reusable
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                efficientPkg, videoAssetId, versionId, 1, only4k, HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow"
        )).isTrue();
        // Legacy request without known effective preset provenance (null) remains compatible with legacy NULL package
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                legacyCompatPkg, videoAssetId, versionId, 1, only4k, HlsEncodingProfile.COMPAT_H264_V1, 6
        )).isTrue();

        // Audio-backed READY compat package MUST block in-place efficient-h264-v1 request in ContractService
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        CreateMediaVideoPackagingJobUseCase createUseCase = mock(CreateMediaVideoPackagingJobUseCase.class);

        when(assetRepo.findByIdForUpdate(videoAssetId)).thenReturn(Optional.of(activeVideoAsset(videoAssetId)));
        when(versionRepo.findByAssetIdAndVersionNumber(videoAssetId, 1)).thenReturn(Optional.of(videoVersion(videoAssetId, versionId)));
        when(jobRepo.findActiveBySourceVersionIdForUpdate(versionId)).thenReturn(Optional.empty());
        when(jobRepo.findLatestBySourceVersionIdAndPackagingMode(versionId, MediaVideoPackagingMode.HYBRID)).thenReturn(Optional.empty());
        when(trackPort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(legacyCompatPkg));
        when(trackPort.existsReadyAudioPackageTargetingVideoPackage(existingPkgId)).thenReturn(true);

        MediaHlsHybridPackagingContractService service = new MediaHlsHybridPackagingContractService(
                assetRepo, versionRepo, jobRepo, trackPort, createUseCase,
                null, List.of(), true, noopTxManager(), HlsEncodingProfile.EFFICIENT_H264_V1, 6
        );

        assertThatThrownBy(() -> service.requestHybridPackaging(videoAssetId, List.of(), List.of("2160p")))
                .isInstanceOf(MediaPackagingModeConflictException.class)
                .hasMessageContaining("staged video replacement");
    }

    @Test
    @DisplayName("R/S: Verifier checks actual H.264 bitstream level/refs, persists verified metadata, and playback manifest signals per-tier codecs + shared audio bandwidth")
    void shouldVerifyBitstreamMetadataAndEmitAccurateManifestCodecAndBandwidth(@TempDir Path tempDir) throws Exception {
        HlsLadderPlanner planner = new HlsLadderPlanner();
        HlsLadderPlanner.ProbedVideoSource src = new HlsLadderPlanner.ProbedVideoSource(
                3840, 1608, 0, "1:1", "", 3840, 1608, "25/1", "25/1", 25.0, 16.0,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709", false, 0, null, 0, 0, null
        );
        HlsLadderPlanner.HlsPackagingPlan plan = planner.planVideoOnly(
                src, 8, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("2160p", "1080p")), false, HlsEncodingProfile.EFFICIENT_H264_V1
        );

        Path pkg = tempDir.resolve("pkg");
        Files.createDirectories(pkg.resolve("video/1080p"));
        Files.createDirectories(pkg.resolve("video/2160p"));
        Files.writeString(pkg.resolve("master.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-STREAM-INF:BANDWIDTH=3200000,RESOLUTION=1920x804,CODECS="avc1.640028"
                video/1080p/playlist.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=7800000,RESOLUTION=3840x1608,CODECS="avc1.640033"
                video/2160p/playlist.m3u8
                """, StandardCharsets.UTF_8);

        for (String tier : List.of("1080p", "2160p")) {
            Files.writeString(pkg.resolve("video/" + tier + "/playlist.m3u8"), """
                    #EXTM3U
                    #EXT-X-VERSION:7
                    #EXT-X-TARGETDURATION:8
                    #EXT-X-PLAYLIST-TYPE:VOD
                    #EXT-X-INDEPENDENT-SEGMENTS
                    #EXT-X-MAP:URI="init.mp4"
                    #EXTINF:8.000000,
                    seg_00000.m4s
                    #EXT-X-ENDLIST
                    """, StandardCharsets.UTF_8);
            int tierLevelIdc = "2160p".equals(tier) ? 51 : 40;
            Files.write(pkg.resolve("video/" + tier + "/init.mp4"), validAvcInitMp4(100, tierLevelIdc, 8, 8, 4));
            Files.write(pkg.resolve("video/" + tier + "/seg_00000.m4s"), fakeBmff("moof", "mdat", "2160p".equals(tier) ? 7_500_000 : 3_000_000));
        }

        // 1. Nonconforming refs=6 (>4) MUST fail verification closed
        FfprobeMediaSourceProbe badRefsProbe = new FfprobeMediaSourceProbe("ffprobe", new BoundedSubprocessRunner(), Duration.ofSeconds(10)) {
            @Override
            public HlsPlaylistProbe probeHlsMediaPlaylist(Path playlistPath) {
                if (playlistPath.toString().replace('\\', '/').contains("2160p")) {
                    return new HlsPlaylistProbe(1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 6, "yuv420p");
                }
                return new HlsPlaylistProbe(1, "video", "h264", 1920, 804, 0, 0, 8.0, 200, "High", 40, 25.0, 4, "yuv420p");
            }
        };
        assertThatThrownBy(() -> new LocalHlsPackageVerifier(badRefsProbe).verify(pkg, plan))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("ref");

        // 2. Valid probed bitstream passes and emits accurate per-tier codecs/level/bandwidth/profile/segDur in renditionsJson
        FfprobeMediaSourceProbe validProbe = new FfprobeMediaSourceProbe("ffprobe", new BoundedSubprocessRunner(), Duration.ofSeconds(10)) {
            @Override
            public HlsPlaylistProbe probeHlsMediaPlaylist(Path playlistPath) {
                if (playlistPath.toString().replace('\\', '/').contains("2160p")) {
                    return new HlsPlaylistProbe(1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 4, "yuv420p");
                }
                return new HlsPlaylistProbe(1, "video", "h264", 1920, 804, 0, 0, 8.0, 200, "High", 40, 25.0, 4, "yuv420p");
            }
        };
        LocalHlsPackageVerifier.LocalHlsVerificationReport report = new LocalHlsPackageVerifier(validProbe).verify(pkg, plan);
        assertThat(report.renditionsSummaryJson())
                .contains("\"profile\":\"efficient-h264-v1\"")
                .contains("\"segDur\":8")
                .contains("\"codecs\":\"avc1.640028\"")
                .contains("\"codecs\":\"avc1.640033\"")
                .contains("\"level\":\"4.0\"")
                .contains("\"level\":\"5.1\"");
        assertThat(report.renditionsSummaryJson().length()).isLessThanOrEqualTo(2000);

        // 3. Playback manifest uses actual per-tier CODECS + shared audio contribution, and fails closed if efficient package lacks verified codecs
        HybridHlsPlaybackProperties playbackProps = new HybridHlsPlaybackProperties();
        playbackProps.setEnabled(true);
        playbackProps.setPublicCdnBaseUrl("https://cdn.kiemlai.test");
        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        MediaHlsPlaybackContractService playbackService = new MediaHlsPlaybackContractService(
                playbackProps, trackPort, new HlsPlaybackTokenService(playbackProps)
        );

        UUID videoAssetId = UUID.randomUUID();
        UUID videoPkgId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        TrackPackageRecord verifiedVideoPkg = new TrackPackageRecord(
                videoPkgId, videoAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", "hls/v/eff/", "hls/v/eff/master.m3u8", "a".repeat(64),
                null, 8, 16.0, null, null, report.renditionsSummaryJson(), "{}",
                report.totalSizeBytes(), report.objectCount(), "READY", T0, T0, T0, "efficient-h264-v1"
        );
        TrackPackageRecord audioPkg = new TrackPackageRecord(
                UUID.randomUUID(), audioAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", "hls/a/aud/", "hls/a/aud/playlist.m3u8", "b".repeat(64),
                videoPkgId, 8, 16.0, 48000, 2, "{\"mode\":\"AUDIO_ONLY\",\"audio\":{\"codec\":\"aac-lc\",\"kbps\":128,\"ch\":2,\"hz\":48000,\"segs\":2}}", "{}",
                256_000L, 4, "READY", T0, T0, T0, null
        );
        when(trackPort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(verifiedVideoPkg));
        when(trackPort.findReadyPackage(audioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(audioPkg));

        String master = playbackService.composeAuthorizedMasterPlaylist(
                new MediaHlsPlaybackContract.MasterPlaylistCompositionRequest(
                        UUID.randomUUID(), videoAssetId, 1, null,
                        List.of(new MediaHlsPlaybackContract.AudioTrackPlaybackInput(
                                UUID.randomUUID(), audioAssetId, 1, "vi", "Tieng Viet", true, false, 1L
                        )),
                        T0
                )
        ).orElseThrow();

        assertThat(master).contains("CODECS=\"avc1.640028,mp4a.40.2\"");
        assertThat(master).contains("CODECS=\"avc1.640033,mp4a.40.2\"");
        // Historical audio record lacks peakBps -> conservative +15% peak headroom over 128k (147,200 bps):
        // max(7,800,000, 7,500,000) + 147,200 = 7,947,200
        assertThat(master).contains("BANDWIDTH=7947200");

        // Corrupt efficient-h264-v1 package missing verified codecs/bandwidth MUST fail closed (no legacy avc1.64001f fabrication)
        assertThat(MediaHlsPlaybackContractService.parseVideoVariants(
                "{\"video\":[{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":2}]}",
                "hls/v/eff/",
                "efficient-h264-v1",
                128_000L
        )).isEmpty();

        // Legacy null-profile package missing codecs/bandwidth STILL works backward-compatibly
        assertThat(MediaHlsPlaybackContractService.parseVideoVariants(
                "{\"video\":[{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":2}]}",
                "hls/v/leg/",
                null,
                0L
        )).singleElement().satisfies(v -> {
            assertThat(v.codecs()).isEqualTo("avc1.64001f");
            assertThat(v.bandwidth()).isEqualTo(14_000_000L);
        });
    }

    @Test
    @DisplayName("T/U: Deterministic fake-clock worker attempt timeout enforces 480m for efficient-h264-v1 vs 120m for compat-h264-v1 and supports immediate cancellation")
    void shouldApplyProfileAwareAttemptTimeoutBudgetWithFakeClock() throws Exception {
        HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                "worker-opt03",
                1,
                Duration.ofMinutes(5),
                Duration.ofSeconds(30),
                Duration.ofSeconds(15),
                Duration.ofMinutes(120),
                Duration.ofSeconds(5),
                StorageProviderId.of("r2-hls"),
                "kiemlai-pub",
                6,
                MediaVideoPackagingMode.HYBRID,
                HlsWorkerSourceLocalityFilter.any(),
                Duration.ofMinutes(480)
        );
        assertThat(policy.resolveMaxAttemptDuration(HlsEncodingProfile.COMPAT_H264_V1)).isEqualTo(Duration.ofMinutes(120));
        assertThat(policy.resolveMaxAttemptDuration(null)).isEqualTo(Duration.ofMinutes(120));
        assertThat(policy.resolveMaxAttemptDuration(HlsEncodingProfile.EFFICIENT_H264_V1)).isEqualTo(Duration.ofMinutes(480));

        // Prove efficient-h264-v1 job does NOT time out at 200m (unlike compat 120m), and DOES cancel cleanly at 481m using fake nano clock
        AtomicLong fakeNanos = new AtomicLong(1_000_000L);
        ClockPort fixedClock = () -> T0;

        HlsWorkerAdmissionPort admissionPort = mock(HlsWorkerAdmissionPort.class);
        HlsWorkerAdmissionPort.AdmissionLease admissionLease = mock(HlsWorkerAdmissionPort.AdmissionLease.class);
        when(admissionPort.tryAcquire()).thenReturn(HlsWorkerAdmissionPort.AdmissionDecision.admitted(admissionLease));

        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        ClaimedVideoPackagingLease effLease = new ClaimedVideoPackagingLease(
                jobId, assetId, UUID.randomUUID(), 1, UUID.randomUUID(), UUID.randomUUID(),
                1L, 1, StorageProviderId.of("r2-hls"), "kiemlai-pub",
                StorageKey.of("hls/v/eff/"), StorageKey.of("hls/v/eff/master.m3u8"),
                T0.plus(Duration.ofMinutes(5)), 8, MediaVideoPackagingMode.HYBRID, "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1
        );

        ClaimMediaVideoPackagingJobUseCase claimUseCase = mock(ClaimMediaVideoPackagingJobUseCase.class);
        when(claimUseCase.claimNext(any(), any(), any(), any(), anyInt(), eq(MediaVideoPackagingMode.HYBRID)))
                .thenReturn(Optional.of(effLease));
        HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        ClaimedHlsPackagingLeaseProcessor processor = (lease, workerId, guard) -> {
            entered.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!guard.isCancelled() && System.nanoTime() < deadline) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    break;
                }
            }
            if (guard.isCancelled()) {
                cancelled.countDown();
            }
            return HlsPackagingAttemptOutcome.staleOrCancelled(lease, "TIMEOUT", "cancelled", null);
        };

        RunOneHlsPackagingJobUseCase runner = new RunOneHlsPackagingJobUseCase(
                admissionPort, claimUseCase, heartbeatUseCase, processor, policy, fixedClock, fakeNanos::get
        );

        Thread t = new Thread(runner::runOnce, "opt03-fake-clock-timeout-test");
        try {
            t.start();
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();

            // Advance fake clock to 200 minutes (> 120m compat limit, < 480m efficient limit) -> MUST still be running!
            fakeNanos.addAndGet(Duration.ofMinutes(200).toNanos());
            Thread.sleep(120);
            assertThat(cancelled.getCount()).isEqualTo(1L);

            // Advance fake clock past 480 minutes -> MUST cancel cleanly via ATTEMPT_TIMEOUT!
            fakeNanos.addAndGet(Duration.ofMinutes(281).toNanos());
            assertThat(cancelled.await(3, TimeUnit.SECONDS)).isTrue();
            t.join(3000);
            assertThat(t.isAlive()).isFalse();
            verify(admissionLease).release();
        } finally {
            runner.shutdown();
            t.join(2000);
        }
    }

    @Test
    @DisplayName("V: V112 additive migration exists, enforces closed profile CHECK constraints, and performs zero destructive DDL")
    void shouldHaveStrictlyAdditiveV112Migration() throws Exception {
        Path migration = Path.of("src/main/resources/db/migration/V112__add_hls_encoding_profile_metadata.sql");
        assertThat(migration).isRegularFile();
        String sql = Files.readString(migration, StandardCharsets.UTF_8);
        String executableSql = sql.lines()
                .filter(line -> !line.trim().startsWith("--"))
                .reduce("", (a, b) -> a + "\n" + b);
        assertThat(executableSql)
                .contains("ALTER TABLE media_video_packaging_jobs")
                .contains("ADD COLUMN encoding_profile VARCHAR(40)")
                .contains("ADD COLUMN effective_segment_duration_seconds INT NULL")
                .contains("ADD COLUMN effective_x264_preset VARCHAR(16)")
                .contains("ALTER TABLE media_hls_track_packages")
                .contains("'compat-h264-v1'")
                .contains("'efficient-h264-v1'")
                .contains("chk_hls_job_efficient_preset_immutable_v112")
                .contains("chk_hls_track_pkg_efficient_preset_immutable_v112")
                .doesNotContainIgnoringCase("DROP TABLE")
                .doesNotContainIgnoringCase("DROP COLUMN")
                .doesNotContainIgnoringCase("TRUNCATE");
    }

    private static byte[] fakeBmff(String box1, String box2, int box2PayloadBytes) {
        int b1Len = 8;
        int b2Len = 8 + box2PayloadBytes;
        ByteBuffer buf = ByteBuffer.allocate(b1Len + b2Len);
        buf.putInt(b1Len);
        buf.put(box1.getBytes(StandardCharsets.US_ASCII));
        buf.putInt(b2Len);
        buf.put(box2.getBytes(StandardCharsets.US_ASCII));
        return buf.array();
    }

    private static byte[] validAvcInitMp4(int profileIdc, int levelIdc, int lumaDepth, int chromaDepth, int maxRefs) {
        java.io.ByteArrayOutputStream sps = new java.io.ByteArrayOutputStream();
        sps.write(0x67);
        int[] bits = new int[256];
        int[] len = new int[]{0};
        java.util.function.BiConsumer<Integer, Integer> writeBits = (val, count) -> {
            for (int i = count - 1; i >= 0; i--) {
                bits[len[0]++] = (val >>> i) & 1;
            }
        };
        java.util.function.IntConsumer writeUe = val -> {
            int codeNum = val + 1;
            int width = 32 - Integer.numberOfLeadingZeros(codeNum);
            for (int i = 0; i < width - 1; i++) {
                bits[len[0]++] = 0;
            }
            writeBits.accept(codeNum, width);
        };
        writeBits.accept(profileIdc, 8);
        writeBits.accept(0, 8);
        writeBits.accept(levelIdc, 8);
        writeUe.accept(0); // seq_parameter_set_id
        if (profileIdc == 100) {
            writeUe.accept(1); // chroma_format_idc = 4:2:0
            writeUe.accept(lumaDepth - 8);
            writeUe.accept(chromaDepth - 8);
            writeBits.accept(0, 1); // qpprime_y_zero_transform_bypass_flag
            writeBits.accept(0, 1); // seq_scaling_matrix_present_flag
        }
        writeUe.accept(0); // log2_max_frame_num_minus4
        writeUe.accept(0); // pic_order_cnt_type
        writeUe.accept(0); // log2_max_pic_order_cnt_lsb_minus4
        writeUe.accept(maxRefs);
        while ((len[0] % 8) != 0) {
            bits[len[0]++] = 0;
        }
        for (int i = 0; i < len[0]; i += 8) {
            int b = 0;
            for (int j = 0; j < 8; j++) {
                b = (b << 1) | bits[i + j];
            }
            sps.write(b);
        }
        byte[] spsBytes = sps.toByteArray();
        byte[] avcC = new byte[8 + spsBytes.length];
        avcC[0] = 1;
        avcC[1] = (byte) profileIdc;
        avcC[2] = 0;
        avcC[3] = (byte) levelIdc;
        avcC[4] = (byte) 0xFF;
        avcC[5] = (byte) 0xE1;
        avcC[6] = (byte) ((spsBytes.length >>> 8) & 0xFF);
        avcC[7] = (byte) (spsBytes.length & 0xFF);
        System.arraycopy(spsBytes, 0, avcC, 8, spsBytes.length);

        byte[] avcCBox = bmffBox("avcC", avcC);
        byte[] avc1Payload = new byte[78 + avcCBox.length];
        System.arraycopy(avcCBox, 0, avc1Payload, 78, avcCBox.length);
        byte[] avc1Box = bmffBox("avc1", avc1Payload);
        byte[] stsdPayload = new byte[8 + avc1Box.length];
        stsdPayload[7] = 1;
        System.arraycopy(avc1Box, 0, stsdPayload, 8, avc1Box.length);
        byte[] moov = bmffBox("moov", bmffBox("trak", bmffBox("mdia", bmffBox("minf", bmffBox("stbl", bmffBox("stsd", stsdPayload))))));
        byte[] ftyp = bmffBox("ftyp", "isom\0\0\0\0".getBytes(StandardCharsets.US_ASCII));
        byte[] out = new byte[ftyp.length + moov.length];
        System.arraycopy(ftyp, 0, out, 0, ftyp.length);
        System.arraycopy(moov, 0, out, ftyp.length, moov.length);
        return out;
    }

    private static byte[] bmffBox(String type, byte[] payload) {
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length);
        buf.putInt(8 + payload.length);
        buf.put(type.getBytes(StandardCharsets.US_ASCII));
        buf.put(payload);
        return buf.array();
    }
}
