package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.CompleteVerifiedHybridHlsPackagingJobUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPlaybackTokenService;
import com.universe.media.application.hls.MediaHlsHybridPackagingContractService;
import com.universe.media.application.hls.MediaHlsPlaybackContractService;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.ExpectedAudioTrackDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingRequestOutcome;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobCandidate;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsPlaybackContract;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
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
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobJpaEntity;
import com.universe.media.infrastructure.persistence.MediaVideoPackagingJobPersistenceAdapter;
import com.universe.media.infrastructure.persistence.SpringDataMediaVideoPackagingJobJpaRepository;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Focused corrective regression suite for MS08-VIDEO-OPTIMIZATION03-ACCEPTANCE-FIX01:
 * - Fix A: Deterministic persisted x264 preset & segment duration, active-job conflicts, preallocated replay, legacy NULLs
 * - Fix B: Authoritative locked-job validation of VIDEO_ONLY candidate before any supersession or READY publication
 * - Fix C: Strict H.264 bitstream verification (avcC SPS + ffprobe + master CODECS + spool provenance) + real FFmpeg batch/spool proofs
 * - Fix D: RFC 8216 peak/average HLS BANDWIDTH accuracy (multi-audio max, historical headroom) & worker timeout consistency
 */
@Timeout(value = 45, unit = TimeUnit.SECONDS)
class HlsAcceptanceFix01ContractTest {

    private static final Instant T0 = Instant.parse("2026-12-24T00:00:00Z");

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
                MediaAssetStatus.ACTIVE,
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

    private static HlsLadderPlanner.ProbedVideoSource kiemLai4kSource() {
        return new HlsLadderPlanner.ProbedVideoSource(
                3840, 1608, 0, "1:1", "", 3840, 1608, "25/1", "25/1", 25.0, 16.0,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709", false, 0, null, 0, 0, null
        );
    }

    // =========================================================================
    // FIX A — EFFECTIVE ENCODING DETERMINISM
    // =========================================================================

    @Test
    @DisplayName("Fix A: Persisted compat x264 preset & segDur survive worker config changes, retry, restart, and reject conflicting active jobs")
    void fixA_persistedPresetDeterminismActiveConflictsPreallocatedReplayAndUnknownRejection() {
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

        // 1. Enqueue COMPAT_H264_V1 with preset="faster" and segDur=6
        CreateMediaVideoPackagingJobUseCase createFaster = new CreateMediaVideoPackagingJobUseCase(
                assetRepo, versionRepo, jobRepo, pkgRepo, clockPort, HlsEncodingProfile.COMPAT_H264_V1, 6, "faster"
        );
        MediaVideoPackagingJob compatJob = createFaster.execute(
                assetId, MediaVideoPackagingMode.HYBRID, "1080p", 3
        );
        assertThat(compatJob.getEncodingProfile()).isEqualTo(HlsEncodingProfile.COMPAT_H264_V1);
        assertThat(compatJob.getEffectiveSegmentDurationSeconds()).isEqualTo(6);
        assertThat(compatJob.getEffectiveX264Preset()).isEqualTo("faster");

        // 2. Claim, expire, and retry after worker config changes to veryfast/8s -> lease & FFmpeg command MUST still use "faster" & 6s
        when(jobRepo.findClaimableCandidates(eq(MediaVideoPackagingMode.HYBRID), any(), anyInt()))
                .thenReturn(List.of(new MediaVideoPackagingJobCandidate(compatJob.getId(), assetId)));
        when(jobRepo.findByIdForUpdate(compatJob.getId())).thenReturn(Optional.of(compatJob));

        ClaimMediaVideoPackagingJobUseCase claimUseCase = new ClaimMediaVideoPackagingJobUseCase(
                assetRepo, versionRepo, jobRepo, pkgRepo, clockPort, noopTxManager(), List.of()
        );
        ClaimedVideoPackagingLease lease1 = claimUseCase.claimNext(
                "worker-a", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 8, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease1.segmentDurationSeconds()).isEqualTo(6);
        assertThat(lease1.effectiveX264Preset()).isEqualTo("faster");

        clock.set(T0.plus(Duration.ofMinutes(10)));
        when(pkgRepo.findByIdForUpdate(lease1.packageId())).thenReturn(Optional.empty());
        ClaimedVideoPackagingLease lease2 = claimUseCase.claimNext(
                "worker-b-restarted", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 8, MediaVideoPackagingMode.HYBRID
        ).orElseThrow();
        assertThat(lease2.attemptNumber()).isEqualTo(2);
        assertThat(lease2.segmentDurationSeconds()).isEqualTo(6);
        assertThat(lease2.effectiveX264Preset()).isEqualTo("faster");

        // Verify FFmpeg command honors persisted preset="faster" even when packager default is "veryfast"
        HlsLadderPlanner planner = new HlsLadderPlanner();
        HlsLadderPlanner.HlsPackagingPlan plan = planner.planVideoOnly(
                kiemLai4kSource(),
                lease2.segmentDurationSeconds(),
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("1080p")),
                false,
                lease2.effectiveEncodingProfile(),
                lease2.effectiveX264Preset()
        );
        FfmpegHlsPackager packager = new FfmpegHlsPackager(
                "ffmpeg", new BoundedSubprocessRunner(), 4, Duration.ofMinutes(60), "veryfast"
        );
        List<String> cmd = packager.buildFfmpegCommand(Path.of("in.mp4"), plan);
        assertThat(cmd.get(cmd.indexOf("-preset") + 1)).isEqualTo("faster");
        assertThat(cmd).containsSequence("-hls_time", "6");

        // 3. Active-job effective-setting conflicts: different segDur (8 vs 6) OR different preset (veryfast vs faster) MUST fail closed
        when(jobRepo.findActiveBySourceVersionIdForUpdate(versionId)).thenReturn(Optional.of(compatJob));
        CreateMediaVideoPackagingJobUseCase createSegDur8 = new CreateMediaVideoPackagingJobUseCase(
                assetRepo, versionRepo, jobRepo, pkgRepo, clockPort, HlsEncodingProfile.COMPAT_H264_V1, 8, "faster"
        );
        assertThatThrownBy(() -> createSegDur8.execute(assetId, MediaVideoPackagingMode.HYBRID, "1080p", 3))
                .isInstanceOf(MediaPackagingModeConflictException.class)
                .hasMessageContaining("effectiveSegmentDurationSeconds");

        CreateMediaVideoPackagingJobUseCase createVeryfast = new CreateMediaVideoPackagingJobUseCase(
                assetRepo, versionRepo, jobRepo, pkgRepo, clockPort, HlsEncodingProfile.COMPAT_H264_V1, 6, "veryfast"
        );
        assertThatThrownBy(() -> createVeryfast.execute(assetId, MediaVideoPackagingMode.HYBRID, "1080p", 3))
                .isInstanceOf(MediaPackagingModeConflictException.class)
                .hasMessageContaining("effectiveX264Preset");

        // 4. Safe preallocated-job replay AFTER global config change (requestedProfile == null) succeeds idempotently!
        when(jobRepo.findByIdForUpdate(compatJob.getId())).thenReturn(Optional.of(compatJob));
        MediaVideoPackagingJob replayed = createVeryfast.executeWithPreallocatedJobId(
                compatJob.getId(), assetId, MediaVideoPackagingMode.HYBRID, "1080p", 3
        );
        assertThat(replayed.getId()).isEqualTo(compatJob.getId());
        assertThat(replayed.getEffectiveX264Preset()).isEqualTo("faster");

        // Explicit conflicting profile on preallocated replay MUST still fail closed
        assertThatThrownBy(() -> createVeryfast.executeWithPreallocatedJobId(
                compatJob.getId(), assetId, MediaVideoPackagingMode.HYBRID, "1080p",
                HlsEncodingProfile.EFFICIENT_H264_V1, 3
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("encodingProfile");

        // 5. Efficient profile immutability & unknown persisted preset rejection
        assertThatThrownBy(() -> HlsEncodingProfile.validateEffectivePresetForProfile(
                HlsEncodingProfile.EFFICIENT_H264_V1, "veryfast"
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("slow");
        assertThatThrownBy(() -> HlsEncodingProfile.validateEffectivePresetForProfile(
                HlsEncodingProfile.COMPAT_H264_V1, "placebo"
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsEncodingProfile.validateEffectivePresetForProfile(
                HlsEncodingProfile.COMPAT_H264_V1, "veryfast;rm -rf /"
        )).isInstanceOf(IllegalArgumentException.class);

        // Corrupt persisted effective_x264_preset in JPA entity fails closed on load
        SpringDataMediaVideoPackagingJobJpaRepository jpaRepo = mock(SpringDataMediaVideoPackagingJobJpaRepository.class);
        MediaVideoPackagingJobPersistenceAdapter persistenceAdapter = new MediaVideoPackagingJobPersistenceAdapter(jpaRepo);
        UUID badJobId = UUID.randomUUID();
        MediaVideoPackagingJobJpaEntity badEntity = new MediaVideoPackagingJobJpaEntity();
        badEntity.setId(badJobId.toString());
        badEntity.setAssetId(assetId.toString());
        badEntity.setSourceVersionId(versionId.toString());
        badEntity.setSourceVersionNumber(1);
        badEntity.setPackagingMode(MediaVideoPackagingMode.HYBRID);
        badEntity.setEncodingProfile("efficient-h264-v1");
        badEntity.setEffectiveSegmentDurationSeconds(8);
        badEntity.setEffectiveX264Preset("veryfast"); // illegal for efficient-h264-v1!
        badEntity.setStatus(MediaVideoPackagingJobStatus.PENDING);
        badEntity.setLeaseGeneration(0L);
        badEntity.setAttemptCount(0);
        badEntity.setMaxAttempts(3);
        badEntity.setNextAttemptAt(T0);
        badEntity.setCreatedAt(T0);
        badEntity.setUpdatedAt(T0);
        badEntity.setPersistenceVersion(0L);
        when(jpaRepo.findById(badJobId.toString())).thenReturn(Optional.of(badEntity));
        assertThatThrownBy(() -> persistenceAdapter.findById(badJobId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("slow");
    }

    // =========================================================================
    // FIX B — AUTHORITATIVE CANDIDATE PUBLICATION VALIDATION
    // =========================================================================

    @Test
    @DisplayName("Fix B: Invalid VIDEO_ONLY candidates fail closed before any supersession or READY publication")
    void fixB_authoritativeCandidateValidationBlocksInvalidCandidatesBeforeSupersessionOrSave() {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID attemptPkgId = UUID.randomUUID();
        UUID existingReadyPkgId = UUID.randomUUID();

        MediaAsset asset = activeVideoAsset(assetId);
        MediaVideoPackagingJob lockedEffJob = MediaVideoPackagingJob.rehydrate(
                jobId, assetId, versionId, 1, MediaVideoPackagingMode.HYBRID, "2160p,1080p",
                HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow",
                MediaVideoPackagingJobStatus.LEASED, 1L, attemptPkgId, 1, 3,
                "worker-1", T0.plus(Duration.ofMinutes(5)), T0,
                null, null, null, T0, null, T0, T0, null, 1L
        );
        TrackPackageRecord existingReadyCompat = new TrackPackageRecord(
                existingReadyPkgId, assetId, versionId, 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", "hls/v/old/", "hls/v/old/master.m3u8", "a".repeat(64),
                null, 6, 16.0, null, null,
                "{\"profile\":\"compat-h264-v1\",\"segDur\":6,\"preset\":\"veryfast\",\"video\":[{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":3}]}",
                "{}", 10_000L, 6, "READY", T0, T0, T0, "compat-h264-v1", "veryfast"
        );

        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaVideoHlsPackageRepositoryPort hlsPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);

        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(asset));
        when(jobRepo.findByIdForUpdate(jobId)).thenReturn(Optional.of(lockedEffJob));
        when(trackPort.findReadyPackageForUpdate(assetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(existingReadyCompat));
        when(trackPort.existsReadyAudioPackageTargetingVideoPackage(existingReadyPkgId)).thenReturn(false);

        CompleteVerifiedHybridHlsPackagingJobUseCase useCase = new CompleteVerifiedHybridHlsPackagingJobUseCase(
                assetRepo, jobRepo, hlsPkgRepo, trackPort, () -> T0
        );

        String validJson = "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":["
                + "{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":2,\"bandwidth\":3200000,\"codecs\":\"avc1.640028\",\"level\":\"4.0\"},"
                + "{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":2,\"bandwidth\":8200000,\"codecs\":\"avc1.640033\",\"level\":\"5.1\"}"
                + "],\"audio\":null}";

        // Case 1: Wrong candidate profile (compat-h264-v1 instead of efficient-h264-v1)
        TrackPackageRecord wrongProfile = candidateRecord(assetId, versionId, 8, validJson, "compat-h264-v1", "slow");
        assertThatThrownBy(() -> useCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, jobId, attemptPkgId, "worker-1", 1L, versionId, 1, wrongProfile
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("encodingProfile");

        // Case 2: Wrong candidate segment duration (6s instead of 8s)
        TrackPackageRecord wrongSegDur = candidateRecord(assetId, versionId, 6, validJson, "efficient-h264-v1", "slow");
        assertThatThrownBy(() -> useCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, jobId, attemptPkgId, "worker-1", 1L, versionId, 1, wrongSegDur
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("segmentDurationSeconds");

        // Case 3: Missing requested rendition (only 2160p when locked job requested 2160p,1080p)
        String missing1080Json = "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":["
                + "{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":2,\"bandwidth\":8200000,\"codecs\":\"avc1.640033\",\"level\":\"5.1\"}"
                + "],\"audio\":null}";
        TrackPackageRecord missingRendition = candidateRecord(assetId, versionId, 8, missing1080Json, "efficient-h264-v1", "slow");
        assertThatThrownBy(() -> useCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, jobId, attemptPkgId, "worker-1", 1L, versionId, 1, missingRendition
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requestedRenditions");

        // Case 4: Extra unexpected rendition (720p added)
        String extra720Json = "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":["
                + "{\"label\":\"720p\",\"w\":1280,\"h\":536,\"segs\":2,\"bandwidth\":1600000,\"codecs\":\"avc1.64001f\",\"level\":\"3.1\"},"
                + "{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":2,\"bandwidth\":3200000,\"codecs\":\"avc1.640028\",\"level\":\"4.0\"},"
                + "{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":2,\"bandwidth\":8200000,\"codecs\":\"avc1.640033\",\"level\":\"5.1\"}"
                + "],\"audio\":null}";
        TrackPackageRecord extraRendition = candidateRecord(assetId, versionId, 8, extra720Json, "efficient-h264-v1", "slow");
        assertThatThrownBy(() -> useCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, jobId, attemptPkgId, "worker-1", 1L, versionId, 1, extraRendition
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requestedRenditions");

        // Case 5: Missing required optimized-profile metadata (missing level/codecs)
        String missingMetaJson = "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":["
                + "{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":2,\"bandwidth\":3200000},"
                + "{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":2,\"bandwidth\":8200000}"
                + "],\"audio\":null}";
        TrackPackageRecord missingMeta = candidateRecord(assetId, versionId, 8, missingMetaJson, "efficient-h264-v1", "slow");
        assertThatThrownBy(() -> useCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, jobId, attemptPkgId, "worker-1", 1L, versionId, 1, missingMeta
        )).isInstanceOf(IllegalArgumentException.class);

        // Case 6: Conflicting JSON profile vs column profile
        String conflictJson = validJson.replace("\"profile\":\"efficient-h264-v1\"", "\"profile\":\"compat-h264-v1\"");
        TrackPackageRecord conflictMeta = candidateRecord(assetId, versionId, 8, conflictJson, "efficient-h264-v1", "slow");
        assertThatThrownBy(() -> useCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, jobId, attemptPkgId, "worker-1", 1L, versionId, 1, conflictMeta
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("conflicts");

        // Case 7: Audio-backed READY package protection prevents supersession even for a valid candidate
        when(trackPort.existsReadyAudioPackageTargetingVideoPackage(existingReadyPkgId)).thenReturn(true);
        TrackPackageRecord validCandidate = candidateRecord(assetId, versionId, 8, validJson, "efficient-h264-v1", "slow");
        assertThatThrownBy(() -> useCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, jobId, attemptPkgId, "worker-1", 1L, versionId, 1, validCandidate
        )).isInstanceOf(MediaPackagingModeConflictException.class);

        // In ALL 7 negative cases, ZERO supersession and ZERO READY save occurred!
        verify(trackPort, never()).markSupersededWithoutRemoteDelete(any(), any(), any());
        verify(trackPort, never()).saveNewReadyPackage(any());
    }

    // =========================================================================
    // FIX C — STRICT H.264 BITSTREAM VERIFICATION & SPOOL PROVENANCE
    // =========================================================================

    @Test
    @DisplayName("Fix C (Negative): Strict efficient-h264-v1 verifier fails closed on missing profile/level/refs/pixFmt, wrong profile, Annex A violation, CODECS mismatch, FPS drift, and missing/inconsistent spool provenance")
    void fixC_strictBitstreamVerificationRejectsAllMissingInvalidOrInconsistentEvidence(@TempDir Path tempDir) throws Exception {
        HlsLadderPlanner planner = new HlsLadderPlanner();
        HlsLadderPlanner.HlsPackagingPlan plan = planner.planVideoOnly(
                kiemLai4kSource(), 8, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("2160p")), false, HlsEncodingProfile.EFFICIENT_H264_V1, "slow"
        );
        Path pkg = createStubSingleTierPackage(tempDir.resolve("batch"), "2160p", 3840, 1608, "avc1.640033", 7_000_000);

        // 1. Missing profile
        assertStrictVerifyFails(pkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "", 51, 25.0, 4, "yuv420p"
        ), "High profile");

        // 2. Wrong H.264 profile (Main / High 10)
        assertStrictVerifyFails(pkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "Main", 51, 25.0, 4, "yuv420p"
        ), "High profile");
        assertStrictVerifyFails(pkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High 10", 51, 25.0, 4, "yuv420p"
        ), "High profile");

        // 3. Missing or wrong pixel format
        assertStrictVerifyFails(pkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 4, ""
        ), "yuv420p");
        assertStrictVerifyFails(pkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 4, "yuv420p10le"
        ), "yuv420p");

        // 4. Missing level (0) or illegally low Annex A level (30 for 3840x1608!) or level exceeding planned ceiling (52 > 51)
        assertStrictVerifyFails(pkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 0, 25.0, 4, "yuv420p"
        ), "level_idc");
        Path lowLevelPkg = createStubSingleTierPackageWithCustomInit(
                tempDir.resolve("annex-a-low-level"), "2160p", 3840, 1608, "avc1.64001e", 7_000_000,
                validAvcInitMp4(100, 30, 8, 8, 4)
        );
        assertStrictVerifyFails(lowLevelPkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 30, 25.0, 4, "yuv420p"
        ), "Annex A");
        assertStrictVerifyFails(pkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 52, 25.0, 4, "yuv420p"
        ), "exceeds planned");

        // 5. Missing reference-frame/SPS evidence: stub init WITHOUT avcC MUST FAIL CLOSED even when ffprobe reports refs=4!
        Path missingSpsPkg = createStubSingleTierPackageWithoutAvcC(
                tempDir.resolve("missing-sps"), "2160p", 3840, 1608, "avc1.640033", 7_000_000
        );
        assertStrictVerifyFails(missingSpsPkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 4, "yuv420p"
        ), "avcC SPS provenance");

        // 5b. Malformed/truncated avcC SPS MUST fail closed even when ffprobe reports valid metadata
        Path malformedSpsPkg = createStubSingleTierPackageWithCustomInit(
                tempDir.resolve("malformed-sps"), "2160p", 3840, 1608, "avc1.640033", 7_000_000,
                buildInitWithRawAvcC(new byte[]{1, 100, 0, 51, (byte) 0xFF, (byte) 0xE1, 0, 2, 0x67, 0x64})
        );
        assertStrictVerifyFails(malformedSpsPkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 4, "yuv420p"
        ), "avcC SPS provenance");

        // 5c. Unsupported SPS (Main profile profile_idc=77 OR 10-bit High 10) MUST fail closed
        Path mainSpsPkg = createStubSingleTierPackageWithCustomInit(
                tempDir.resolve("main-sps"), "2160p", 3840, 1608, "avc1.640033", 7_000_000,
                validAvcInitMp4(77, 51, 8, 8, 4)
        );
        assertStrictVerifyFails(mainSpsPkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 4, "yuv420p"
        ), "8-bit 4:2:0 H.264 High profile");

        Path tenBitSpsPkg = createStubSingleTierPackageWithCustomInit(
                tempDir.resolve("tenbit-sps"), "2160p", 3840, 1608, "avc1.640033", 7_000_000,
                validAvcInitMp4(100, 51, 10, 10, 4)
        );
        assertStrictVerifyFails(tenBitSpsPkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 4, "yuv420p"
        ), "8-bit 4:2:0 H.264 High profile");

        // 5d. SPS / ffprobe mismatch (SPS level_idc=40 vs ffprobe level=51, and ffprobe refs=4 > SPS max_num_ref_frames=2)
        Path levelMismatchSpsPkg = createStubSingleTierPackageWithCustomInit(
                tempDir.resolve("sps-level-mismatch"), "2160p", 3840, 1608, "avc1.640033", 7_000_000,
                validAvcInitMp4(100, 40, 8, 8, 4)
        );
        assertStrictVerifyFails(levelMismatchSpsPkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 4, "yuv420p"
        ), "disagrees with ffprobe level");

        Path refsMismatchSpsPkg = createStubSingleTierPackageWithCustomInit(
                tempDir.resolve("sps-refs-mismatch"), "2160p", 3840, 1608, "avc1.640033", 7_000_000,
                validAvcInitMp4(100, 51, 8, 8, 2)
        );
        assertStrictVerifyFails(refsMismatchSpsPkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 4, "yuv420p"
        ), "exceeds init avcC SPS max_num_ref_frames");

        // 6. Inconsistent effective FPS (60fps vs planned 25fps)
        assertStrictVerifyFails(pkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 60.0, 4, "yuv420p"
        ), "frame rate");

        // 7. Master manifest CODECS mismatch (master says avc1.64001f while actual bitstream is avc1.640033)
        Path badCodecPkg = createStubSingleTierPackage(tempDir.resolve("bad-codec"), "2160p", 3840, 1608, "avc1.64001f", 7_000_000);
        assertStrictVerifyFails(badCodecPkg, plan, new FfprobeMediaSourceProbe.HlsPlaylistProbe(
                1, "video", "h264", 3840, 1608, 0, 0, 8.0, 200, "High", 51, 25.0, 4, "yuv420p"
        ), "CODECS mismatch");

        // 8. Spool finalized manifests MUST fail closed if spool segment lacks verified bitstream provenance (no silent substitution!)
        Path spoolDir = tempDir.resolve("spool");
        Files.createDirectories(spoolDir.resolve("video/2160p"));
        Files.writeString(spoolDir.resolve("master.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-STREAM-INF:BANDWIDTH=7500000,RESOLUTION=3840x1608,CODECS="avc1.640033"
                video/2160p/playlist.m3u8
                """, StandardCharsets.UTF_8);
        Files.writeString(spoolDir.resolve("video/2160p/playlist.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:8
                #EXT-X-PLAYLIST-TYPE:VOD
                #EXT-X-MAP:URI="init.mp4"
                #EXTINF:8.000000,
                seg_00000.m4s
                #EXTINF:8.000000,
                seg_00001.m4s
                #EXT-X-ENDLIST
                """, StandardCharsets.UTF_8);

        UUID pkgUuid = UUID.randomUUID();
        String token = "attempt-1";
        String initSha = "a".repeat(64);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(mock(FfprobeMediaSourceProbe.class));

        Map<String, LocalHlsPackageVerifier.VerifiedSpoolBinary> missingProvenance = new LinkedHashMap<>();
        missingProvenance.put("video/2160p/init.mp4", new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                "video/2160p/init.mp4", 1024L, initSha, true, null, pkgUuid, token, "2160p",
                "video/2160p/init.mp4", initSha, true, 0, 0, 0.0
        ));
        missingProvenance.put("video/2160p/seg_00000.m4s", new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                "video/2160p/seg_00000.m4s", 5_000_000L, "b".repeat(64), false, 0L, pkgUuid, token, "2160p",
                "video/2160p/init.mp4", initSha, true, 0, 200, 8.0 // legacy 14-arg constructor: missing bitstream provenance!
        ));
        missingProvenance.put("video/2160p/seg_00001.m4s", new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                "video/2160p/seg_00001.m4s", 5_000_000L, "c".repeat(64), false, 200_000L, pkgUuid, token, "2160p",
                "video/2160p/init.mp4", initSha, true, 1, 200, 8.0
        ));
        assertThatThrownBy(() -> verifier.verifySpoolFinalizedVideoManifests(spoolDir, plan, missingProvenance, pkgUuid, token))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("High profile provenance");

        // 9. Inconsistent spool provenance across windows of same tier MUST fail closed
        Map<String, LocalHlsPackageVerifier.VerifiedSpoolBinary> conflictingWindows = new LinkedHashMap<>();
        conflictingWindows.put("video/2160p/init.mp4", missingProvenance.get("video/2160p/init.mp4"));
        conflictingWindows.put("video/2160p/seg_00000.m4s", new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                "video/2160p/seg_00000.m4s", 5_000_000L, "b".repeat(64), false, 0L, pkgUuid, token, "2160p",
                "video/2160p/init.mp4", initSha, true, 0, 200, 8.0,
                "High", 51, "yuv420p", 25.0, 4, "avc1.640033"
        ));
        conflictingWindows.put("video/2160p/seg_00001.m4s", new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                "video/2160p/seg_00001.m4s", 5_000_000L, "c".repeat(64), false, 200_000L, pkgUuid, token, "2160p",
                "video/2160p/init.mp4", initSha, true, 1, 200, 8.0,
                "High", 51, "yuv420p", 25.0, 3, "avc1.640033" // ref count changed across windows!
        ));
        assertThatThrownBy(() -> verifier.verifySpoolFinalizedVideoManifests(spoolDir, plan, conflictingWindows, pkgUuid, token))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("Inconsistent spool window bitstream provenance");
    }

    @Test
    @DisplayName("Fix C & D (Real FFmpeg): Production batch, bounded-spool, and audio-only paths verify real avcC SPS (ref=4, High, L3.1) and peak/avg bandwidth")
    void fixCD_realSyntheticFfmpegProductionBatchSpoolAndAudioVerification(@TempDir Path tempDir) throws Exception {
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        Path sourceMp4 = tempDir.resolve("synthetic_1280x536_25fps_8s.mp4");
        List<String> genCmd = List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "testsrc2=size=1280x536:rate=25:duration=8",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=8",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-ac", "2", "-ar", "48000", "-b:a", "128k",
                sourceMp4.toAbsolutePath().toString()
        );
        BoundedSubprocessRunner.ProcessResult genRes = runner.execute(genCmd, tempDir, Duration.ofSeconds(30), 65_536);
        assertThat(genRes.exitCode()).as("ffmpeg synthetic fixture generation: %s", genRes.output()).isZero();

        Path scratchRoot = tempDir.resolve("scratch");
        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 4,
                Duration.ofMinutes(5), Duration.ofSeconds(30), scratchRoot, 1024L,
                "veryfast", 6, HlsEncodingProfile.EFFICIENT_H264_V1,
                Duration.ofMinutes(30), Duration.ofMinutes(30), Duration.ofMinutes(30)
        );
        HlsFfmpegExecutionGate gate = new HlsFfmpegExecutionGate(props);
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(props, runner);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(props, gate, probe, packager, verifier);

        // 1. Real production BATCH path with efficient-h264-v1 (720p -> 1280x536@25fps, Level 3.1, ref=4, 8s)
        try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult batchResult = engine.packageVideoOnlySource(
                sourceMp4,
                8,
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("720p")),
                HlsStorageKeyFormat.V1,
                null,
                () -> false,
                HlsEncodingProfile.EFFICIENT_H264_V1,
                "slow"
        )) {
            Path initFile;
            try (var files = Files.list(batchResult.packageRoot().resolve("video/720p"))) {
                initFile = files
                        .filter(p -> p.getFileName().toString().startsWith("init") && p.getFileName().toString().endsWith(".mp4"))
                        .findFirst()
                        .orElseThrow();
            }
            HlsH264LevelConformance.AvcSpsInfo sps = HlsH264LevelConformance.inspectInitSegmentAvcSps(initFile).orElseThrow();
            assertThat(sps.profileIdc()).isEqualTo(100);
            assertThat(sps.levelIdc()).isEqualTo(31);
            assertThat(sps.isHighProfile8Bit420()).isTrue();
            assertThat(sps.maxNumRefFrames()).isBetween(1, 4);
            assertThat(sps.avc1CodecString()).isEqualTo("avc1.64001f");

            assertThat(batchResult.verificationReport().renditionsSummaryJson())
                    .contains("\"profile\":\"efficient-h264-v1\"")
                    .contains("\"segDur\":8")
                    .contains("\"preset\":\"slow\"")
                    .contains("\"codecs\":\"avc1.64001f\"")
                    .contains("\"level\":\"3.1\"")
                    .contains("\"bandwidth\":")
                    .contains("\"avgBandwidth\":");
        }

        // 2. Real production BOUNDED SPOOL path with efficient-h264-v1 (verifies avcC SPS + spool window provenance preservation!)
        HlsSpoolUploaderProperties spoolProps = new HlsSpoolUploaderProperties(
                true, 32, 64L * 1024L * 1024L, 128L * 1024L * 1024L, 2, 50L, 1
        );
        HlsDualDestinationStoragePort storagePort = mock(HlsDualDestinationStoragePort.class);
        UUID assetId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        when(storagePort.verifyRemoteTypedPackage(any(HlsTypedRemoteVerificationCommand.class)))
                .thenAnswer(inv -> {
                    HlsTypedRemoteVerificationCommand cmd = inv.getArgument(0);
                    HlsTypedPackageManifest manifest = cmd.expectedManifest();
                    return HlsTypedPackageVerification.fromRemoteVerification(
                            cmd.bucketName(),
                            manifest,
                            new HlsTypedPackageVerification.RemoteVerificationEvidence(
                                    HlsRemoteIntegrityProof.STREAMED_GET_MANIFESTS_AND_INITS_WITH_EXACT_LISTING,
                                    true,
                                    true,
                                    true,
                                    2,
                                    manifest.entryManifestSha256(),
                                    manifest.totalSizeBytes(),
                                    manifest.objectCount(),
                                    T0
                            )
                    );
                });
        LocalFfmpegHlsPackagingEngine.SpoolVideoPackagingResult spoolResult = engine.packageVideoOnlySourceWithSpool(
                sourceMp4,
                HlsRequestedRenditions.fromRequestOrNull(List.of("720p")),
                HlsStorageKeyFormat.V2,
                assetId,
                1,
                pkgUuid,
                StorageProviderId.of("r2-hls"),
                HlsStorageDestination.PUBLIC_HLS,
                "kiemlai-pub",
                spoolProps,
                storagePort,
                () -> true,
                null,
                null,
                null,
                null,
                null,
                8,
                HlsEncodingProfile.EFFICIENT_H264_V1,
                "slow"
        );
        assertThat(spoolResult.spoolResult().localReport().renditionsSummaryJson())
                .contains("\"profile\":\"efficient-h264-v1\"")
                .contains("\"segDur\":8")
                .contains("\"preset\":\"slow\"")
                .contains("\"codecs\":\"avc1.64001f\"")
                .contains("\"level\":\"3.1\"")
                .contains("\"bandwidth\":")
                .contains("\"avgBandwidth\":");

        // 3. Real production AUDIO_ONLY path measures real peakBps & avgBps in renditionsSummaryJson
        try (LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult audioResult = engine.packageAudioOnlySource(
                sourceMp4,
                8,
                0,
                8.0,
                2.0
        )) {
            assertThat(audioResult.verificationReport().renditionsSummaryJson())
                    .contains("\"mode\":\"AUDIO_ONLY\"")
                    .contains("\"kbps\":128")
                    .contains("\"peakBps\":")
                    .contains("\"avgBps\":");
            long measuredAudioPeak = MediaHlsPlaybackContractService.extractPeakAudioBitrateBps(
                    audioResult.verificationReport().renditionsSummaryJson()
            );
            assertThat(measuredAudioPeak).isGreaterThan(100_000L);
        }
    }

    // =========================================================================
    // FIX D — HLS BANDWIDTH ACCURACY & WORKER TIMEOUT CONSISTENCY
    // =========================================================================

    @Test
    @DisplayName("Fix D: Multi-audio RFC 8216 peak BANDWIDTH uses max across tracks, measured peakBps, and conservative +15% historical fallback")
    void fixD_multiAudioPeakBandwidthMeasuredAndHistoricalHeadroom() {
        HybridHlsPlaybackProperties playbackProps = new HybridHlsPlaybackProperties();
        playbackProps.setEnabled(true);
        playbackProps.setPublicCdnBaseUrl("https://cdn.kiemlai.test");
        playbackProps.setPrivateWorkerBaseUrl("https://audio.kiemlai.test");
        playbackProps.setActiveKeyId("k1");
        playbackProps.setSigningKeys(Map.of("k1", "s".repeat(48)));

        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        MediaHlsPlaybackContractService playbackService = new MediaHlsPlaybackContractService(
                playbackProps, trackPort, new HlsPlaybackTokenService(playbackProps)
        );

        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID videoPkgId = UUID.randomUUID();
        UUID pubAudioAssetId = UUID.randomUUID();
        UUID privAudioAssetId = UUID.randomUUID();
        UUID privTrackId = UUID.randomUUID();

        String videoJson = "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":["
                + "{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":10,\"bandwidth\":8100000,\"avgBandwidth\":5200000,\"codecs\":\"avc1.640033\",\"level\":\"5.1\"}"
                + "],\"audio\":null}";
        TrackPackageRecord videoPkg = new TrackPackageRecord(
                videoPkgId, videoAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", "hls/v/eff/", "hls/v/eff/master.m3u8", "a".repeat(64),
                null, 8, 80.0, null, null, videoJson, "{}", 50_000_000L, 12,
                "READY", T0, T0, T0, "efficient-h264-v1", "slow"
        );
        // Track 1: Public original audio with measured peakBps = 141_500, avgBps = 128_400
        TrackPackageRecord pubAudioPkg = new TrackPackageRecord(
                UUID.randomUUID(), pubAudioAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", "hls/a/pub/", "hls/a/pub/playlist.m3u8", "b".repeat(64),
                videoPkgId, 8, 80.0, 48000, 2,
                "{\"mode\":\"AUDIO_ONLY\",\"audio\":{\"codec\":\"aac-lc\",\"kbps\":128,\"peakBps\":141500,\"avgBps\":128400,\"ch\":2,\"hz\":48000,\"segs\":10}}",
                "{}", 1_300_000L, 12, "READY", T0, T0, T0, null, null
        );
        // Track 2: Entitled private dub audio with higher measured peakBps = 215_000, avgBps = 192_000
        UUID privAudioPkgUuid = UUID.randomUUID();
        String privAudioPrefix = com.universe.media.application.ports.storage.HlsPackageKeyValidator
                .buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, privAudioAssetId, 1, privAudioPkgUuid, HlsStorageKeyFormat.V2)
                .value();
        TrackPackageRecord privAudioPkg = new TrackPackageRecord(
                UUID.randomUUID(), privAudioAssetId, UUID.randomUUID(), 1, privAudioPkgUuid,
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                "r2-hls", "kiemlai-priv", privAudioPrefix, privAudioPrefix + "playlist.m3u8", "c".repeat(64),
                videoPkgId, 8, 80.0, 48000, 2,
                "{\"mode\":\"AUDIO_ONLY\",\"audio\":{\"codec\":\"aac-lc\",\"kbps\":192,\"peakBps\":215000,\"avgBps\":192000,\"ch\":2,\"hz\":48000,\"segs\":10}}",
                "{}", 1_900_000L, 12, "READY", T0, T0, T0, null, null
        );

        when(trackPort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(videoPkg));
        when(trackPort.findReadyPackage(pubAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(pubAudioPkg));
        when(trackPort.areTrackAndEntryRevocationsSynchronized(privTrackId, entryId, 1L)).thenReturn(true);
        when(trackPort.findReadyPackage(privAudioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS))
                .thenReturn(Optional.of(privAudioPkg));

        String master = playbackService.composeAuthorizedMasterPlaylist(
                new MediaHlsPlaybackContract.MasterPlaylistCompositionRequest(
                        entryId, videoAssetId, 1, UUID.randomUUID(),
                        List.of(
                                new MediaHlsPlaybackContract.AudioTrackPlaybackInput(
                                        UUID.randomUUID(), pubAudioAssetId, 1, "zh", "Original", true, false, 1L
                                ),
                                new MediaHlsPlaybackContract.AudioTrackPlaybackInput(
                                        privTrackId, privAudioAssetId, 1, "vi", "Tieng Viet Dub", false, true, 1L
                                )
                        ),
                        T0
                )
        ).orElseThrow();

        // RFC 8216 §4.3.4.2: combined BANDWIDTH = 8,100,000 + max(141,500, 215,000) = 8,315,000
        // Combined AVERAGE-BANDWIDTH = 5,200,000 + max(128,400, 192,000) = 5,392,000
        assertThat(master).contains("BANDWIDTH=8315000,AVERAGE-BANDWIDTH=5392000");

        // Historical missing-peakBps audio JSON applies documented +15% peak headroom (128k -> 147,200 bps)
        assertThat(MediaHlsPlaybackContractService.extractPeakAudioBitrateBps(
                "{\"mode\":\"AUDIO_ONLY\",\"audio\":{\"codec\":\"aac-lc\",\"kbps\":128,\"ch\":2,\"hz\":48000,\"segs\":10}}"
        )).isEqualTo(147_200L);
        assertThat(MediaHlsPlaybackContractService.extractPeakAudioBitrateBps(null)).isEqualTo(147_200L);
        assertThat(MediaHlsPlaybackContractService.extractPeakAudioBitrateBps("{malformed")).isEqualTo(147_200L);
    }

    @Test
    @DisplayName("Fix D / Timeout Consistency: Worker wiring fails closed if whole-attempt limit is shorter than configured encode timeout")
    void fixD_workerConfigurationRejectsAttemptDurationShorterThanEncodeTimeout(@TempDir Path tempDir) {
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(
                        HlsWorkerRuntimeConfigurationAndAdmissionTest.MockPipelineDependenciesConfig.class,
                        R2HlsStorageProperties.class,
                        HlsPackagingProperties.class,
                        HlsSourceDownloadProperties.class,
                        HlsPackagingWorkerCoreConfiguration.class,
                        HlsWorkerRuntimeProperties.class,
                        HlsWorkerPrerequisiteValidator.class,
                        HlsPackagingWorkerRuntimeConfiguration.class
                )
                .withPropertyValues(
                        "media.hls.worker.enabled=true",
                        "media.hls.packaging.enabled=true",
                        "media.hls.storage.r2.enabled=true",
                        "media.storage.r2-hls.bucket=kiemlai-hls-priv",
                        "media.storage.r2-hls.endpoint=https://example.r2.cloudflarestorage.com",
                        "media.storage.r2-hls.access-key-id=k",
                        "media.storage.r2-hls.secret-access-key=s",
                        "media.hls.packaging.scratch-root-dir=" + tempDir.resolve("work").toAbsolutePath(),
                        "media.hls.source-download.temp-root-dir=" + tempDir.resolve("src").toAbsolutePath()
                );

        // Efficient max-attempt-duration (300m) < efficient-encode-timeout-3-tier (420m) -> fail closed!
        runner.withPropertyValues("media.hls.worker.efficient-max-attempt-duration=300m")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
                });

        // Compat max-attempt-duration (30m) < encode-timeout (60m) -> fail closed!
        runner.withPropertyValues("media.hls.worker.max-attempt-duration=30m")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
                });
    }

    @Test
    @DisplayName("Correction A: Unknown historical preset provenance never satisfies exact reuse, preserves legacy playback & avoids silent re-encode while enforcing audio-backed guards")
    void correctionA_legacyUnknownPresetReuseDistinctionAndAudioProtection() {
        UUID videoAssetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        HlsRequestedRenditions only1080 = HlsRequestedRenditions.fromRequestOrNull(List.of("1080p"));

        TrackPackageRecord legacyUnknownPresetPkg = candidateRecord(
                videoAssetId, versionId, 6,
                "{\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":10}],\"audio\":null}",
                null, null
        );
        TrackPackageRecord compatVeryfastPkg = candidateRecord(
                videoAssetId, versionId, 6,
                "{\"profile\":\"compat-h264-v1\",\"segDur\":6,\"preset\":\"veryfast\",\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":10}],\"audio\":null}",
                "compat-h264-v1", "veryfast"
        );
        TrackPackageRecord compatFasterPkg = candidateRecord(
                videoAssetId, versionId, 6,
                "{\"profile\":\"compat-h264-v1\",\"segDur\":6,\"preset\":\"faster\",\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":10}],\"audio\":null}",
                "compat-h264-v1", "faster"
        );
        TrackPackageRecord efficientSlowPkg = candidateRecord(
                videoAssetId, versionId, 8,
                "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":8,\"bandwidth\":3200000,\"codecs\":\"avc1.640028\",\"level\":\"4.0\"}],\"audio\":null}",
                "efficient-h264-v1", "slow"
        );

        // 1. Exact profile/segment/preset matches succeed
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                compatVeryfastPkg, videoAssetId, versionId, 1, only1080, HlsEncodingProfile.COMPAT_H264_V1, 6, "veryfast"
        )).isTrue();
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                efficientSlowPkg, videoAssetId, versionId, 1, only1080, HlsEncodingProfile.EFFICIENT_H264_V1, 8, "slow"
        )).isTrue();

        // 2. Different effective presets fail exact reuse
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                compatFasterPkg, videoAssetId, versionId, 1, only1080, HlsEncodingProfile.COMPAT_H264_V1, 6, "veryfast"
        )).isFalse();
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                compatVeryfastPkg, videoAssetId, versionId, 1, only1080, HlsEncodingProfile.COMPAT_H264_V1, 6, "faster"
        )).isFalse();

        // 3. Unknown historical preset (NULL) MUST NOT satisfy an explicitly required preset
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.matchesEncodingProfileAndSegmentDuration(
                legacyUnknownPresetPkg, HlsEncodingProfile.COMPAT_H264_V1, 6, "veryfast"
        )).isFalse();
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.matchesEncodingProfileAndSegmentDuration(
                legacyUnknownPresetPkg, HlsEncodingProfile.COMPAT_H264_V1, 6, "faster"
        )).isFalse();
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.isCompatibleReadyVideoPackage(
                legacyUnknownPresetPkg, videoAssetId, versionId, 1, only1080, HlsEncodingProfile.COMPAT_H264_V1, 6, "veryfast"
        )).isFalse();

        // 4. Legacy request without known effective preset (null) STILL matches legacy NULL package
        assertThat(CompleteVerifiedHybridHlsPackagingJobUseCase.matchesEncodingProfileAndSegmentDuration(
                legacyUnknownPresetPkg, HlsEncodingProfile.COMPAT_H264_V1, 6, null
        )).isTrue();

        // 5. Published legacy package preservation: unmodified compat/6s/veryfast returns ALREADY_READY (no silent re-encode),
        // while custom preset ("faster") or efficient-h264-v1 against audio-backed legacy package fails closed!
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        CreateMediaVideoPackagingJobUseCase createUseCase = mock(CreateMediaVideoPackagingJobUseCase.class);

        MediaAsset audioAsset = MediaAsset.rehydrate(
                audioAssetId, MediaType.AUDIO, MediaVisibility.PUBLIC, MediaAssetStatus.ACTIVE, 1, "aud-1", T0, T0
        );
        TrackPackageRecord audioPkg = new TrackPackageRecord(
                UUID.randomUUID(), audioAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", "hls/a/pub/", "hls/a/pub/playlist.m3u8", "b".repeat(64),
                legacyUnknownPresetPkg.id(), 6, 60.0, 48000, 2,
                "{\"mode\":\"AUDIO_ONLY\",\"audio\":{\"codec\":\"aac-lc\",\"kbps\":128,\"ch\":2,\"hz\":48000,\"segs\":10}}",
                "{}", 1_000_000L, 12, "READY", T0, T0, T0, null, null
        );
        when(assetRepo.findByIdForUpdate(videoAssetId)).thenReturn(Optional.of(activeVideoAsset(videoAssetId)));
        when(assetRepo.findById(audioAssetId)).thenReturn(Optional.of(audioAsset));
        when(versionRepo.findByAssetIdAndVersionNumber(videoAssetId, 1)).thenReturn(Optional.of(videoVersion(videoAssetId, versionId)));
        when(jobRepo.findActiveBySourceVersionIdForUpdate(versionId)).thenReturn(Optional.empty());
        when(jobRepo.findLatestBySourceVersionIdAndPackagingMode(versionId, MediaVideoPackagingMode.HYBRID)).thenReturn(Optional.empty());
        when(trackPort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(legacyUnknownPresetPkg));
        when(trackPort.findReadyPackage(audioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .thenReturn(Optional.of(audioPkg));
        when(trackPort.existsReadyAudioPackageTargetingVideoPackage(legacyUnknownPresetPkg.id())).thenReturn(true);

        // Unmodified compat-h264-v1 / 6s / veryfast -> ALREADY_READY (no silent re-encode!)
        MediaHlsHybridPackagingContractService defaultCompatSvc = new MediaHlsHybridPackagingContractService(
                assetRepo, versionRepo, jobRepo, trackPort, createUseCase,
                null, List.of(), true, noopTxManager(), HlsEncodingProfile.COMPAT_H264_V1, 6, "veryfast"
        );
        var defaultRes = defaultCompatSvc.requestHybridPackaging(
                videoAssetId, List.of(new ExpectedAudioTrackDTO(audioAssetId, "PUBLIC")), List.of("1080p")
        );
        assertThat(defaultRes.outcome()).isEqualTo(PackagingRequestOutcome.ALREADY_READY);
        verify(createUseCase, never()).execute(any(), any(), any(), any(), anyInt());

        // Custom preset "faster" against audio-backed legacy NULL-preset package -> controlled conflict (staged replacement required!)
        MediaHlsHybridPackagingContractService customPresetSvc = new MediaHlsHybridPackagingContractService(
                assetRepo, versionRepo, jobRepo, trackPort, createUseCase,
                null, List.of(), true, noopTxManager(), HlsEncodingProfile.COMPAT_H264_V1, 6, "faster"
        );
        assertThatThrownBy(() -> customPresetSvc.requestHybridPackaging(
                videoAssetId, List.of(new ExpectedAudioTrackDTO(audioAssetId, "PUBLIC")), List.of("1080p")
        )).isInstanceOf(MediaPackagingModeConflictException.class)
                .hasMessageContaining("staged video replacement");

        // 6. Existing legacy NULL-profile / NULL-preset playback remains 100% playable
        HybridHlsPlaybackProperties playbackProps = new HybridHlsPlaybackProperties();
        playbackProps.setEnabled(true);
        playbackProps.setPublicCdnBaseUrl("https://cdn.kiemlai.test");
        MediaHlsPlaybackContractService playbackSvc = new MediaHlsPlaybackContractService(
                playbackProps, trackPort, new HlsPlaybackTokenService(playbackProps)
        );
        String legacyMaster = playbackSvc.composeAuthorizedMasterPlaylist(
                new MediaHlsPlaybackContract.MasterPlaylistCompositionRequest(
                        UUID.randomUUID(), videoAssetId, 1, null,
                        List.of(new MediaHlsPlaybackContract.AudioTrackPlaybackInput(
                                UUID.randomUUID(), audioAssetId, 1, "zh", "Original", true, false, 1L
                        )),
                        T0
                )
        ).orElseThrow();
        assertThat(legacyMaster).contains("RESOLUTION=1920x804").contains("BANDWIDTH=5000000");
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private static TrackPackageRecord candidateRecord(
            UUID assetId,
            UUID versionId,
            int segDur,
            String renditionsJson,
            String encodingProfile,
            String effectivePreset
    ) {
        return new TrackPackageRecord(
                UUID.randomUUID(), assetId, versionId, 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", "hls/v/new/", "hls/v/new/master.m3u8", "f".repeat(64),
                null, segDur, 16.0, null, null, renditionsJson, "{}", 20_000L, 6,
                "READY", T0, T0, T0, encodingProfile, effectivePreset
        );
    }

    private static Path createStubSingleTierPackage(
            Path pkgRoot,
            String tierLabel,
            int width,
            int height,
            String masterCodec,
            int segPayloadBytes
    ) throws IOException {
        return createStubSingleTierPackageWithCustomInit(
                pkgRoot, tierLabel, width, height, masterCodec, segPayloadBytes,
                validAvcInitMp4(100, 51, 8, 8, 4)
        );
    }

    private static Path createStubSingleTierPackageWithoutAvcC(
            Path pkgRoot,
            String tierLabel,
            int width,
            int height,
            String masterCodec,
            int segPayloadBytes
    ) throws IOException {
        return createStubSingleTierPackageWithCustomInit(
                pkgRoot, tierLabel, width, height, masterCodec, segPayloadBytes,
                fakeBmff("ftyp", "moov", 16)
        );
    }

    private static Path createStubSingleTierPackageWithCustomInit(
            Path pkgRoot,
            String tierLabel,
            int width,
            int height,
            String masterCodec,
            int segPayloadBytes,
            byte[] initBytes
    ) throws IOException {
        Files.createDirectories(pkgRoot.resolve("video/" + tierLabel));
        Files.writeString(pkgRoot.resolve("master.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-STREAM-INF:BANDWIDTH=7500000,RESOLUTION=%dx%d,CODECS="%s"
                video/%s/playlist.m3u8
                """.formatted(width, height, masterCodec, tierLabel), StandardCharsets.UTF_8);
        Files.writeString(pkgRoot.resolve("video/" + tierLabel + "/playlist.m3u8"), """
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
        Files.write(pkgRoot.resolve("video/" + tierLabel + "/init.mp4"), initBytes);
        Files.write(pkgRoot.resolve("video/" + tierLabel + "/seg_00000.m4s"), fakeBmff("moof", "mdat", segPayloadBytes));
        return pkgRoot;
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
        writeUe.accept(0);
        if (profileIdc == 100) {
            writeUe.accept(1);
            writeUe.accept(lumaDepth - 8);
            writeUe.accept(chromaDepth - 8);
            writeBits.accept(0, 1);
            writeBits.accept(0, 1);
        }
        writeUe.accept(0);
        writeUe.accept(0);
        writeUe.accept(0);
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
        return buildInitWithRawAvcC(avcC);
    }

    private static byte[] buildInitWithRawAvcC(byte[] avcC) {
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

    private static void assertStrictVerifyFails(
            Path pkg,
            HlsLadderPlanner.HlsPackagingPlan plan,
            FfprobeMediaSourceProbe.HlsPlaylistProbe probeReturn,
            String expectedMessagePart
    ) {
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe("ffprobe", new BoundedSubprocessRunner(), Duration.ofSeconds(10)) {
            @Override
            public HlsPlaylistProbe probeHlsMediaPlaylist(Path playlistPath) {
                return probeReturn;
            }
        };
        assertThatThrownBy(() -> new LocalHlsPackageVerifier(probe).verify(pkg, plan))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining(expectedMessagePart);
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
}
