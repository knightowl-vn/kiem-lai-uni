package com.universe.media.infrastructure.hls;

import com.universe.media.application.exceptions.StorageException;
import com.universe.media.application.exceptions.StorageObjectAlreadyExistsException;
import com.universe.media.application.hls.HybridHlsPackagingCoordinator;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsPhysicalUploadLifecycleObserver;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsVideoRenditionTier;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CP06-D verification suite for Bounded Concurrent HLS Spool Uploader:
 * real FFmpeg concurrent spool vs batch benchmark, strict stage ordering, pre-eviction BMFF
 * verification, hard scratch cap abort, transient retry, 412 conflict fail-closed, LF-02 source
 * stability barrier, lease-loss cancellation/drain, and dormant default verification.
 */
class HlsBoundedConcurrentSpoolUploaderTest {

    private static final StorageProviderId R2_HLS = StorageProviderId.of("r2-hls");

    @Test
    void realFfmpegConcurrentSpoolUploadsEvictsAndOutperformsBatchPeakScratch(@TempDir Path tempDir) throws Exception {
        boolean ffmpegRequired = Boolean.getBoolean("screen.ffmpeg.ci.required");
        boolean ffmpegAvailable = isFfmpegAvailable();
        if (!ffmpegRequired) {
            assumeTrue(ffmpegAvailable, "ffmpeg/ffprobe not available in local PATH.");
        } else {
            assertThat(ffmpegAvailable).as("screen.ffmpeg.ci.required=true requires ffmpeg/ffprobe").isTrue();
        }

        Path sourceDir = Files.createDirectories(tempDir.resolve("src"));
        Path scratchA = Files.createDirectories(tempDir.resolve("scratch-batch"));
        Path scratchB = Files.createDirectories(tempDir.resolve("scratch-spool"));
        // 24s @ 2s segments = 12 segments/tier x 2 tiers = 24 segments -> exercises multiple verification windows (window=3 -> 4 windows/tier = 8 ffprobe windows!)
        Path videoSource = sourceDir.resolve("sample-24s-1080p.mp4");
        generateSyntheticMp4(videoSource, 24);

        HlsRequestedRenditions requested = HlsRequestedRenditions.ofTiers(
                Set.of(HlsVideoRenditionTier.P1080, HlsVideoRenditionTier.P720)
        );

        // --- Option A (Batch encode-then-upload baseline, 2 trials for variability) ---
        HlsPackagingProperties propsA = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2,
                Duration.ofSeconds(180), Duration.ofSeconds(30),
                scratchA, 1024L * 1024L, "ultrafast", 2
        );
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe probeA = new FfprobeMediaSourceProbe(propsA, runner);
        FfmpegHlsPackager packagerA = new FfmpegHlsPackager(propsA, runner);
        LocalHlsPackageVerifier verifierA = new LocalHlsPackageVerifier(probeA);
        LocalFfmpegHlsPackagingEngine engineA = new LocalFfmpegHlsPackagingEngine(
                propsA, new HlsFfmpegExecutionGate(1), probeA, packagerA, verifierA
        );

        long batchPeakScratchBytes = 0L;
        int batchObjectCount = 0;
        long batchTotalBytes = 0L;
        long[] batchWallTrials = new long[2];
        for (int trial = 0; trial < 2; trial++) {
            long batchStartNanos = System.nanoTime();
            try (var batchRes = engineA.packageVideoOnlySource(videoSource, requested, HlsStorageKeyFormat.V2)) {
                batchPeakScratchBytes = batchRes.verificationReport().totalSizeBytes();
                batchObjectCount = batchRes.verificationReport().objectCount();
                batchTotalBytes = batchRes.verificationReport().totalSizeBytes();
                long simulatedUploadMs = (long) Math.ceil(batchObjectCount / 4.0) * 30L;
                Thread.sleep(simulatedUploadMs);
            }
            batchWallTrials[trial] = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - batchStartNanos);
        }

        // --- Option B (Final Gate01 R3 Bounded Concurrent Spool with Multi-Segment FFprobe Windows, 2 trials) ---
        HlsPackagingProperties propsB = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2,
                Duration.ofSeconds(180), Duration.ofSeconds(30),
                scratchB, 1024L * 1024L, "ultrafast", 2
        );
        FfprobeMediaSourceProbe probeB = new FfprobeMediaSourceProbe(propsB, runner);
        FfmpegHlsPackager packagerB = new FfmpegHlsPackager(propsB, runner);
        LocalHlsPackageVerifier verifierB = new LocalHlsPackageVerifier(probeB);
        LocalFfmpegHlsPackagingEngine engineB = new LocalFfmpegHlsPackagingEngine(
                propsB, new HlsFfmpegExecutionGate(1), probeB, packagerB, verifierB
        );

        HlsSpoolUploaderProperties spoolProps = new HlsSpoolUploaderProperties(
                true, 32, 16L * 1024L * 1024L, 64L * 1024L * 1024L, 4, 30L, 2, true, 3, 8L * 1024L * 1024L
        );

        LocalFfmpegHlsPackagingEngine.SpoolVideoPackagingResult lastSpoolRes = null;
        InMemoryRecordingStoragePort lastStoragePort = null;
        for (int trial = 0; trial < 2; trial++) {
            InMemoryRecordingStoragePort storagePort = new InMemoryRecordingStoragePort(30L);
            AtomicInteger lifecycleStarted = new AtomicInteger();
            AtomicInteger lifecycleClosed = new AtomicInteger();
            HlsPhysicalUploadLifecycleObserver observer = () -> {
                lifecycleStarted.incrementAndGet();
                return lifecycleClosed::incrementAndGet;
            };
            AtomicBoolean stabilityBarrierCalled = new AtomicBoolean(false);

            UUID videoAssetId = UUID.randomUUID();
            UUID packageUuid = UUID.randomUUID();
            long spoolStartNanos = System.nanoTime();
            LocalFfmpegHlsPackagingEngine.SpoolVideoPackagingResult spoolRes = engineB.packageVideoOnlySourceWithSpool(
                    videoSource,
                    requested,
                    HlsStorageKeyFormat.V2,
                    videoAssetId,
                    1,
                    packageUuid,
                    R2_HLS,
                    HlsStorageDestination.PUBLIC_HLS,
                    "kiemlai-hls-public",
                    spoolProps,
                    storagePort,
                    () -> true,
                    observer,
                    () -> stabilityBarrierCalled.set(true),
                    null,
                    null,
                    null
            );
            long spoolWallMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - spoolStartNanos);
            var metrics = spoolRes.spoolResult().finalMetrics();

            assertThat(stabilityBarrierCalled.get()).isTrue();
            assertThat(lifecycleStarted.get()).isEqualTo(1);
            assertThat(lifecycleClosed.get()).isEqualTo(1);
            assertThat(spoolRes.spoolResult().manifest().objectCount()).isEqualTo(batchObjectCount);
            assertThat(metrics.evictedFiles()).isEqualTo(batchObjectCount - 3);
            assertThat(spoolRes.spoolResult().finalArtifactStates().values())
                    .allMatch(st -> st == BoundedHlsSpoolUploader.ArtifactSpoolState.EVICTED);
            // Multi-window FFprobe verification actually executed across multiple windows (>= 4 windows across 2 tiers)!
            assertThat(metrics.ffprobeInvocationCount()).isGreaterThanOrEqualTo(4);
            assertThat(metrics.peakScratchBytes()).isLessThan(batchPeakScratchBytes);
            assertThat(metrics.encodeUploadOverlapObserved()).isTrue();

            System.out.printf(
                    "[FINAL-GATE01 BENCHMARK trial=%d] 24s 1080p+720p (2s segs, win=3, %d objects, %d bytes): "
                            + "batchWall=%dms batchPeak=%dB | spoolWall=%dms ffmpegWall=%dms spoolPeak=%dB (red=%.1f%%) "
                            + "ffprobeCalls=%d ffprobeWall=%dms peakVerifRetained=%dB peakQueued=%dB peakInFlight=%dB overlap=%s%n",
                    trial + 1, batchObjectCount, batchTotalBytes,
                    batchWallTrials[trial], batchPeakScratchBytes,
                    spoolWallMs, spoolRes.encodeElapsedMillis(), metrics.peakScratchBytes(),
                    100.0 * (1.0 - (double) metrics.peakScratchBytes() / Math.max(1L, batchPeakScratchBytes)),
                    metrics.ffprobeInvocationCount(), metrics.ffprobeTotalWallMillis(),
                    metrics.peakVerificationRetainedBytes(), metrics.peakUploadQueuedBytes(),
                    metrics.peakInFlightBytes(), metrics.encodeUploadOverlapObserved()
            );
            lastSpoolRes = spoolRes;
            lastStoragePort = storagePort;
        }

        // Zero .tmp files uploaded, master.m3u8 strictly last, playlists strictly after all binaries
        List<String> uploadOrder = lastStoragePort.uploadOrderRelPaths();
        assertThat(uploadOrder).noneMatch(p -> p.endsWith(".tmp"));
        assertThat(uploadOrder.get(uploadOrder.size() - 1)).isEqualTo("master.m3u8");
        int firstPlaylistIdx = -1;
        int lastBinaryIdx = -1;
        for (int i = 0; i < uploadOrder.size(); i++) {
            String p = uploadOrder.get(i);
            if (p.endsWith(".m3u8") && firstPlaylistIdx < 0) {
                firstPlaylistIdx = i;
            }
            if (p.endsWith(".m4s") || p.endsWith(".mp4")) {
                lastBinaryIdx = i;
            }
        }
        assertThat(lastBinaryIdx).isGreaterThan(0);
        assertThat(firstPlaylistIdx).isGreaterThan(lastBinaryIdx);

        // Scratch directory completely cleaned after attempt close
        try (var stream = Files.list(scratchB)) {
            assertThat(stream.toList()).isEmpty();
        }
        assertThat(lastSpoolRes).isNotNull();
    }

    @Test
    void rejectsCorruptSegmentBeforeUploadAndEviction(@TempDir Path tempDir) throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("pkg"));
        Path tierDir = Files.createDirectories(root.resolve("1080p"));
        // Corrupt .m4s (non-BMFF garbage bytes)
        Path corruptSeg = tierDir.resolve("seg_00001.m4s");
        Files.write(corruptSeg, "NOT_A_VALID_BMFF_SEGMENT_PAYLOAD".getBytes(StandardCharsets.UTF_8));

        HlsLadderPlanner.HlsPackagingPlan plan = syntheticPlan1080p();
        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofVideoOnly(
                UUID.randomUUID(), 1, UUID.randomUUID(), R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
        );
        InMemoryRecordingStoragePort storage = new InMemoryRecordingStoragePort(0L);
        BoundedHlsSpoolUploader uploader = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 2L * 1024L * 1024L, 4L * 1024L * 1024L, 2, 25L, 1),
                storage,
                new LocalHlsPackageVerifier(mock(FfprobeMediaSourceProbe.class))
        );

        try (var session = uploader.startVideoOnlySession(root, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(null))
                    .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class);
        }
        assertThat(storage.uploadOrderRelPaths()).isEmpty();
        assertThat(corruptSeg).exists(); // Never evicted before verification + upload!
    }

    @Test
    void triggersHardSpoolCapAndCancelsEncodeWhenUploaderCannotDrain(@TempDir Path tempDir) throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("pkg-cap"));
        Path tierDir = Files.createDirectories(root.resolve("1080p"));
        // Seed 2 valid BMFF segments totaling ~1.2 MiB against hardSpoolCapBytes = 1 MiB
        Files.write(tierDir.resolve("seg_00001.m4s"), validSyntheticSegmentBytes(650 * 1024));
        Files.write(tierDir.resolve("seg_00002.m4s"), validSyntheticSegmentBytes(650 * 1024));

        HlsLadderPlanner.HlsPackagingPlan plan = syntheticPlan1080p();
        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofVideoOnly(
                UUID.randomUUID(), 1, UUID.randomUUID(), R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
        );
        InMemoryRecordingStoragePort storage = new InMemoryRecordingStoragePort(0L);
        // Blocker uploader that stalls until aborted
        CountDownLatch uploadEntered = new CountDownLatch(1);
        BoundedHlsSpoolUploader.SingleArtifactUploader stalledUploader = (dest, bkt, desc, file, abortCheck) -> {
            uploadEntered.countDown();
            while (!abortCheck.getAsBoolean()) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        };

        BoundedHlsSpoolUploader uploader = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 4, 1024L * 1024L, 1024L * 1024L, 1, 25L, 0),
                storage,
                stalledUploader,
                new LocalHlsPackageVerifier(mock(FfprobeMediaSourceProbe.class)),
                LocalHlsPackageInventory.DEFAULT_MAX_SINGLE_OBJECT_BYTES,
                LocalHlsPackageInventory.DEFAULT_MAX_OBJECT_COUNT
        );

        try (var session = uploader.startVideoOnlySession(root, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            long deadline = System.currentTimeMillis() + 3000;
            while (!session.shouldCancelEncode() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertThat(session.shouldCancelEncode()).isTrue();
            assertThat(session.metricsSnapshot().hardCapTriggered()).isTrue();
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(null))
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("hardSpoolCapBytes");
        }
    }

    @Test
    void retriesTransientUploadFailureAndFailsClosedOn412Conflict(@TempDir Path tempDir) throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("pkg-retry"));
        Path tierDir = Files.createDirectories(root.resolve("1080p"));
        Files.write(tierDir.resolve("init_0.mp4"), validSyntheticInitBytes());
        Files.write(tierDir.resolve("seg_00001.m4s"), validSyntheticSegmentBytes(256));
        Files.writeString(tierDir.resolve("playlist.m3u8"),
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                        + "#EXT-X-MAP:URI=\"init_0.mp4\"\n#EXTINF:6.000,\nseg_00001.m4s\n#EXT-X-ENDLIST\n");
        Files.writeString(root.resolve("master.m3u8"),
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028\"\n"
                        + "1080p/playlist.m3u8\n");

        HlsLadderPlanner.HlsPackagingPlan plan = syntheticPlan1080p();
        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofVideoOnly(
                UUID.randomUUID(), 1, UUID.randomUUID(), R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
        );
        InMemoryRecordingStoragePort storage = new InMemoryRecordingStoragePort(0L);
        AtomicInteger segAttempts = new AtomicInteger(0);

        BoundedHlsSpoolUploader.SingleArtifactUploader flakyUploader = (dest, bkt, desc, file, abortCheck) -> {
            if (desc.relativePath().endsWith("seg_00001.m4s") && segAttempts.incrementAndGet() == 1) {
                throw new StorageException("Simulated transient 503 network blip");
            }
            storage.putImmutableTypedArtifact(dest, bkt, desc, file, abortCheck);
        };

        BoundedHlsSpoolUploader uploader = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 25L, 2),
                storage,
                flakyUploader,
                new LocalHlsPackageVerifier(mockValid1080pProbe()),
                LocalHlsPackageInventory.DEFAULT_MAX_SINGLE_OBJECT_BYTES,
                LocalHlsPackageInventory.DEFAULT_MAX_OBJECT_COUNT
        );

        try (var session = uploader.startVideoOnlySession(root, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            var completed = session.drainVerifyAndPublishManifests(() -> {});
            assertThat(segAttempts.get()).isEqualTo(2);
            assertThat(completed.manifest().objectCount()).isEqualTo(4);
        }

        // Now verify 412 StorageObjectAlreadyExistsException is NOT retried and file is NOT evicted
        Path root412 = Files.createDirectories(tempDir.resolve("pkg-412"));
        Path tier412 = Files.createDirectories(root412.resolve("1080p"));
        Files.write(tier412.resolve("init_0.mp4"), validSyntheticInitBytes());
        Path seg412 = tier412.resolve("seg_00001.m4s");
        Files.write(seg412, validSyntheticSegmentBytes(256));
        AtomicInteger conflictAttempts = new AtomicInteger(0);
        BoundedHlsSpoolUploader conflictUploader = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 1, 25L, 3),
                storage,
                (dest, bkt, desc, file, abortCheck) -> {
                    conflictAttempts.incrementAndGet();
                    throw new StorageObjectAlreadyExistsException(desc.objectKey());
                },
                new LocalHlsPackageVerifier(mockValid1080pProbe()),
                LocalHlsPackageInventory.DEFAULT_MAX_SINGLE_OBJECT_BYTES,
                LocalHlsPackageInventory.DEFAULT_MAX_OBJECT_COUNT
        );

        try (var session = conflictUploader.startVideoOnlySession(root412, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(null))
                    .isInstanceOf(StorageObjectAlreadyExistsException.class);
        }
        assertThat(conflictAttempts.get()).isEqualTo(1); // Zero retries on terminal 412 conflict!
        assertThat(seg412).exists(); // Never evicted on failure!
    }

    @Test
    void enforcesLf02SourceStabilityBarrierBeforeManifestUploadAndLeaseLossCancels(@TempDir Path tempDir) throws Exception {
        Path root = Files.createDirectories(tempDir.resolve("pkg-lf02"));
        Path tierDir = Files.createDirectories(root.resolve("1080p"));
        Files.write(tierDir.resolve("init_0.mp4"), validSyntheticInitBytes());
        Files.write(tierDir.resolve("seg_00001.m4s"), validSyntheticSegmentBytes(256));
        Files.writeString(tierDir.resolve("playlist.m3u8"),
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                        + "#EXT-X-MAP:URI=\"init_0.mp4\"\n#EXTINF:6.000,\nseg_00001.m4s\n#EXT-X-ENDLIST\n");
        Files.writeString(root.resolve("master.m3u8"),
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028\"\n"
                        + "1080p/playlist.m3u8\n");

        HlsLadderPlanner.HlsPackagingPlan plan = syntheticPlan1080p();
        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofVideoOnly(
                UUID.randomUUID(), 1, UUID.randomUUID(), R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
        );
        InMemoryRecordingStoragePort storage = new InMemoryRecordingStoragePort(0L);
        BoundedHlsSpoolUploader uploader = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 25L, 1),
                storage,
                new LocalHlsPackageVerifier(mockValid1080pProbe())
        );

        try (var session = uploader.startVideoOnlySession(root, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(() -> {
                throw new IllegalStateException("LF-02 source SHA-256 mutated during encode");
            })).isInstanceOf(IllegalStateException.class).hasMessageContaining("LF-02");
        }
        // Stage 2 playlists and Stage 3 master.m3u8 MUST NEVER be uploaded when LF-02 fails!
        assertThat(storage.uploadOrderRelPaths()).noneMatch(p -> p.endsWith(".m3u8"));
        assertThat(storage.verifyRemoteCalled.get()).isFalse();

        // Lease loss cancels cleanly and releases lifecycle observer
        AtomicBoolean leaseAlive = new AtomicBoolean(true);
        AtomicBoolean handleClosed = new AtomicBoolean(false);
        try (var session = uploader.startVideoOnlySession(
                root, plan, identity, "kiemlai-hls-public", leaseAlive::get,
                () -> () -> handleClosed.set(true), null
        )) {
            leaseAlive.set(false);
            assertThat(session.shouldCancelEncode()).isTrue();
        }
        assertThat(handleClosed.get()).isTrue();

        // Dormant default check
        assertThat(HlsSpoolUploaderProperties.disabledDefaults().enabled()).isFalse();
        assertThat(HlsSpoolUploaderProperties.disabledDefaults().allowPreLf02PublicBinaryUpload()).isFalse();
        HybridHlsPackagingCoordinator defaultCoord = new HybridHlsPackagingCoordinator(
                mock(LocalFfmpegHlsPackagingEngine.class),
                storage,
                mock(MediaHlsTrackPackagePort.class)
        );
        assertThat(defaultCoord.isStreamingSpoolEnabled()).isFalse();
    }

    @Test
    void corrective01R3RejectsWrongResolutionWrongCodecAndMultiStreamInSpoolBeforeUploadOrReady(@TempDir Path tempDir) throws Exception {
        HlsLadderPlanner.HlsPackagingPlan plan = syntheticPlan1080p();
        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofVideoOnly(
                UUID.randomUUID(), 1, UUID.randomUUID(), R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
        );

        // Case 1: 720p stream masquerading as 1080p tier in spool
        Path wrongResRoot = seedSynthetic1080pPackage(tempDir.resolve("wrong-res"));
        FfprobeMediaSourceProbe wrongResProbe = mock(FfprobeMediaSourceProbe.class);
        when(wrongResProbe.probeHlsMediaPlaylist(any())).thenReturn(
                new FfprobeMediaSourceProbe.HlsPlaylistProbe(1, "video", "h264", 1280, 720, 0, 0, 6.0, 144)
        );
        InMemoryRecordingStoragePort storage1 = new InMemoryRecordingStoragePort(0L);
        BoundedHlsSpoolUploader u1 = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 25L, 0),
                storage1, new LocalHlsPackageVerifier(wrongResProbe)
        );
        try (var session = u1.startVideoOnlySession(wrongResRoot, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(null))
                    .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                    .hasMessageContaining("dimension mismatch");
        }
        assertThat(storage1.uploadOrderRelPaths()).isEmpty();

        // Case 2: Wrong codec (hevc instead of h264) rejected before upload
        Path wrongCodecRoot = seedSynthetic1080pPackage(tempDir.resolve("wrong-codec"));
        FfprobeMediaSourceProbe wrongCodecProbe = mock(FfprobeMediaSourceProbe.class);
        when(wrongCodecProbe.probeHlsMediaPlaylist(any())).thenReturn(
                new FfprobeMediaSourceProbe.HlsPlaylistProbe(1, "video", "hevc", 1920, 1080, 0, 0, 6.0, 144)
        );
        InMemoryRecordingStoragePort storage2 = new InMemoryRecordingStoragePort(0L);
        BoundedHlsSpoolUploader u2 = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 25L, 0),
                storage2, new LocalHlsPackageVerifier(wrongCodecProbe)
        );
        try (var session = u2.startVideoOnlySession(wrongCodecRoot, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(null))
                    .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                    .hasMessageContaining("unexpected stream");
        }
        assertThat(storage2.uploadOrderRelPaths()).isEmpty();

        // Case 3: Multi-stream segment (streamCount=2, e.g. embedded audio leaked into VIDEO_ONLY) rejected
        Path twoStreamRoot = seedSynthetic1080pPackage(tempDir.resolve("two-stream"));
        FfprobeMediaSourceProbe twoStreamProbe = mock(FfprobeMediaSourceProbe.class);
        when(twoStreamProbe.probeHlsMediaPlaylist(any())).thenReturn(
                new FfprobeMediaSourceProbe.HlsPlaylistProbe(2, "video", "h264", 1920, 1080, 0, 0, 6.0, 144)
        );
        InMemoryRecordingStoragePort storage3 = new InMemoryRecordingStoragePort(0L);
        BoundedHlsSpoolUploader u3 = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 25L, 0),
                storage3, new LocalHlsPackageVerifier(twoStreamProbe)
        );
        try (var session = u3.startVideoOnlySession(twoStreamRoot, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(null))
                    .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                    .hasMessageContaining("exactly 1 stream");
        }
        assertThat(storage3.uploadOrderRelPaths()).isEmpty();
    }

    @Test
    void corrective01R5DefersLifecycleReleaseAndScratchCleanupWhileInterruptResistantUploaderStillReads(@TempDir Path tempDir) throws Exception {
        Path root = seedSynthetic1080pPackage(tempDir.resolve("pkg-stuck-reader"));
        HlsLadderPlanner.HlsPackagingPlan plan = syntheticPlan1080p();
        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofVideoOnly(
                UUID.randomUUID(), 1, UUID.randomUUID(), R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
        );
        InMemoryRecordingStoragePort storage = new InMemoryRecordingStoragePort(0L);

        CountDownLatch readerEntered = new CountDownLatch(1);
        CountDownLatch releaseReader = new CountDownLatch(1);
        AtomicBoolean fileExistedWhenReaderFinished = new AtomicBoolean(false);
        AtomicBoolean lifecycleReleased = new AtomicBoolean(false);
        AtomicBoolean deferredCleanupRan = new AtomicBoolean(false);

        BoundedHlsSpoolUploader.SingleArtifactUploader interruptResistantUploader = (dest, bkt, desc, file, abortCheck) -> {
            readerEntered.countDown();
            // Simulate an interrupt-resistant I/O read that ignores Thread.interrupt() until unblocked
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline) {
                try {
                    if (releaseReader.await(25, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException ignored) {
                    // Intentionally ignore interrupt to prove shutdown ownership safety
                }
            }
            fileExistedWhenReaderFinished.set(Files.exists(file));
        };

        BoundedHlsSpoolUploader uploader = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 1, 20L, 0, true, 1, 2L * 1024L * 1024L),
                storage,
                interruptResistantUploader,
                new LocalHlsPackageVerifier(mockValid1080pProbe()),
                LocalHlsPackageInventory.DEFAULT_MAX_SINGLE_OBJECT_BYTES,
                LocalHlsPackageInventory.DEFAULT_MAX_OBJECT_COUNT,
                150L
        );

        var session = uploader.startVideoOnlySession(
                root, plan, identity, "kiemlai-hls-public", () -> true,
                () -> () -> lifecycleReleased.set(true), null
        );
        assertThat(readerEntered.await(3, TimeUnit.SECONDS)).isTrue();

        // Trigger abort & close while the uploader thread is still actively reading the local file!
        session.abortAndDrain(new IOException("Simulated upstream failure while uploader blocked"));

        // CRITICAL R5 INVARIANTS: close() returned after grace timeout, but MUST NOT have released
        // lifecycleHandle or executed scratch cleanup while the blocked reader is still alive!
        assertThat(session.isCleanlyDrained()).isFalse();
        assertThat(lifecycleReleased.get()).isFalse();
        boolean ranImmediately = session.runOrDeferScratchCleanup(() -> {
            deferredCleanupRan.set(true);
            try {
                Files.deleteIfExists(root.resolve("1080p/init_0.mp4"));
                Files.deleteIfExists(root.resolve("1080p/seg_00001.m4s"));
            } catch (IOException ignored) {
            }
        });
        assertThat(ranImmediately).isFalse();
        assertThat(deferredCleanupRan.get()).isFalse();
        assertThat(lifecycleReleased.get()).isFalse();

        // Now release the blocked uploader thread and wait for deferred cleanup + lifecycle release
        releaseReader.countDown();
        long waitEnd = System.currentTimeMillis() + 3_000L;
        while ((!lifecycleReleased.get() || !deferredCleanupRan.get()) && System.currentTimeMillis() < waitEnd) {
            Thread.sleep(20);
        }
        assertThat(fileExistedWhenReaderFinished.get()).isTrue();
        assertThat(deferredCleanupRan.get()).isTrue();
        assertThat(lifecycleReleased.get()).isTrue();
        assertThat(session.isCleanlyDrained()).isTrue();
    }

    @Test
    void corrective01R6EnforcesFailClosedPreLf02PublicBinaryUploadPolicy(@TempDir Path tempDir) throws Exception {
        Path fakeSource = tempDir.resolve("source.mp4");
        Files.writeString(fakeSource, "dummy");
        LocalFfmpegHlsPackagingEngine engine = mock(LocalFfmpegHlsPackagingEngine.class);
        HlsDualDestinationStoragePort storage = mock(HlsDualDestinationStoragePort.class);
        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        when(storage.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS)).thenReturn("kiemlai-hls-public");
        when(trackPort.findReadyPackage(any(), org.mockito.ArgumentMatchers.eq(1), any(), any())).thenReturn(Optional.empty());

        // Streaming spool enabled, BUT allowPreLf02PublicBinaryUpload=false (default fail-closed!)
        HlsSpoolUploaderProperties failClosedSpoolProps = new HlsSpoolUploaderProperties(
                true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 50L, 1, false
        );
        HybridHlsPackagingCoordinator coord = new HybridHlsPackagingCoordinator(
                engine, storage, trackPort, HlsStorageKeyFormat.V2, failClosedSpoolProps
        );

        when(engine.packageVideoOnlySource(any(), any(), any())).thenThrow(new IOException("batch-path-invoked"));

        // With an active LF-02 source stability check, coordinator MUST fail closed to batch mode (never call spool!)
        assertThatThrownBy(() -> coord.ensureVideoOnlyPackagedOnce(
                UUID.randomUUID(), UUID.randomUUID(), 1, fakeSource, "lease-1", t -> true,
                null, null, () -> {}, HlsRequestedRenditions.ofTiers(Set.of(HlsVideoRenditionTier.P1080)), null
        )).hasMessageContaining("batch-path-invoked");

        org.mockito.Mockito.verify(engine, org.mockito.Mockito.never()).packageVideoOnlySourceWithSpool(
                any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any()
        );
    }

    @Test
    void finalGate01R6EnforcesVisibilityPolicyRoutingPrivateAudioExclusionAndSafeAbort(@TempDir Path tempDir) throws Exception {
        Path fakeSource = tempDir.resolve("source.mp4");
        Files.writeString(fakeSource, "dummy");
        HlsDualDestinationStoragePort storage = mock(HlsDualDestinationStoragePort.class);
        MediaHlsTrackPackagePort trackPort = mock(MediaHlsTrackPackagePort.class);
        when(storage.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS)).thenReturn("kiemlai-hls-public");
        when(storage.configuredBucketFor(HlsStorageDestination.PRIVATE_HLS)).thenReturn("kiemlai-hls-private");
        when(trackPort.findReadyPackage(any(), org.mockito.ArgumentMatchers.eq(1), any(), any())).thenReturn(Optional.empty());

        // 1. Default dormant configuration (enabled=false, allowPreLf02PublicBinaryUpload=false) ALWAYS uses batch mode
        HlsSpoolUploaderProperties defaults = HlsSpoolUploaderProperties.disabledDefaults();
        assertThat(defaults.enabled()).isFalse();
        assertThat(defaults.allowPreLf02PublicBinaryUpload()).isFalse();
        LocalFfmpegHlsPackagingEngine engineDefault = mock(LocalFfmpegHlsPackagingEngine.class);
        when(engineDefault.packageVideoOnlySource(any(), any(), any())).thenThrow(new IOException("default-batch-invoked"));
        HybridHlsPackagingCoordinator coordDefault = new HybridHlsPackagingCoordinator(
                engineDefault, storage, trackPort, HlsStorageKeyFormat.V2, defaults
        );
        assertThatThrownBy(() -> coordDefault.ensureVideoOnlyPackagedOnce(
                UUID.randomUUID(), UUID.randomUUID(), 1, fakeSource, "lease-1", t -> true,
                null, null, () -> {}, HlsRequestedRenditions.ofTiers(Set.of(HlsVideoRenditionTier.P1080)), null
        )).hasMessageContaining("default-batch-invoked");
        org.mockito.Mockito.verify(engineDefault, org.mockito.Mockito.never()).packageVideoOnlySourceWithSpool(
                any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any()
        );

        // 2. Explicit opt-in (enabled=true, allowPreLf02PublicBinaryUpload=true) routes VIDEO_ONLY to spool,
        //    and LF-02 source mutation failure aborts without READY publication or remote deletion.
        HlsSpoolUploaderProperties optIn = new HlsSpoolUploaderProperties(
                true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 50L, 1, true, 8, 4L * 1024L * 1024L
        );
        LocalFfmpegHlsPackagingEngine engineOptIn = mock(LocalFfmpegHlsPackagingEngine.class);
        when(engineOptIn.packageVideoOnlySourceWithSpool(
                any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any()
        )).thenAnswer(inv -> {
            Runnable postEncodeBarrier = inv.getArgument(13);
            if (postEncodeBarrier != null) {
                postEncodeBarrier.run();
            }
            throw new AssertionError("Expected LF-02 barrier to abort before returning spool result");
        });
        HybridHlsPackagingCoordinator coordOptIn = new HybridHlsPackagingCoordinator(
                engineOptIn, storage, trackPort, HlsStorageKeyFormat.V2, optIn
        );
        assertThatThrownBy(() -> coordOptIn.ensureVideoOnlyPackagedOnce(
                UUID.randomUUID(), UUID.randomUUID(), 1, fakeSource, "lease-1", t -> true,
                null, null,
                () -> { throw new IllegalStateException("LF-02 source hash mutated during encode"); },
                HlsRequestedRenditions.ofTiers(Set.of(HlsVideoRenditionTier.P1080)), null
        )).hasMessageContaining("LF-02 source hash mutated during encode");
        org.mockito.Mockito.verify(trackPort, org.mockito.Mockito.never()).saveNewReadyPackage(any());
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).verifyRemoteTypedPackage(any());

        // 3. PRIVATE_HLS audio packaging NEVER uses public streaming spool even with explicit video opt-in
        LocalFfmpegHlsPackagingEngine engineAudio = mock(LocalFfmpegHlsPackagingEngine.class);
        when(engineAudio.packageAudioOnlySource(any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(), any(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenThrow(new IOException("private-audio-batch-invoked"));
        HybridHlsPackagingCoordinator coordAudio = new HybridHlsPackagingCoordinator(
                engineAudio, storage, trackPort, HlsStorageKeyFormat.V2, optIn
        );
        assertThatThrownBy(() -> coordAudio.packageAudioOnlyTrack(
                UUID.randomUUID(), UUID.randomUUID(), 1, fakeSource, HlsStorageDestination.PRIVATE_HLS,
                UUID.randomUUID(), 0, 120.0, 2.0, 6, "lease-1", t -> true, null, null,
                HybridHlsPackagingCoordinator.SourceStabilityCheck.NO_OP
        )).hasMessageContaining("private-audio-batch-invoked");
        org.mockito.Mockito.verify(engineAudio, org.mockito.Mockito.never()).packageVideoOnlySourceWithSpool(
                any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any()
        );
    }

    @Test
    void finalGate01R3NegativeVerificationDetectsPostFirstSegmentCorruptionWindow2FailureInitMismatchNonMonotonicTfdtAndMissingSegments(@TempDir Path tempDir) throws Exception {
        HlsLadderPlanner.HlsPackagingPlan plan = syntheticPlan1080p();
        UUID pkgUuid = UUID.randomUUID();
        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofVideoOnly(
                UUID.randomUUID(), 1, pkgUuid, R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
        );

        // Negative 1: First window (seg_00001..seg_00002) valid & uploaded, LATER segment seg_00003 truncated/corrupt!
        Path laterCorruptRoot = Files.createDirectories(tempDir.resolve("neg-later-corrupt"));
        Path tier1 = Files.createDirectories(laterCorruptRoot.resolve("1080p"));
        Files.write(tier1.resolve("init_0.mp4"), validSyntheticInitBytes());
        Files.write(tier1.resolve("seg_00001.m4s"), validSyntheticSegmentBytesWithTfdt(256, 0L));
        Files.write(tier1.resolve("seg_00002.m4s"), validSyntheticSegmentBytesWithTfdt(256, 90000L));
        Files.write(tier1.resolve("seg_00003.m4s"), "CORRUPT_LATER_SEGMENT".getBytes(StandardCharsets.UTF_8));
        InMemoryRecordingStoragePort s1 = new InMemoryRecordingStoragePort(0L);
        BoundedHlsSpoolUploader u1 = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 20L, 0, true, 2, 2L * 1024L * 1024L),
                s1, new LocalHlsPackageVerifier(mockValid1080pProbe())
        );
        try (var session = u1.startVideoOnlySession(laterCorruptRoot, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(null))
                    .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                    .hasMessageContaining("BMFF");
        }
        assertThat(s1.uploadOrderRelPaths()).noneMatch(p -> p.endsWith(".m3u8"));
        assertThat(s1.verifyRemoteCalled.get()).isFalse();

        // Negative 2: Window 0 passes FFprobe & uploads earlier segments, Window 1 (later group) fails FFprobe (wrong resolution / 0 packets)!
        Path win2FailRoot = Files.createDirectories(tempDir.resolve("neg-win2-probe-fail"));
        Path tier2 = Files.createDirectories(win2FailRoot.resolve("1080p"));
        Files.write(tier2.resolve("init_0.mp4"), validSyntheticInitBytes());
        Files.write(tier2.resolve("seg_00001.m4s"), validSyntheticSegmentBytesWithTfdt(256, 0L));
        Files.write(tier2.resolve("seg_00002.m4s"), validSyntheticSegmentBytesWithTfdt(256, 90000L));
        Files.write(tier2.resolve("seg_00003.m4s"), validSyntheticSegmentBytesWithTfdt(256, 180000L));
        Files.write(tier2.resolve("seg_00004.m4s"), validSyntheticSegmentBytesWithTfdt(256, 270000L));
        FfprobeMediaSourceProbe win2FailProbe = mock(FfprobeMediaSourceProbe.class);
        AtomicInteger probeCalls = new AtomicInteger(0);
        when(win2FailProbe.probeHlsMediaPlaylist(any())).thenAnswer(inv -> {
            if (probeCalls.incrementAndGet() == 1) {
                return new FfprobeMediaSourceProbe.HlsPlaylistProbe(1, "video", "h264", 1920, 1080, 0, 0, 12.0, 288);
            }
            // Window 2 fails packet count / codec check!
            return new FfprobeMediaSourceProbe.HlsPlaylistProbe(1, "video", "h264", 1920, 1080, 0, 0, 0.0, 0);
        });
        InMemoryRecordingStoragePort s2 = new InMemoryRecordingStoragePort(0L);
        BoundedHlsSpoolUploader u2 = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 20L, 0, true, 2, 2L * 1024L * 1024L),
                s2, new LocalHlsPackageVerifier(win2FailProbe)
        );
        try (var session = u2.startVideoOnlySession(win2FailRoot, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(null))
                    .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                    .hasMessageContaining("window#1")
                    .hasMessageContaining("packet/duration");
        }
        assertThat(probeCalls.get()).isEqualTo(2);
        // Window 2 segments & manifests MUST NEVER be uploaded or marked READY even though Window 0 uploaded!
        assertThat(s2.uploadOrderRelPaths()).noneMatch(p -> p.contains("seg_00003") || p.contains("seg_00004") || p.endsWith(".m3u8"));
        assertThat(s2.verifyRemoteCalled.get()).isFalse();

        // Negative 3: Non-monotonic tfdt timestamp across segments rejected by final verifier
        Path nonMonoRoot = Files.createDirectories(tempDir.resolve("neg-non-mono-tfdt"));
        Path tier3 = Files.createDirectories(nonMonoRoot.resolve("1080p"));
        Files.write(tier3.resolve("init_0.mp4"), validSyntheticInitBytes());
        Files.write(tier3.resolve("seg_00001.m4s"), validSyntheticSegmentBytesWithTfdt(256, 180000L));
        Files.write(tier3.resolve("seg_00002.m4s"), validSyntheticSegmentBytesWithTfdt(256, 90000L)); // goes backwards!
        Files.writeString(tier3.resolve("playlist.m3u8"),
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                        + "#EXT-X-MAP:URI=\"init_0.mp4\"\n#EXTINF:6.000,\nseg_00001.m4s\n#EXTINF:6.000,\nseg_00002.m4s\n#EXT-X-ENDLIST\n");
        Files.writeString(nonMonoRoot.resolve("master.m3u8"),
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028\"\n1080p/playlist.m3u8\n");
        InMemoryRecordingStoragePort s3 = new InMemoryRecordingStoragePort(0L);
        BoundedHlsSpoolUploader u3 = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 20L, 0, true, 2, 2L * 1024L * 1024L),
                s3, new LocalHlsPackageVerifier(mockValid1080pProbe())
        );
        try (var session = u3.startVideoOnlySession(nonMonoRoot, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(null))
                    .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                    .hasMessageContaining("Non-monotonic spool segment tfdt");
        }
        assertThat(s3.uploadOrderRelPaths()).noneMatch(p -> p.endsWith(".m3u8"));

        // Negative 4: Direct final-barrier checks: unprobed later segment, wrong attemptToken, mismatched init SHA-256, missing playlist segment
        Path manifestOnlyRoot = Files.createDirectories(tempDir.resolve("neg-final-barrier"));
        Path tier4 = Files.createDirectories(manifestOnlyRoot.resolve("1080p"));
        Files.writeString(tier4.resolve("playlist.m3u8"),
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                        + "#EXT-X-MAP:URI=\"init_0.mp4\"\n#EXTINF:6.000,\nseg_00001.m4s\n#EXTINF:6.000,\nseg_00002.m4s\n#EXT-X-ENDLIST\n");
        Files.writeString(manifestOnlyRoot.resolve("master.m3u8"),
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028\"\n1080p/playlist.m3u8\n");

        LocalHlsPackageVerifier directVerifier = new LocalHlsPackageVerifier(mockValid1080pProbe());
        String initSha = "a".repeat(64);
        String otherSha = "b".repeat(64);
        String attemptA = "attempt-A";
        var validInit = new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                "1080p/init_0.mp4", 600, initSha, true, null, pkgUuid, attemptA, "1080p", "1080p/init_0.mp4", initSha, true, 0, 0, 0.0
        );
        var validSeg1 = new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                "1080p/seg_00001.m4s", 1000, "c".repeat(64), false, 0L, pkgUuid, attemptA, "1080p", "1080p/init_0.mp4", initSha, true, 0, 144, 6.0
        );

        // 4a. Later segment missing ffprobeVerified=true -> REJECTED!
        var unprobedSeg2 = new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                "1080p/seg_00002.m4s", 1000, "d".repeat(64), false, 90000L, pkgUuid, attemptA, "1080p", "1080p/init_0.mp4", initSha, false, -1, 0, 0.0
        );
        assertThatThrownBy(() -> directVerifier.verifySpoolFinalizedVideoManifests(
                manifestOnlyRoot, plan, Map.of("1080p/init_0.mp4", validInit, "1080p/seg_00001.m4s", validSeg1, "1080p/seg_00002.m4s", unprobedSeg2),
                pkgUuid, attemptA
        )).isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("lacks mandatory bounded-window ffprobe verification");

        // 4b. Previous-attempt evidence (wrong attemptToken) -> REJECTED!
        var staleAttemptSeg2 = new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                "1080p/seg_00002.m4s", 1000, "d".repeat(64), false, 90000L, pkgUuid, "attempt-OLD", "1080p", "1080p/init_0.mp4", initSha, true, 0, 144, 6.0
        );
        assertThatThrownBy(() -> directVerifier.verifySpoolFinalizedVideoManifests(
                manifestOnlyRoot, plan, Map.of("1080p/init_0.mp4", validInit, "1080p/seg_00001.m4s", validSeg1, "1080p/seg_00002.m4s", staleAttemptSeg2),
                pkgUuid, attemptA
        )).isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("attempt/package ownership mismatch");

        // 4c. Mismatched init SHA-256 association -> REJECTED!
        var mismatchedInitSeg2 = new LocalHlsPackageVerifier.VerifiedSpoolBinary(
                "1080p/seg_00002.m4s", 1000, "d".repeat(64), false, 90000L, pkgUuid, attemptA, "1080p", "1080p/init_0.mp4", otherSha, true, 0, 144, 6.0
        );
        assertThatThrownBy(() -> directVerifier.verifySpoolFinalizedVideoManifests(
                manifestOnlyRoot, plan, Map.of("1080p/init_0.mp4", validInit, "1080p/seg_00001.m4s", validSeg1, "1080p/seg_00002.m4s", mismatchedInitSeg2),
                pkgUuid, attemptA
        )).isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("init association mismatch");

        // 4d. Missing artifact referenced by playlist (seg_00002 absent from uploadedBinaries) -> REJECTED!
        assertThatThrownBy(() -> directVerifier.verifySpoolFinalizedVideoManifests(
                manifestOnlyRoot, plan, Map.of("1080p/init_0.mp4", validInit, "1080p/seg_00001.m4s", validSeg1),
                pkgUuid, attemptA
        )).isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("missing from verified uploads");

        // Negative 5: Unexpected unplanned rendition directory in spool root -> REJECTED!
        Path extraTierRoot = seedSynthetic1080pPackage(tempDir.resolve("neg-extra-tier"));
        Path bogusTier = Files.createDirectories(extraTierRoot.resolve("480p"));
        Files.write(bogusTier.resolve("seg_00001.m4s"), validSyntheticSegmentBytes(256));
        InMemoryRecordingStoragePort s5 = new InMemoryRecordingStoragePort(0L);
        BoundedHlsSpoolUploader u5 = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 2, 20L, 0, true, 2, 2L * 1024L * 1024L),
                s5, new LocalHlsPackageVerifier(mockValid1080pProbe())
        );
        try (var session = u5.startVideoOnlySession(extraTierRoot, plan, identity, "kiemlai-hls-public", () -> true, null, null)) {
            assertThatThrownBy(() -> session.drainVerifyAndPublishManifests(null))
                    .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                    .hasMessageContaining("Unexpected rendition directory");
        }
    }

    @Test
    void finalGate01R3SupportsValidPartialFinalWindowAndSingleRenditionCinematicSourceWithRealFfmpeg(@TempDir Path tempDir) throws Exception {
        boolean ffmpegRequired = Boolean.getBoolean("screen.ffmpeg.ci.required");
        boolean ffmpegAvailable = isFfmpegAvailable();
        if (!ffmpegRequired) {
            assumeTrue(ffmpegAvailable, "ffmpeg/ffprobe not available in local PATH.");
        } else {
            assertThat(ffmpegAvailable).as("screen.ffmpeg.ci.required=true requires ffmpeg/ffprobe").isTrue();
        }

        // 10s cinematic 1920x804 @ 2s segments = 5 segments; window=3 -> Window 0 (3 segs) + partial final Window 1 (2 segs)
        Path sourceDir = Files.createDirectories(tempDir.resolve("src-partial"));
        Path scratchDir = Files.createDirectories(tempDir.resolve("scratch-partial"));
        Path videoSource = sourceDir.resolve("cinematic-10s.mp4");
        Process p = new ProcessBuilder(
                "ffmpeg", "-y", "-nostdin", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc2=size=1920x804:rate=24:duration=10",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-an", "-movflags", "+faststart", videoSource.toString()
        ).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as("Cinematic synthetic MP4 failed: %s", out).isEqualTo(0);

        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2,
                Duration.ofSeconds(120), Duration.ofSeconds(30),
                scratchDir, 1024L * 1024L, "ultrafast", 2
        );
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, runner);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                props, new HlsFfmpegExecutionGate(1), probe, new FfmpegHlsPackager(props, runner), new LocalHlsPackageVerifier(probe)
        );

        InMemoryRecordingStoragePort storage = new InMemoryRecordingStoragePort(15L);
        HlsSpoolUploaderProperties spoolProps = new HlsSpoolUploaderProperties(
                true, 16, 8L * 1024L * 1024L, 32L * 1024L * 1024L, 2, 25L, 1, true, 3, 4L * 1024L * 1024L
        );

        var res = engine.packageVideoOnlySourceWithSpool(
                videoSource,
                HlsRequestedRenditions.ofTiers(Set.of(HlsVideoRenditionTier.P1080)),
                HlsStorageKeyFormat.V2,
                UUID.randomUUID(), 1, UUID.randomUUID(), R2_HLS, HlsStorageDestination.PUBLIC_HLS,
                "kiemlai-hls-public", spoolProps, storage, () -> true, null, () -> {}, null, null, null
        );

        // 5 segments / windowSize 3 -> 2 ffprobe windows (full 3-seg window + partial 2-seg final window)!
        assertThat(res.spoolResult().finalMetrics().ffprobeInvocationCount()).isEqualTo(2);
        assertThat(res.spoolResult().finalArtifactStates().values())
                .allMatch(st -> st == BoundedHlsSpoolUploader.ArtifactSpoolState.EVICTED);
        assertThat(res.plan().videoTiers()).hasSize(1);
        assertThat(res.plan().videoTiers().get(0).width()).isEqualTo(1920);
        assertThat(res.plan().videoTiers().get(0).height()).isEqualTo(804);
        try (var stream = Files.list(scratchDir)) {
            assertThat(stream.toList()).isEmpty();
        }
    }

    @Test
    void finalGate01R5CancellationWhileFfprobeVerificationOwnsLocalFilesDefersCleanupSafely(@TempDir Path tempDir) throws Exception {
        Path root = seedSynthetic1080pPackage(tempDir.resolve("pkg-cancel-in-probe"));
        HlsLadderPlanner.HlsPackagingPlan plan = syntheticPlan1080p();
        HlsTypedPackageIdentity identity = HlsTypedPackageIdentity.ofVideoOnly(
                UUID.randomUUID(), 1, UUID.randomUUID(), R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
        );
        CountDownLatch probeEntered = new CountDownLatch(1);
        CountDownLatch releaseProbe = new CountDownLatch(1);
        AtomicBoolean initExistedDuringProbe = new AtomicBoolean(false);
        AtomicBoolean lifecycleReleased = new AtomicBoolean(false);
        AtomicBoolean cleanupRan = new AtomicBoolean(false);

        FfprobeMediaSourceProbe blockingProbe = mock(FfprobeMediaSourceProbe.class);
        when(blockingProbe.probeHlsMediaPlaylist(any())).thenAnswer(inv -> {
            probeEntered.countDown();
            long deadline = System.currentTimeMillis() + 5_000L;
            while (System.currentTimeMillis() < deadline) {
                try {
                    if (releaseProbe.await(20, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException ignored) {
                }
            }
            initExistedDuringProbe.set(Files.exists(root.resolve("1080p/init_0.mp4")));
            return new FfprobeMediaSourceProbe.HlsPlaylistProbe(1, "video", "h264", 1920, 1080, 0, 0, 6.0, 144);
        });

        InMemoryRecordingStoragePort storage = new InMemoryRecordingStoragePort(0L);
        BoundedHlsSpoolUploader uploader = new BoundedHlsSpoolUploader(
                new HlsSpoolUploaderProperties(true, 16, 4L * 1024L * 1024L, 8L * 1024L * 1024L, 1, 20L, 0, true, 1, 2L * 1024L * 1024L),
                storage,
                storage::putImmutableTypedArtifact,
                new LocalHlsPackageVerifier(blockingProbe),
                LocalHlsPackageInventory.DEFAULT_MAX_SINGLE_OBJECT_BYTES,
                LocalHlsPackageInventory.DEFAULT_MAX_OBJECT_COUNT,
                150L
        );

        var session = uploader.startVideoOnlySession(
                root, plan, identity, "kiemlai-hls-public", () -> true,
                () -> () -> lifecycleReleased.set(true), null
        );
        assertThat(probeEntered.await(3, TimeUnit.SECONDS)).isTrue();
        session.abortAndDrain(new IOException("Cancelled during FFprobe verification window"));

        // Must NOT release lifecycleHandle or run cleanup while FFprobe reader is still active!
        assertThat(session.isCleanlyDrained()).isFalse();
        assertThat(lifecycleReleased.get()).isFalse();
        boolean immediate = session.runOrDeferScratchCleanup(() -> cleanupRan.set(true));
        assertThat(immediate).isFalse();
        assertThat(cleanupRan.get()).isFalse();

        releaseProbe.countDown();
        long waitEnd = System.currentTimeMillis() + 3_000L;
        while ((!lifecycleReleased.get() || !cleanupRan.get()) && System.currentTimeMillis() < waitEnd) {
            Thread.sleep(20);
        }
        assertThat(initExistedDuringProbe.get()).isTrue();
        assertThat(cleanupRan.get()).isTrue();
        assertThat(lifecycleReleased.get()).isTrue();
    }

    private static byte[] validSyntheticSegmentBytesWithTfdt(int totalBytes, long baseMediaDecodeTime) {
        // Valid ISO-BMFF moof(mfhd + traf(tfdt v1)) + mdat framing
        int tfdtSize = 20; // 8 header + 4 ver/flags + 8 baseMediaDecodeTime
        int trafSize = 8 + tfdtSize;
        int mfhdSize = 16;
        int moofSize = 8 + mfhdSize + trafSize;
        int size = Math.max(moofSize + 16, totalBytes);
        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.putInt(moofSize).put("moof".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(mfhdSize).put("mfhd".getBytes(StandardCharsets.US_ASCII)).putInt(0).putInt(1);
        buf.putInt(trafSize).put("traf".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(tfdtSize).put("tfdt".getBytes(StandardCharsets.US_ASCII)).putInt(0x01000000).putLong(baseMediaDecodeTime);
        buf.putInt(size - moofSize).put("mdat".getBytes(StandardCharsets.US_ASCII));
        return buf.array();
    }

    private static Path seedSynthetic1080pPackage(Path root) throws IOException {
        Files.createDirectories(root);
        Path tierDir = Files.createDirectories(root.resolve("1080p"));
        Files.write(tierDir.resolve("init_0.mp4"), validSyntheticInitBytes());
        Files.write(tierDir.resolve("seg_00001.m4s"), validSyntheticSegmentBytes(256));
        Files.writeString(tierDir.resolve("playlist.m3u8"),
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:6\n#EXT-X-PLAYLIST-TYPE:VOD\n"
                        + "#EXT-X-MAP:URI=\"init_0.mp4\"\n#EXTINF:6.000,\nseg_00001.m4s\n#EXT-X-ENDLIST\n");
        Files.writeString(root.resolve("master.m3u8"),
                "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n"
                        + "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS=\"avc1.640028\"\n"
                        + "1080p/playlist.m3u8\n");
        return root;
    }

    private static FfprobeMediaSourceProbe mockValid1080pProbe() throws Exception {
        FfprobeMediaSourceProbe probe = mock(FfprobeMediaSourceProbe.class);
        when(probe.probeHlsMediaPlaylist(any())).thenReturn(
                new FfprobeMediaSourceProbe.HlsPlaylistProbe(1, "video", "h264", 1920, 1080, 0, 0, 6.0, 144)
        );
        return probe;
    }

    private static HlsLadderPlanner.HlsPackagingPlan syntheticPlan1080p() {
        return new HlsLadderPlanner.HlsPackagingPlan(
                List.of(new HlsLadderPlanner.VideoTierSpec("1080p", "1080p", 1920, 1080, 21, 5000, 10000)),
                false, null, null, 0, 0, 0, 6, 48, false, HlsPackageMode.VIDEO_ONLY
        );
    }

    private static byte[] validSyntheticInitBytes() {
        ByteBuffer buf = ByteBuffer.allocate(32);
        buf.putInt(16).put("ftyp".getBytes(StandardCharsets.US_ASCII)).putLong(0L);
        buf.putInt(16).put("moov".getBytes(StandardCharsets.US_ASCII)).putLong(0L);
        return buf.array();
    }

    private static byte[] validSyntheticSegmentBytes(int totalBytes) {
        // Valid ISO-BMFF moof (containing valid 16-byte mfhd child box) + mdat framing
        int size = Math.max(40, totalBytes);
        ByteBuffer buf = ByteBuffer.allocate(size);
        buf.putInt(24).put("moof".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16).put("mfhd".getBytes(StandardCharsets.US_ASCII)).putInt(0).putInt(1);
        buf.putInt(size - 24).put("mdat".getBytes(StandardCharsets.US_ASCII));
        return buf.array();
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

    private static void generateSyntheticMp4(Path output, int durationSeconds) throws Exception {
        Process p = new ProcessBuilder(
                "ffmpeg", "-y", "-nostdin", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=24:duration=" + durationSeconds,
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-an",
                "-movflags", "+faststart",
                output.toString()
        ).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as("Synthetic MP4 generation failed: %s", out).isEqualTo(0);
    }

    private static final class InMemoryRecordingStoragePort implements HlsDualDestinationStoragePort {
        private final long simulatedLatencyMs;
        private final List<String> uploadOrder = Collections.synchronizedList(new ArrayList<>());
        private final Map<String, byte[]> storedByKey = new ConcurrentHashMap<>();
        private final AtomicBoolean verifyRemoteCalled = new AtomicBoolean(false);

        private InMemoryRecordingStoragePort(long simulatedLatencyMs) {
            this.simulatedLatencyMs = simulatedLatencyMs;
        }

        List<String> uploadOrderRelPaths() {
            synchronized (uploadOrder) {
                return List.copyOf(uploadOrder);
            }
        }

        @Override
        public String configuredBucketFor(HlsStorageDestination destination) {
            return destination == HlsStorageDestination.PUBLIC_HLS ? "kiemlai-hls-public" : "kiemlai-hls-private";
        }

        @Override
        public Optional<String> resolvePublicCdnBaseUrl() {
            return Optional.of("https://hls.kiemlaiuni.com");
        }

        @Override
        public void putImmutableTypedArtifact(
                HlsStorageDestination destination,
                String bucketName,
                HlsTypedArtifactDescriptor descriptor,
                Path localFilePath,
                BooleanSupplier abortCheck
        ) {
            if (abortCheck != null && abortCheck.getAsBoolean()) {
                throw new IllegalStateException("Aborted");
            }
            if (simulatedLatencyMs > 0L) {
                try {
                    Thread.sleep(simulatedLatencyMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new StorageException("Interrupted", ie);
                }
            }
            try {
                byte[] bytes = Files.readAllBytes(localFilePath);
                assertThat(bytes.length).isEqualTo(descriptor.sizeBytes());
                storedByKey.put(descriptor.objectKey().value(), bytes);
                uploadOrder.add(descriptor.relativePath());
            } catch (IOException e) {
                throw new StorageException("Failed reading local file", e);
            }
        }

        @Override
        public HlsTypedPackageVerification uploadAndVerifyTypedPackage(HlsTypedPackageUploadCommand command) {
            throw new UnsupportedOperationException("Not used in spool test");
        }

        @Override
        public HlsTypedPackageVerification verifyRemoteTypedPackage(HlsTypedRemoteVerificationCommand command) {
            verifyRemoteCalled.set(true);
            HlsTypedPackageManifest manifest = command.expectedManifest();
            for (HlsTypedArtifactDescriptor d : manifest.orderedArtifacts()) {
                byte[] stored = storedByKey.get(d.objectKey().value());
                assertThat(stored).as("Missing uploaded remote key: %s", d.objectKey().value()).isNotNull();
                assertThat((long) stored.length).isEqualTo(d.sizeBytes());
            }
            return HlsTypedPackageVerification.fromRemoteVerification(
                    command.bucketName(),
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
                            Instant.now()
                    )
            );
        }

        @Override
        public void putImmutablePublicTextArtifact(StorageKey objectKey, byte[] contentBytes, MimeType contentType, String cacheControl) {
            storedByKey.put(objectKey.value(), contentBytes);
        }
    }
}
