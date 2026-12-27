package com.universe.media.application.hls;

import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy.RemoteVerificationReceipt;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.PackagingFailureDisposition;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import com.universe.media.infrastructure.hls.FfmpegHlsPackager;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsPackagingWorkerRuntimeCondition;
import com.universe.media.infrastructure.hls.HlsPackagingWorkerScheduleCondition;
import com.universe.media.infrastructure.hls.HlsWorkerPrerequisiteValidator;
import com.universe.media.infrastructure.hls.HlsWorkerSchedulePrerequisiteValidator;
import com.universe.media.infrastructure.hls.HlsWorkerStartupPreflightValidator;
import com.universe.media.infrastructure.hls.HybridHlsPackagingWorkerCoreCondition;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstWebBindingEarlyStartupGuard;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Targeted regression suite reproducing MS08-VIDEO-INDEPENDENT-FINAL-AUDIT01 findings:
 * AUD-FIN-01 (remote receipt expiry), AUD-FIN-02 (profile-aware heartbeat attempt timeout),
 * AUD-FIN-03 (FFmpeg output encoder thread scoping), AUD-FIN-04 (pre-seal candidate cleanup),
 * AUD-FIN-06 (audio packaging cancellation & ClockPort).
 */
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class Ms08AuditFix01RegressionTest {

    private static final Instant T0 = Instant.parse("2026-12-26T10:00:00Z");

    @Test
    @DisplayName("AUD-FIN-02: HlsPackagingHeartbeatSupervisor uses profile-aware attempt timeout for efficient-h264-v1 vs compat-h264-v1")
    void heartbeatSupervisorShouldUseProfileAwareAttemptTimeout() {
        HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                "worker-audit-fix01",
                1,
                Duration.ofMinutes(2),
                Duration.ofSeconds(30),
                Duration.ofSeconds(15),
                Duration.ofMinutes(120),
                Duration.ofSeconds(2),
                StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public",
                6,
                MediaVideoPackagingMode.HYBRID,
                HlsWorkerSourceLocalityFilter.any(),
                Duration.ofMinutes(480)
        );

        // 1. EFFICIENT_H264_V1 lease must stay alive past 120m (at 150m) and cancel at 481m
        AtomicReference<Instant> effNow = new AtomicReference<>(T0);
        AtomicLong effNanos = new AtomicLong(1_000_000_000L);
        ClaimedVideoPackagingLease effLease = new ClaimedVideoPackagingLease(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1,
                null, null, 1L, 1,
                StorageProviderId.of("r2-hls"), "kiemlai-hls-public",
                null, null, T0.plus(Duration.ofMinutes(2)), 6,
                MediaVideoPackagingMode.HYBRID, "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow",
                HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null
        );
        HeartbeatMediaVideoPackagingJobUseCase hb = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(hb.execute(any(), any(), any(), anyLong(), any())).thenReturn(true);

        SupervisedHlsPackagingLeaseGuard effGuard = new SupervisedHlsPackagingLeaseGuard(
                effLease.jobId(), policy.workerId(), effLease.leaseGeneration(), T0.plus(Duration.ofMinutes(2)),
                policy.leaseSafetyMargin(), effNow::get
        );
        HlsPackagingHeartbeatSupervisor effSupervisor = new HlsPackagingHeartbeatSupervisor(
                effLease, policy.workerId(), effGuard, hb, policy, effNow::get, effNanos::get
        );
        effSupervisor.start();
        try {
            effNow.set(T0.plus(Duration.ofMinutes(150)));
            effNanos.addAndGet(Duration.ofMinutes(150).toNanos());
            effGuard.recordConfirmedRenewal(1L, effNow.get().plus(Duration.ofMinutes(2)));
            effSupervisor.beatOnce();
            assertThat(effGuard.isCancelled())
                    .as("efficient-h264-v1 attempt must NOT be cancelled at 150m when efficientMaxAttemptDuration is 480m")
                    .isFalse();

            effNow.set(T0.plus(Duration.ofMinutes(481)));
            effNanos.addAndGet(Duration.ofMinutes(331).toNanos());
            effSupervisor.beatOnce();
            assertThat(effGuard.isCancelled())
                    .as("efficient-h264-v1 attempt MUST be cancelled after 480m")
                    .isTrue();
            assertThat(effGuard.cancellationCause())
                    .contains(SupervisedHlsPackagingLeaseGuard.CancellationCause.ATTEMPT_TIMEOUT);
        } finally {
            effSupervisor.stop();
        }

        // 2. COMPAT_H264_V1 lease must still cancel after 120m (at 121m)
        AtomicReference<Instant> compatNow = new AtomicReference<>(T0);
        AtomicLong compatNanos = new AtomicLong(1_000_000_000L);
        ClaimedVideoPackagingLease compatLease = new ClaimedVideoPackagingLease(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1,
                null, null, 1L, 1,
                StorageProviderId.of("r2-hls"), "kiemlai-hls-public",
                null, null, T0.plus(Duration.ofMinutes(2)), 6,
                MediaVideoPackagingMode.HYBRID, "2160p",
                HlsEncodingProfile.COMPAT_H264_V1, "veryfast",
                HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null
        );
        SupervisedHlsPackagingLeaseGuard compatGuard = new SupervisedHlsPackagingLeaseGuard(
                compatLease.jobId(), policy.workerId(), compatLease.leaseGeneration(), T0.plus(Duration.ofMinutes(2)),
                policy.leaseSafetyMargin(), compatNow::get
        );
        HlsPackagingHeartbeatSupervisor compatSupervisor = new HlsPackagingHeartbeatSupervisor(
                compatLease, policy.workerId(), compatGuard, hb, policy, compatNow::get, compatNanos::get
        );
        compatSupervisor.start();
        try {
            compatNow.set(T0.plus(Duration.ofMinutes(121)));
            compatNanos.addAndGet(Duration.ofMinutes(121).toNanos());
            compatGuard.recordConfirmedRenewal(1L, compatNow.get().plus(Duration.ofMinutes(2)));
            compatSupervisor.beatOnce();
            assertThat(compatGuard.isCancelled())
                    .as("compat-h264-v1 attempt MUST be cancelled after 120m")
                    .isTrue();
            assertThat(compatGuard.cancellationCause())
                    .contains(SupervisedHlsPackagingLeaseGuard.CancellationCause.ATTEMPT_TIMEOUT);
        } finally {
            compatSupervisor.stop();
        }
    }

    @Test
    @DisplayName("AUD-FIN-03: FfmpegHlsPackager scopes configured threads to output libx264 encoder, lookahead, filters, and audio encoder")
    void ffmpegCommandsShouldScopeThreadsToOutputEncoders() {
        FfmpegHlsPackager packager = new FfmpegHlsPackager(
                "ffmpeg", new BoundedSubprocessRunner(), 4, Duration.ofMinutes(60), "slow"
        );
        HlsLadderPlanner planner = new HlsLadderPlanner();
        HlsLadderPlanner.ProbedVideoSource probed = new HlsLadderPlanner.ProbedVideoSource(
                3840, 2160, 0, "1:1", "16:9", 3840, 2160,
                "24/1", "24/1", 24.0, 120.0,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709",
                true, 1, "aac", 2, 48000, "zh"
        );
        HlsLadderPlanner.HlsPackagingPlan plan1Tier = planner.planVideoOnly(
                probed, 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                com.universe.media.domain.HlsRequestedRenditions.ofTiers(Set.of(
                        com.universe.media.domain.HlsVideoRenditionTier.P2160)),
                true, HlsEncodingProfile.EFFICIENT_H264_V1, "slow"
        );

        List<String> videoCmd = packager.buildFfmpegCommand(Path.of("in.mp4"), plan1Tier, true);
        int inputIdx = videoCmd.indexOf("-i");
        assertThat(inputIdx).isGreaterThan(0);
        // Output-side video thread limit MUST appear AFTER -i
        int outThreadsIdx = videoCmd.indexOf("-threads:v:0");
        assertThat(outThreadsIdx)
                .as("FFmpeg command must include output encoder -threads:v:0 after -i: %s", videoCmd)
                .isGreaterThan(inputIdx);
        assertThat(videoCmd.get(outThreadsIdx + 1)).isEqualTo("4");
        assertThat(videoCmd.indexOf("-filter_threads")).isGreaterThan(inputIdx);
        assertThat(videoCmd.indexOf("-filter_complex_threads")).isGreaterThan(inputIdx);

        int x264ParamsIdx = videoCmd.indexOf("-x264-params:v:0");
        assertThat(x264ParamsIdx).isGreaterThan(inputIdx);
        String x264Params = videoCmd.get(x264ParamsIdx + 1);
        assertThat(x264Params)
                .contains("ref=4")
                .contains("threads=4")
                .contains("lookahead_threads=1");

        // Audio command must also include output-side -threads:a:0 after -i
        HlsLadderPlanner.AudioPackagingPlan audioPlan = new HlsLadderPlanner.AudioPackagingPlan(
                128, 2, 48000, 6, 0, "zh", 120.0, 2.0
        );
        List<String> audioCmd = packager.buildAudioFfmpegCommand(Path.of("in.m4a"), audioPlan, false);
        int audioInputIdx = audioCmd.indexOf("-i");
        int audioOutThreadsIdx = audioCmd.indexOf("-threads:a:0");
        assertThat(audioOutThreadsIdx)
                .as("FFmpeg audio command must include -threads:a:0 after -i: %s", audioCmd)
                .isGreaterThan(audioInputIdx);
        assertThat(audioCmd.get(audioOutThreadsIdx + 1)).isEqualTo("4");
    }

    @Test
    @DisplayName("AUD-FIN-01: HlsPackagingFailureClassifier never permanently fails REMOTE_RECEIPT_EXPIRED")
    void failureClassifierShouldTreatRemoteReceiptExpiredAsRetryable() {
        var expired = new IncrementalHlsRenditionCoordinator.IncrementalRenditionReuseBlockedException(
                "REMOTE_RECEIPT_EXPIRED",
                false,
                "HlsRenditionReusePolicy rejected reuse due to expired receipt."
        );
        var classified = HlsPackagingFailureClassifier.classify(
                expired, 1, HlsPackagingArtifactLimits.defaults()
        );
        assertThat(classified.disposition())
                .as("REMOTE_RECEIPT_EXPIRED must be transient retryable, never permanent failure")
                .isEqualTo(PackagingFailureDisposition.TRANSIENT_RETRYABLE);
        assertThat(classified.outcomeStatus())
                .isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);
    }

    @Test
    @DisplayName("AUD-FIN-01: HlsRenditionRemoteVerificationService refreshes receipts cleanly when fake clock advances past TTL")
    void remoteVerificationReceiptValidityShouldTrackClockProperly() {
        AtomicReference<Instant> clockRef = new AtomicReference<>(T0);
        ClockPort fakeClock = clockRef::get;
        ContentHash playlistSha = ContentHash.of("a".repeat(64));
        ContentHash initSha = ContentHash.of("b".repeat(64));
        ContentHash segSha = ContentHash.of("c".repeat(64));
        HlsRenditionObjectInventory inventory = HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", 100L, playlistSha),
                new HlsRenditionObjectInventory.Entry("init.mp4", 200L, initSha),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", 1000L, segSha)
        ));
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        UUID rndUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, rndUuid, HlsStorageKeyFormat.V2);
        MediaHlsVideoRendition rnd = MediaHlsVideoRendition.createStaging(
                UUID.randomUUID(), rndUuid, assetId, verId, 1,
                ContentHash.of("d".repeat(64)), "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 6,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                prefix,
                HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8"),
                HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4"),
                "rnd:tok", T0
        );
        rnd.markVerifiedAvailable("rnd:tok", new MediaHlsVideoRendition.VerifiedRenditionEvidence(
                initSha, "avc1.640033", 3840, 2160, 24.0, "High", "5.1", 4,
                com.universe.media.domain.HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{}", 1, 6.0, ContentHash.of("e".repeat(64)),
                inventory.canonicalInventoryDigest(), 10_000_000L, 6_000_000L,
                inventory.totalSizeBytes(), inventory.objectCount(), inventory.toCanonicalJson(), T0
        ), T0);

        HlsDualDestinationStoragePort storage = mock(HlsDualDestinationStoragePort.class);
        when(storage.inspectRemoteRendition(any(HlsRemoteRenditionInspectionCommand.class)))
                .thenReturn(new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.COMPLETE_MATCH,
                        prefix, inventory.objectCount(), inventory.totalSizeBytes(),
                        true, true, true,
                        playlistSha, initSha,
                        List.of(), List.of(), List.of(), 1, 2, T0, "ok"
                ));

        HlsRenditionRemoteVerificationService service = new HlsRenditionRemoteVerificationService(storage, fakeClock);
        var r1 = service.produceReceipt(rnd, false, () -> false);
        assertThat(r1.isVerified()).isTrue();
        assertThat(service.needsRefreshBeforeUse(rnd, r1.receipt(), T0.plus(Duration.ofMinutes(5)),
                HlsRenditionRemoteVerificationService.RECEIPT_REFRESH_SAFETY_MARGIN)).isFalse();
        assertThat(service.needsRefreshBeforeUse(rnd, r1.receipt(), T0.plus(Duration.ofMinutes(14)),
                HlsRenditionRemoteVerificationService.RECEIPT_REFRESH_SAFETY_MARGIN)).isTrue();

        // Advance clock by 20 minutes (> 15m TTL) -> old receipt MUST be expired-only at T0+20m
        clockRef.set(T0.plus(Duration.ofMinutes(20)));
        assertThat(service.isReceiptStillValidForLockedRendition(rnd, r1.receipt(), clockRef.get())).isFalse();
        assertThat(service.isReceiptExpiredOnlyForLockedRendition(rnd, r1.receipt(), clockRef.get())).isTrue();

        // Refreshing receipt produces a fresh valid receipt at T0+20m (TTL still 15m, NOT disabled!)
        var r2 = service.produceReceipt(rnd, false, () -> false);
        assertThat(r2.isVerified()).isTrue();
        assertThat(service.isReceiptStillValidForLockedRendition(rnd, r2.receipt(), clockRef.get())).isTrue();
        assertThat(service.isReceiptExpiredOnlyForLockedRendition(rnd, r2.receipt(), clockRef.get())).isFalse();
        assertThat(Duration.between(r2.receipt().verifiedAt(), r2.receipt().validUntil()))
                .isEqualTo(HlsRenditionRemoteVerificationService.DEFAULT_RECEIPT_TTL);

        // Advance clock by 180 minutes (> 120m compat limit) -> expired-only still distinguishable and refreshable
        clockRef.set(T0.plus(Duration.ofMinutes(180)));
        assertThat(service.isReceiptExpiredOnlyForLockedRendition(rnd, r2.receipt(), clockRef.get())).isTrue();
        var r3 = service.produceReceipt(rnd, false, () -> false);
        assertThat(r3.isVerified()).isTrue();
        assertThat(service.isReceiptStillValidForLockedRendition(rnd, r3.receipt(), clockRef.get())).isTrue();
    }

    @Test
    @DisplayName("AUD-FIN-04: Pre-seal PROCESSING candidate contains jobId marker for cancellation cleanup")
    void preSealProcessingCandidateShouldCarryJobIdMarker() throws Exception {
        // Reflectively verify IncrementalHlsRenditionCoordinator.buildProcessingCandidateRecord sets jobId marker
        var method = IncrementalHlsRenditionCoordinator.class.getDeclaredMethod(
                "buildProcessingCandidateRecord",
                UUID.class, ClaimedVideoPackagingLease.class, UUID.class, String.class,
                StorageKey.class, StorageKey.class, HlsEncodingProfile.class, int.class,
                String.class, Instant.class
        );
        method.setAccessible(true);
        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        );
        StorageKey manifestKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                HlsPackageMode.VIDEO_ONLY, prefix, "master.m3u8"
        );
        ClaimedVideoPackagingLease lease = new ClaimedVideoPackagingLease(
                jobId, assetId, UUID.randomUUID(), 1, null, null, 1L, 1,
                StorageProviderId.of("r2-hls"), "kiemlai-hls-public",
                null, null, T0.plus(Duration.ofMinutes(2)), 6,
                MediaVideoPackagingMode.HYBRID, "2160p",
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow",
                HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null
        );
        TrackPackageRecord rec = (TrackPackageRecord) method.invoke(
                null, UUID.randomUUID(), lease, pkgUuid, "kiemlai-hls-public",
                prefix, manifestKey, HlsEncodingProfile.EFFICIENT_H264_V1, 6, "slow", T0
        );
        assertThat(rec.artifactsManifestJson())
                .as("Pre-seal PROCESSING candidate MUST carry jobId marker so cancel/failure cleanup can identify ownership")
                .isNotNull()
                .contains("\"jobId\":\"" + jobId + "\"");
    }

    @Test
    @DisplayName("AUD-FIN-04: abandonJobOwnedProcessingCandidates abandons pre-seal video + staged audio candidates and releases IN_PROGRESS_PUBLICATION refs without touching READY")
    void abandonJobOwnedCandidatesShouldCleanVideoAudioAndRefsOnly() {
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        UUID procVideoId = UUID.randomUUID();
        UUID procAudioId = UUID.randomUUID();
        UUID readyVideoId = UUID.randomUUID();
        UUID rndId = UUID.randomUUID();
        String jobResToken = IncrementalHlsRenditionCoordinator.buildJobLeaseReservationToken(jobId, 1L);

        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        when(assetRepo.findByIdForUpdate(assetId)).thenReturn(Optional.of(mock(MediaAsset.class)));
        MediaHlsTrackPackagePort pkgPort = mock(MediaHlsTrackPackagePort.class);
        MediaHlsVideoRenditionPort rndPort = mock(MediaHlsVideoRenditionPort.class);
        HlsRenditionOwnershipService ownership = mock(HlsRenditionOwnershipService.class);
        HlsRenditionRemoteVerificationService verifySvc = mock(HlsRenditionRemoteVerificationService.class);

        StorageKey vPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, UUID.randomUUID(), HlsStorageKeyFormat.V2);
        TrackPackageRecord procVideo = new TrackPackageRecord(
                procVideoId, assetId, verId, 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-hls-public", vPrefix.value(), vPrefix.value() + "master.m3u8",
                null, null, 6, null, null, null, null,
                "{\"layout\":\"SHARED_IMMUTABLE_RENDITIONS\",\"jobId\":\"" + jobId + "\"}",
                0L, 0, "PROCESSING", T0, null, null,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 1L
        );
        TrackPackageRecord readyVideo = new TrackPackageRecord(
                readyVideoId, assetId, verId, 1, UUID.randomUUID(),
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-hls-public", vPrefix.value(), vPrefix.value() + "master.m3u8",
                "a".repeat(64), null, 6, 60.0, null, null, "{}", "{}",
                1000L, 3, "READY", T0, T0, T0,
                "efficient-h264-v1", "slow", HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS, 1L
        );
        TrackPackageRecord procAudio = new TrackPackageRecord(
                procAudioId, assetId, verId, 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PRIVATE_HLS,
                "r2-hls", "kiemlai-hls-private", "hls/a/AAAAAAAAAAAAAAAAAAAAAQ/",
                "hls/a/AAAAAAAAAAAAAAAAAAAAAQ/playlist.m3u8",
                "b".repeat(64), procVideoId, 6, 60.0, 48000, 2, "{}", "{}",
                500L, 3, "PROCESSING", T0, T0, null
        );
        MediaHlsPackageRenditionRef inProgRef = new MediaHlsPackageRenditionRef(
                UUID.randomUUID(), procVideoId, rndId, assetId, verId, 1, "2160p", 0,
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, jobResToken, T0
        );

        when(pkgPort.findByAssetIdForUpdateOrderByIdAsc(assetId)).thenReturn(List.of(procVideo, readyVideo));
        when(pkgPort.findProcessingAudioPackagesTargetingVideoPackage(procVideoId)).thenReturn(List.of(procAudio));
        when(rndPort.findRefsByPackageIdOrderBySortOrderAsc(procVideoId)).thenReturn(List.of(inProgRef));
        when(rndPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(procVideoId)).thenReturn(List.of(inProgRef));

        CompleteVerifiedIncrementalHlsPublicationUseCase uc = new CompleteVerifiedIncrementalHlsPublicationUseCase(
                assetRepo, null, mock(MediaVideoPackagingJobRepositoryPort.class),
                mock(MediaVideoHlsPackageRepositoryPort.class), pkgPort, rndPort,
                ownership, verifySvc, () -> T0
        );

        uc.abandonJobOwnedProcessingCandidates(assetId, jobId, null, "Test terminal cancel");

        org.mockito.Mockito.verify(rndPort).deleteRefsByPackageId(procVideoId);
        org.mockito.Mockito.verify(pkgPort).markAbandonedWithoutRemoteDelete(
                eq(procVideoId), eq("Test terminal cancel"), eq(T0), any(Instant.class));
        org.mockito.Mockito.verify(pkgPort).markAbandonedWithoutRemoteDelete(
                eq(procAudioId), eq("Test terminal cancel"), eq(T0), any(Instant.class));
        org.mockito.Mockito.verify(pkgPort, org.mockito.Mockito.never()).markAbandonedWithoutRemoteDelete(
                eq(readyVideoId), any(), any(), any());
    }

    @Test
    @DisplayName("AUD-FIN-06: HybridHlsAudioPackagingCoordinator propagates cancelCheck and throws StalePackagingLeaseException on lease loss")
    void audioCoordinatorShouldPropagateCancelCheckAndUseClockPort() throws Exception {
        var engine = mock(com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine.class);
        var storage = mock(HlsDualDestinationStoragePort.class);
        var pkgPort = mock(MediaHlsTrackPackagePort.class);
        AtomicReference<Boolean> leaseHeld = new AtomicReference<>(true);
        AtomicReference<Instant> clockNow = new AtomicReference<>(T0);

        when(pkgPort.findReadyPackage(any(), anyInt(), any(), any())).thenReturn(Optional.empty());
        when(storage.configuredBucketFor(any())).thenReturn("kiemlai-hls-private");
        when(engine.packageAudioOnlySource(any(), anyInt(), anyInt(), any(), org.mockito.ArgumentMatchers.anyDouble(), any()))
                .thenAnswer(inv -> {
                    java.util.function.BooleanSupplier cancelCheck = inv.getArgument(5);
                    assertThat(cancelCheck).isNotNull();
                    assertThat(cancelCheck.getAsBoolean()).isFalse();
                    leaseHeld.set(false);
                    assertThat(cancelCheck.getAsBoolean()).isTrue();
                    throw new java.util.concurrent.CancellationException("cancelled");
                });

        HybridHlsAudioPackagingCoordinator coordinator = new HybridHlsAudioPackagingCoordinator(
                engine, storage, pkgPort, clockNow::get
        );
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> coordinator.packageAudioOnlyTrack(
                UUID.randomUUID(), UUID.randomUUID(), 1, Path.of("dummy.m4a"),
                HlsStorageDestination.PRIVATE_HLS, UUID.randomUUID(), 0,
                10.0, 2.0, "tok:1", tok -> leaseHeld.get()
        )).isInstanceOf(HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException.class);
    }

    @Test
    @DisplayName("AUD-FIN-03 (Real FFmpeg): libx264 initializes with exact bounded threads=4 and lookahead_threads=1")
    void realFfmpegLibx264LogsShouldConfirmBoundedEncoderThreads() throws Exception {
        Path tmpBase = Path.of("C:\\KiemLai-TestTmp", "audit-fix01-ffmpeg-" + UUID.randomUUID());
        java.nio.file.Files.createDirectories(tmpBase);
        try {
            Path srcMp4 = tmpBase.resolve("synthetic.mp4");
            Process gen = new ProcessBuilder(
                    "ffmpeg", "-y", "-nostdin", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=2",
                    "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                    "-an", "-movflags", "+faststart", srcMp4.toString()
            ).redirectErrorStream(true).start();
            String genOut = new String(gen.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(gen.waitFor()).as("Synthetic MP4 generation failed: %s", genOut).isZero();

            FfmpegHlsPackager packager = new FfmpegHlsPackager(
                    "ffmpeg", new BoundedSubprocessRunner(), 4, Duration.ofMinutes(2), "slow"
            );
            HlsLadderPlanner planner = new HlsLadderPlanner();
            HlsLadderPlanner.ProbedVideoSource probed = new HlsLadderPlanner.ProbedVideoSource(
                    1280, 720, 0, "1:1", "16:9", 1280, 720,
                    "24/1", "24/1", 24.0, 2.0,
                    "h264", "yuv420p", 8, "bt709", "bt709", "bt709",
                    false, 0, null, 0, 0, null
            );
            HlsLadderPlanner.HlsPackagingPlan plan = planner.planVideoOnly(
                    probed, 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                    HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                    com.universe.media.domain.HlsRequestedRenditions.ofTiers(Set.of(
                            com.universe.media.domain.HlsVideoRenditionTier.P720)),
                    true, HlsEncodingProfile.EFFICIENT_H264_V1, "slow"
            );

            Path outDir = tmpBase.resolve("out");
            java.nio.file.Files.createDirectories(outDir.resolve("720p"));
            List<String> infoCmd = new java.util.ArrayList<>(packager.buildFfmpegCommand(srcMp4, plan, false));
            int vIdx = infoCmd.indexOf("-v");
            infoCmd.set(vIdx + 1, "info");

            Process enc = new ProcessBuilder(infoCmd)
                    .directory(outDir.toFile())
                    .redirectErrorStream(true)
                    .start();
            String encLog = new String(enc.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            int exit = enc.waitFor();
            java.nio.file.Files.writeString(
                    Path.of("C:\\KiemLai-TestTmp", "ffmpeg-thread-verification.log"),
                    encLog,
                    java.nio.charset.StandardCharsets.UTF_8
            );
            assertThat(exit).as("Real FFmpeg encode failed:\n%s", encLog).isZero();
            assertThat(encLog).contains("threads=4").contains("lookahead_threads=1");
            assertThat(outDir.resolve("720p/playlist.m3u8")).isRegularFile();
            assertThat(outDir.resolve("720p/init.mp4")).isRegularFile();
        } finally {
            try (var walk = java.nio.file.Files.walk(tmpBase)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                    try { java.nio.file.Files.deleteIfExists(p); } catch (Exception ignored) {}
                });
            }
        }
    }

    @Test
    @DisplayName("Integrated local Web + in-process HLS Worker conditions and guards pass coherently while dormant defaults stay decoupled")
    void integratedLocalWebAndWorkerConditionsAndGuardsPassCoherently() {
        MockEnvironment integratedEnv = new MockEnvironment()
                .withProperty("spring.main.web-application-type", "servlet")
                .withProperty("server.address", "127.0.0.1")
                .withProperty("media.hls.local-first.enabled", "true")
                .withProperty("media.hls.worker.enabled", "true")
                .withProperty("media.hls.worker.schedule.enabled", "true")
                .withProperty("media.hls.packaging.enabled", "true")
                .withProperty("media.hls.hybrid.storage.enabled", "true")
                .withProperty("media.hls.hybrid.playback.enabled", "true")
                .withProperty("media.hls.worker.source-locality-mode", "LOCAL_FIRST_ONLY");
        ConditionContext integratedCtx = mock(ConditionContext.class);
        when(integratedCtx.getEnvironment()).thenReturn(integratedEnv);

        LocalFirstWebBindingEarlyStartupGuard.validateLoopbackWebBindAddress("127.0.0.1");
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> LocalFirstWebBindingEarlyStartupGuard.validateLoopbackWebBindAddress("0.0.0.0")
        ).isInstanceOf(IllegalStateException.class);

        assertThat(new HlsPackagingWorkerRuntimeCondition().matches(integratedCtx, null)).isTrue();
        assertThat(new HybridHlsPackagingWorkerCoreCondition().matches(integratedCtx, null)).isTrue();
        assertThat(new HlsPackagingWorkerScheduleCondition().matches(integratedCtx, null)).isTrue();

        assertThat(new HlsWorkerPrerequisiteValidator(true, true)).isNotNull();
        assertThat(new HlsWorkerSchedulePrerequisiteValidator(true, true, true)).isNotNull();

        HlsWorkerStartupPreflightValidator preflight = new HlsWorkerStartupPreflightValidator(
                true, true, true, false,
                "jdbc:mysql://localhost:3306/kiemlai_test", "",
                "servlet", true, "LOCAL_FIRST_ONLY"
        );
        var report = preflight.validate();
        assertThat(report.mode()).isEqualTo("HYBRID");
        assertThat(report.webApplicationType()).isEqualTo("servlet");
        assertThat(report.scheduleEnabled()).isTrue();
        assertThat(report.effectiveSourceLocality()).isEqualTo("LOCAL_FIRST_ONLY");

        // Dormant production Web defaults keep all worker beans completely decoupled
        MockEnvironment dormantEnv = new MockEnvironment()
                .withProperty("media.hls.worker.enabled", "false")
                .withProperty("media.hls.worker.schedule.enabled", "false")
                .withProperty("media.hls.packaging.enabled", "false")
                .withProperty("media.hls.hybrid.storage.enabled", "true");
        ConditionContext dormantCtx = mock(ConditionContext.class);
        when(dormantCtx.getEnvironment()).thenReturn(dormantEnv);

        assertThat(new HlsPackagingWorkerRuntimeCondition().matches(dormantCtx, null)).isFalse();
        assertThat(new HybridHlsPackagingWorkerCoreCondition().matches(dormantCtx, null)).isFalse();
        assertThat(new HlsPackagingWorkerScheduleCondition().matches(dormantCtx, null)).isFalse();
    }
}
