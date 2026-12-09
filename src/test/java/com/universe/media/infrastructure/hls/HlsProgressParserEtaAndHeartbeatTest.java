package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPackagingHeartbeatSupervisor;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HybridHlsPackagingCoordinator;
import com.universe.media.application.hls.MediaHlsHybridPackagingContractService;
import com.universe.media.application.hls.SupervisedHlsPackagingLeaseGuard;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsVideoRenditionTier;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CP06-E1 verification suite for FFmpeg {@code -progress pipe:1} parser, warmup-gated EWMA ETA
 * estimator, truthful progress coalescer, heartbeat-piggybacked persistence, and real FFmpeg
 * progress streaming.
 */
class HlsProgressParserEtaAndHeartbeatTest {

    @Test
    void ffmpegProgressParserHandlesContinueEndAndMalformedValuesSafely() {
        List<FfmpegProgressParser.FfmpegProgressSample> samples = new ArrayList<>();
        FfmpegProgressParser parser = new FfmpegProgressParser(samples::add);

        // Stanza 1: normal continue with out_time_us, fps, speed
        parser.acceptLine("frame=240");
        parser.acceptLine("fps=48.50");
        parser.acceptLine("out_time_us=10000000");
        parser.acceptLine("speed=2.02x");
        parser.acceptLine("progress=continue");

        // Stanza 2: N/A and garbage lines safely ignored; out_time_ms fallback
        parser.acceptLine("fps=N/A");
        parser.acceptLine("speed=N/A");
        parser.acceptLine("out_time_us=-500");
        parser.acceptLine("out_time_ms=25000000");
        parser.acceptLine("malformed-line-without-equals");
        parser.acceptLine("progress=end");

        assertThat(samples).hasSize(2);
        assertThat(samples.get(0).encodedSeconds()).isEqualTo(10.0);
        assertThat(samples.get(0).fps()).isEqualTo(48.5);
        assertThat(samples.get(0).speedX()).isEqualTo(2.02);
        assertThat(samples.get(0).ended()).isFalse();

        assertThat(samples.get(1).encodedSeconds()).isEqualTo(25.0);
        assertThat(samples.get(1).fps()).isNull();
        assertThat(samples.get(1).speedX()).isNull();
        assertThat(samples.get(1).ended()).isTrue();
    }

    @Test
    void ewmaEtaEstimatorEnforcesWarmupGateAndProducesSmoothNonNegativeEta() {
        long t0 = 1_000_000L;
        // 1000-second video: 3% = 30s encoded, warmup wall = 10s
        EwmaEtaEstimator estimator = new EwmaEtaEstimator(1000.0, t0);

        // At 5s wall and 10s encoded (1%): still in warmup -> null ETA
        assertThat(estimator.update(10.0, 2.0, t0 + 5_000L)).isNull();

        // At 10s wall and 20s encoded (2%): wall warmup met (10s >= 10s), rate=2.0x -> remaining 980s / 2.0 = ~490s
        Long eta1 = estimator.update(20.0, 2.0, t0 + 10_000L);
        assertThat(eta1).isNotNull().isBetween(450L, 520L);

        // Sudden speed spike (10x) is smoothed by EWMA alpha=0.25 instead of jumping wildly
        Long eta2 = estimator.update(40.0, 10.0, t0 + 12_000L);
        assertThat(eta2).isNotNull().isGreaterThan(150L);

        // Zero speed during stall with zero progress returns null, never negative/NaN
        EwmaEtaEstimator zeroEstimator = new EwmaEtaEstimator(1000.0, t0);
        assertThat(zeroEstimator.update(0.0, 0.0, t0 + 15_000L)).isNull();

        // Corrective01 R2: Stagnant encoded media time beyond staleWindowMillis invalidates stale ETA
        Long stalledEta = estimator.update(40.0, 2.0, t0 + 12_000L + EwmaEtaEstimator.DEFAULT_STALE_WINDOW_MILLIS + 1_000L);
        assertThat(stalledEta).isNull();
        assertThat(estimator.currentEtaIfFresh(t0 + 12_000L + EwmaEtaEstimator.DEFAULT_STALE_WINDOW_MILLIS + 2_000L)).isNull();

        // Resuming media advance restores a fresh ETA
        Long resumedEta = estimator.update(60.0, 2.0, t0 + 40_000L);
        assertThat(resumedEta).isNotNull().isPositive();
    }

    @Test
    void progressTrackerMaintainsTruthfulPercentagesObservedSegmentsAndBoundedV107Json() {
        AtomicLong clock = new AtomicLong(1_700_000_000_000L);
        List<HlsPackagingProgressSnapshot> emitted = new ArrayList<>();
        HlsPackagingProgressTracker tracker = new HlsPackagingProgressTracker(
                List.of("2160p", "1080p", "720p"),
                emitted::add,
                clock::get
        );

        // PROBING_SOURCE -> overallPercent is null (indeterminate)
        tracker.markProbingSource();
        assertThat(tracker.currentSnapshot().phase()).isEqualTo(HlsPackagingProgressPhase.PROBING_SOURCE);
        assertThat(tracker.currentSnapshot().overallPercent()).isNull();

        // ENCODING_VIDEO in batch mode (no spool metrics yet): overallPercent stays null (no invented 82% weight),
        // encodePercent is measured accurately, and per-tier completedSegments is null (never fabricated!)
        tracker.beginVideoEncode(600.0, List.of("2160p", "1080p", "720p"));
        clock.addAndGet(12_000L);
        tracker.acceptFfmpegProgressLine("out_time_us=300000000");
        tracker.acceptFfmpegProgressLine("fps=24.0");
        tracker.acceptFfmpegProgressLine("speed=1.50x");
        tracker.acceptFfmpegProgressLine("progress=continue");

        HlsPackagingProgressSnapshot batchMid = tracker.currentSnapshot();
        assertThat(batchMid.phase()).isEqualTo(HlsPackagingProgressPhase.ENCODING_VIDEO);
        assertThat(batchMid.encodePercent()).isEqualTo(50);
        assertThat(batchMid.overallPercent()).isNull();
        assertThat(batchMid.etaSeconds()).isNotNull().isPositive();
        assertThat(batchMid.encodeProgressUpdatedAtEpochMs()).isEqualTo(clock.get());
        assertThat(batchMid.tiers()).allSatisfy(t -> assertThat(t.completedSegments()).isNull());

        // Stagnation beyond staleWindow invalidates ETA on read without losing encodePercent
        clock.addAndGet(EwmaEtaEstimator.DEFAULT_STALE_WINDOW_MILLIS + 5_000L);
        assertThat(tracker.currentSnapshot().etaSeconds()).isNull();

        // Spool metrics supply genuine observed finalized & uploaded segment counts per tier
        tracker.onSpoolMetrics(new BoundedHlsSpoolUploader.SpoolMetricsSnapshot(
                25, 125_000_000L, 25, 3, 2, 12_000_000L, 28_000_000L,
                Map.of("2160p", 8, "1080p", 8, "720p", 9),
                Map.of("2160p", 10, "1080p", 9, "720p", 10),
                false
        ));

        HlsPackagingProgressSnapshot mid = tracker.currentSnapshot();
        assertThat(mid.overallPercent()).isNull();
        assertThat(mid.uploadedFiles()).isEqualTo(25);
        assertThat(mid.uploadedBytes()).isEqualTo(125_000_000L);
        assertThat(mid.tiers()).hasSize(3);
        assertThat(mid.tiers().get(0).completedSegments()).isEqualTo(10);
        assertThat(mid.tiers().get(0).uploadedSegments()).isEqualTo(8);

        String json = mid.toBoundedJson();
        assertThat(json.length()).isLessThanOrEqualTo(HlsPackagingProgressSnapshot.MAX_JSON_LENGTH);
        HlsPackagingProgressSnapshot roundTripped = HlsPackagingProgressSnapshot.fromJsonOrNull(json);
        assertThat(roundTripped).isEqualTo(mid);

        // Non-terminal post-encode phases NEVER fabricate 88%/90%/95%/99% overall percentages
        tracker.acceptFfmpegProgressLine("out_time_us=600000000");
        tracker.acceptFfmpegProgressLine("progress=end");
        assertThat(tracker.currentSnapshot().encodePercent()).isEqualTo(100);
        assertThat(tracker.currentSnapshot().overallPercent()).isNull();

        tracker.markUploadingVideo();
        assertThat(tracker.currentSnapshot().overallPercent()).isNull();
        tracker.markVerifyingVideo(true);
        assertThat(tracker.currentSnapshot().overallPercent()).isNull();
        assertThat(tracker.currentSnapshot().sourceFenced()).isTrue();
        tracker.markProcessingAudio();
        assertThat(tracker.currentSnapshot().overallPercent()).isNull();
        tracker.markFinalizing();
        assertThat(tracker.currentSnapshot().overallPercent()).isNull();
    }

    @Test
    void heartbeatSupervisorCoalescesProgressWritesToAtMostOncePer10SecondsWithoutSlowingLeaseHeartbeats() {
        Instant now = Instant.parse("2026-04-15T12:00:00Z");
        ClockPort clockPort = () -> now;
        AtomicLong monoNanos = new AtomicLong(1_000_000_000L);
        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String v1Prefix = "objects/hls/" + assetId + "/v1/" + pkgUuid + "/";
        ClaimedVideoPackagingLease lease = new ClaimedVideoPackagingLease(
                jobId, assetId, UUID.randomUUID(), 1, UUID.randomUUID(), pkgUuid,
                1L, 1, StorageProviderId.of("r2-hls"), "kiemlai-hls-public",
                StorageKey.of(v1Prefix), StorageKey.of(v1Prefix + "master.m3u8"),
                now.plusSeconds(120), 6, MediaVideoPackagingMode.HYBRID, "1080p,720p"
        );
        SupervisedHlsPackagingLeaseGuard guard = new SupervisedHlsPackagingLeaseGuard(
                jobId, "worker-local-01", 1L, now.plusSeconds(120), Duration.ofSeconds(10), clockPort
        );
        HlsPackagingProgressSnapshot snap = HlsPackagingProgressSnapshot.phaseOnly(
                HlsPackagingProgressPhase.ENCODING_VIDEO, null, List.of("1080p", "720p"), now.toEpochMilli()
        );
        guard.updateProgress(snap);

        HeartbeatMediaVideoPackagingJobUseCase hbUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(hbUseCase.executeWithProgress(
                eq(jobId), eq(MediaVideoPackagingMode.HYBRID), eq("worker-local-01"), eq(1L), any(), any()
        )).thenReturn(true);
        when(hbUseCase.execute(
                eq(jobId), eq(MediaVideoPackagingMode.HYBRID), eq("worker-local-01"), eq(1L), any()
        )).thenReturn(true);

        HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                "worker-local-01", 1, Duration.ofSeconds(120), Duration.ofSeconds(2),
                Duration.ofSeconds(10), Duration.ofHours(2), Duration.ofSeconds(5),
                StorageProviderId.of("r2-hls"), "kiemlai-hls-public", 6, MediaVideoPackagingMode.HYBRID
        );
        HlsPackagingHeartbeatSupervisor supervisor = new HlsPackagingHeartbeatSupervisor(
                lease, "worker-local-01", guard, hbUseCase, policy, clockPort, monoNanos::get
        );

        // Beat 1 at t=0s -> persists progress + renews lease
        supervisor.beatOnce();
        // Beats 2..5 at t=2s, 4s, 6s, 8s -> all 4 renew lease WITHOUT rewriting DB progress columns!
        for (int i = 0; i < 4; i++) {
            monoNanos.addAndGet(Duration.ofSeconds(2).toNanos());
            supervisor.beatOnce();
        }
        assertThat(supervisor.heartbeatSuccessCount()).isEqualTo(5);
        verify(hbUseCase, times(1)).executeWithProgress(
                eq(jobId), eq(MediaVideoPackagingMode.HYBRID), eq("worker-local-01"), eq(1L), any(), any()
        );
        verify(hbUseCase, times(4)).execute(
                eq(jobId), eq(MediaVideoPackagingMode.HYBRID), eq("worker-local-01"), eq(1L), any()
        );

        // Beat 6 at t=10s -> 10s budget elapsed -> persists progress again!
        monoNanos.addAndGet(Duration.ofSeconds(2).toNanos());
        supervisor.beatOnce();
        assertThat(supervisor.heartbeatSuccessCount()).isEqualTo(6);
        verify(hbUseCase, times(2)).executeWithProgress(
                eq(jobId), eq(MediaVideoPackagingMode.HYBRID), eq("worker-local-01"), eq(1L), any(), any()
        );
    }

    @Test
    void terminalJobsNeverExposeStaleActiveProcessingSnapshotsInContractDto() {
        Instant t0 = Instant.parse("2026-04-15T12:00:00Z");
        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        UUID pkgId = UUID.randomUUID();

        // Simulate a stale active ENCODING_VIDEO JSON stored on the row prior to terminal transition
        HlsPackagingProgressSnapshot staleActive = new HlsPackagingProgressSnapshot(
                1, HlsPackagingProgressPhase.ENCODING_VIDEO, null, 72, 100.0, 140.0, 1.5, 30.0, 26L,
                List.of("1080p"), List.of(new HlsPackagingProgressSnapshot.TierProgress("1080p", 16, 14, "ENCODING")),
                14, 5_000_000L, 2, 500_000L, 2, false, t0.toEpochMilli(), t0.toEpochMilli()
        );
        String staleJson = staleActive.toBoundedJson();

        MediaVideoPackagingJob succeededJob = MediaVideoPackagingJob.rehydrate(
                jobId, assetId, verId, 1, MediaVideoPackagingMode.HYBRID, "1080p",
                com.universe.media.domain.MediaVideoPackagingJobStatus.SUCCEEDED,
                1L, pkgId, 1, 3, null, null, t0,
                HlsPackagingProgressPhase.COMPLETED, 100, staleJson,
                t0, null, t0, t0.plusSeconds(30), t0.plusSeconds(30), 2L
        );
        MediaVideoPackagingJob failedJob = MediaVideoPackagingJob.rehydrate(
                UUID.randomUUID(), assetId, verId, 1, MediaVideoPackagingMode.HYBRID, "1080p",
                com.universe.media.domain.MediaVideoPackagingJobStatus.FAILED,
                1L, pkgId, 3, 3, null, null, t0,
                HlsPackagingProgressPhase.FAILED, null, staleJson,
                t0, "encode failed", t0, t0.plusSeconds(30), null, 2L
        );

        MediaVideoPackagingJobRepositoryPort jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
        when(jobRepo.findById(succeededJob.getId())).thenReturn(Optional.of(succeededJob));
        when(jobRepo.findById(failedJob.getId())).thenReturn(Optional.of(failedJob));

        MediaHlsHybridPackagingContractService svc = new MediaHlsHybridPackagingContractService(
                mock(MediaAssetRepositoryPort.class),
                mock(MediaAssetVersionRepositoryPort.class),
                jobRepo,
                mock(MediaHlsTrackPackagePort.class),
                mock(com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase.class),
                true
        );

        var okDto = svc.findPackagingJobById(succeededJob.getId()).orElseThrow().progress();
        assertThat(okDto.phase()).isEqualTo("COMPLETED");
        assertThat(okDto.overallPercent()).isEqualTo(100);
        assertThat(okDto.etaSeconds()).isNull();
        assertThat(okDto.inFlightUploads()).isZero();
        assertThat(okDto.spoolPendingFiles()).isZero();

        var failDto = svc.findPackagingJobById(failedJob.getId()).orElseThrow().progress();
        assertThat(failDto.phase()).isEqualTo("FAILED");
        assertThat(failDto.overallPercent()).isNull();
        assertThat(failDto.etaSeconds()).isNull();
        assertThat(failDto.inFlightUploads()).isZero();
        assertThat(failDto.spoolPendingFiles()).isZero();
    }

    @Test
    void heartbeatSupervisorPiggybacksLatestProgressInSingleFencedCall() {
        Instant now = Instant.parse("2026-04-15T12:00:00Z");
        ClockPort clockPort = () -> now;
        UUID jobId = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String v1Prefix = "objects/hls/" + assetId + "/v1/" + pkgUuid + "/";
        ClaimedVideoPackagingLease lease = new ClaimedVideoPackagingLease(
                jobId,
                assetId,
                UUID.randomUUID(),
                1,
                UUID.randomUUID(),
                pkgUuid,
                1L,
                1,
                StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public",
                StorageKey.of(v1Prefix),
                StorageKey.of(v1Prefix + "master.m3u8"),
                now.plusSeconds(120),
                6,
                MediaVideoPackagingMode.HYBRID,
                "1080p,720p"
        );
        SupervisedHlsPackagingLeaseGuard guard = new SupervisedHlsPackagingLeaseGuard(
                jobId, "worker-local-01", 1L, now.plusSeconds(120), Duration.ofSeconds(10), clockPort
        );
        HlsPackagingProgressSnapshot snap = HlsPackagingProgressSnapshot.phaseOnly(
                HlsPackagingProgressPhase.ENCODING_VIDEO, 45, List.of("1080p", "720p"), now.toEpochMilli()
        );
        guard.updateProgress(snap);

        HeartbeatMediaVideoPackagingJobUseCase hbUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(hbUseCase.executeWithProgress(
                eq(jobId), eq(MediaVideoPackagingMode.HYBRID), eq("worker-local-01"), eq(1L), any(), eq(snap)
        )).thenReturn(true);

        HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                "worker-local-01",
                1,
                Duration.ofSeconds(120),
                Duration.ofSeconds(15),
                Duration.ofSeconds(10),
                Duration.ofHours(2),
                Duration.ofSeconds(5),
                StorageProviderId.of("r2-hls"),
                "kiemlai-hls-public",
                6,
                MediaVideoPackagingMode.HYBRID
        );
        HlsPackagingHeartbeatSupervisor supervisor = new HlsPackagingHeartbeatSupervisor(
                lease, "worker-local-01", guard, hbUseCase, policy, clockPort, System::nanoTime
        );

        supervisor.beatOnce();

        assertThat(supervisor.heartbeatSuccessCount()).isEqualTo(1);
        verify(hbUseCase, times(1)).executeWithProgress(
                eq(jobId), eq(MediaVideoPackagingMode.HYBRID), eq("worker-local-01"), eq(1L), any(), eq(snap)
        );
    }

    @Test
    void realFfmpegStreamsProgressLinesIntoProgressTracker(@TempDir Path tempDir) throws Exception {
        boolean ffmpegRequired = Boolean.getBoolean("screen.ffmpeg.ci.required");
        boolean ffmpegAvailable = isFfmpegAvailable();
        if (!ffmpegRequired) {
            assumeTrue(ffmpegAvailable, "ffmpeg/ffprobe not available in local PATH.");
        } else {
            assertThat(ffmpegAvailable).as("screen.ffmpeg.ci.required=true requires ffmpeg/ffprobe").isTrue();
        }

        Path sourceDir = Files.createDirectories(tempDir.resolve("src"));
        Path scratchDir = Files.createDirectories(tempDir.resolve("scratch"));
        Path videoSource = sourceDir.resolve("sample-progress.mp4");
        generateSyntheticMp4(videoSource);

        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2,
                Duration.ofSeconds(120), Duration.ofSeconds(30),
                scratchDir, 1024L * 1024L, "ultrafast", 2
        );
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(props, runner);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                props, new HlsFfmpegExecutionGate(1), probe, packager, verifier
        );

        List<HlsPackagingProgressSnapshot> snapshots = new ArrayList<>();
        HlsPackagingProgressTracker tracker = new HlsPackagingProgressTracker(
                List.of("720p"), snapshots::add
        );

        try (var res = engine.packageVideoOnlySource(
                videoSource,
                HlsRequestedRenditions.ofTiers(Set.of(HlsVideoRenditionTier.P720)),
                HlsStorageKeyFormat.V2,
                tracker,
                () -> false
        )) {
            assertThat(res.verificationReport().objectCount()).isGreaterThanOrEqualTo(4);
        }

        assertThat(snapshots).anyMatch(s -> s.phase() == HlsPackagingProgressPhase.PROBING_SOURCE);
        assertThat(snapshots).anyMatch(s -> s.phase() == HlsPackagingProgressPhase.ENCODING_VIDEO
                && s.encodedSeconds() != null && s.encodedSeconds() > 0.0
                && s.encodePercent() != null && s.encodePercent() > 0
                && s.overallPercent() == null);
        assertThat(snapshots).anyMatch(s -> s.phase() == HlsPackagingProgressPhase.VERIFYING_VIDEO
                && s.overallPercent() == null);
        assertThat(snapshots).allSatisfy(s -> {
            String json = s.toBoundedJson();
            assertThat(json.length()).isLessThanOrEqualTo(HlsPackagingProgressSnapshot.MAX_JSON_LENGTH);
            assertThat(HlsPackagingProgressSnapshot.fromJsonOrNull(json)).isEqualTo(s);
        });
    }

    @Test
    void corrective01R1RealStreamingSpoolCoordinatorInitializesAndStreamsFfmpegProgress(@TempDir Path tempDir) throws Exception {
        boolean ffmpegRequired = Boolean.getBoolean("screen.ffmpeg.ci.required");
        boolean ffmpegAvailable = isFfmpegAvailable();
        if (!ffmpegRequired) {
            assumeTrue(ffmpegAvailable, "ffmpeg/ffprobe not available in local PATH.");
        } else {
            assertThat(ffmpegAvailable).as("screen.ffmpeg.ci.required=true requires ffmpeg/ffprobe").isTrue();
        }

        Path sourceDir = Files.createDirectories(tempDir.resolve("src-spool"));
        Path scratchDir = Files.createDirectories(tempDir.resolve("scratch-spool"));
        Path videoSource = sourceDir.resolve("sample-spool-progress.mp4");
        generateSyntheticMp4(videoSource);

        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2,
                Duration.ofSeconds(120), Duration.ofSeconds(30),
                scratchDir, 1024L * 1024L, "ultrafast", 2
        );
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(props, runner);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                props, new HlsFfmpegExecutionGate(1), probe, packager, verifier
        );

        Map<String, byte[]> stored = new ConcurrentHashMap<>();
        HlsDualDestinationStoragePort storagePort = new HlsDualDestinationStoragePort() {
            @Override public String configuredBucketFor(HlsStorageDestination d) { return "kiemlai-hls-public"; }
            @Override public Optional<String> resolvePublicCdnBaseUrl() { return Optional.of("https://hls.kiemlaiuni.com"); }
            @Override public void putImmutableTypedArtifact(HlsStorageDestination d, String b, HlsTypedArtifactDescriptor desc, Path f, BooleanSupplier a) {
                try { stored.put(desc.objectKey().value(), Files.readAllBytes(f)); } catch (Exception e) { throw new RuntimeException(e); }
            }
            @Override public HlsTypedPackageVerification uploadAndVerifyTypedPackage(HlsTypedPackageUploadCommand cmd) {
                throw new AssertionError("Streaming spool path must run instead of batch upload when opted in!");
            }
            @Override public HlsTypedPackageVerification verifyRemoteTypedPackage(HlsTypedRemoteVerificationCommand cmd) {
                HlsTypedPackageManifest m = cmd.expectedManifest();
                return HlsTypedPackageVerification.fromRemoteVerification(cmd.bucketName(), m,
                        new HlsTypedPackageVerification.RemoteVerificationEvidence(
                                HlsRemoteIntegrityProof.STREAMED_GET_MANIFESTS_AND_INITS_WITH_EXACT_LISTING,
                                true, true, true, 2, m.entryManifestSha256(), m.totalSizeBytes(), m.objectCount(), Instant.now()));
            }
            @Override public void putImmutablePublicTextArtifact(StorageKey k, byte[] c, MimeType m, String cc) {}
        };

        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        when(trackPort.findReadyPackage(any(), eq(1), any(), any())).thenReturn(Optional.empty());
        when(trackPort.saveNewReadyPackage(any())).thenAnswer(inv -> inv.getArgument(0));

        HlsSpoolUploaderProperties spoolProps = new HlsSpoolUploaderProperties(
                true, 16, 8L * 1024L * 1024L, 32L * 1024L * 1024L, 2, 30L, 1, true
        );
        HybridHlsPackagingCoordinator coordinator = new HybridHlsPackagingCoordinator(
                engine, storagePort, trackPort, HlsStorageKeyFormat.V2, spoolProps
        );

        List<HlsPackagingProgressSnapshot> snapshots = new ArrayList<>();
        HlsPackagingProgressTracker tracker = new HlsPackagingProgressTracker(
                List.of("720p"), snapshots::add
        );

        UUID videoAssetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        var pkg = coordinator.ensureVideoOnlyPackagedOnce(
                videoAssetId, verId, 1, videoSource, "lease-1", t -> true,
                null, null, () -> {}, HlsRequestedRenditions.ofTiers(Set.of(HlsVideoRenditionTier.P720)),
                tracker
        );
        assertThat(pkg.status()).isEqualTo("READY");
        assertThat(snapshots).anyMatch(s -> s.phase() == HlsPackagingProgressPhase.PROBING_SOURCE);
        assertThat(snapshots).anyMatch(s -> s.phase() == HlsPackagingProgressPhase.ENCODING_VIDEO
                && s.encodedSeconds() != null && s.encodedSeconds() > 0.0
                && s.encodePercent() != null && s.encodePercent() > 0
                && s.overallPercent() == null);
        assertThat(snapshots).anyMatch(s -> s.phase() == HlsPackagingProgressPhase.UPLOADING_VIDEO
                && s.uploadedFiles() > 0);
        assertThat(snapshots).anyMatch(s -> s.phase() == HlsPackagingProgressPhase.VERIFYING_VIDEO
                && s.sourceFenced());
        assertThat(snapshots).anyMatch(s -> s.tiers().stream()
                .anyMatch(t -> "720p".equals(t.id()) && t.completedSegments() != null && t.completedSegments() > 0));
    }

    private static boolean isFfmpegAvailable() {
        try {
            Process p1 = new ProcessBuilder("ffmpeg", "-version").start();
            Process p2 = new ProcessBuilder("ffprobe", "-version").start();
            return p1.waitFor() == 0 && p2.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static void generateSyntheticMp4(Path output) throws Exception {
        Process p = new ProcessBuilder(
                "ffmpeg", "-y", "-nostdin", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=4",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-an",
                "-movflags", "+faststart",
                output.toString()
        ).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as("Synthetic MP4 generation failed: %s", out).isEqualTo(0);
    }
}
