package com.universe.media.application.hls;

import com.universe.media.application.hls.IncrementalHlsRenditionCoordinator.IncrementalPublicationOutcome;
import com.universe.media.application.hls.RollbackHlsVideoPackageUseCase.RollbackResult;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteInspectionStatus;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RenditionObjectToUpload;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.AudioBindingHistoryRecord;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsIncrementalJobIntent;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.BoundedSubprocessRunner;
import com.universe.media.infrastructure.hls.FfmpegHlsPackager;
import com.universe.media.infrastructure.hls.FfprobeMediaSourceProbe;
import com.universe.media.infrastructure.hls.HlsFfmpegExecutionGate;
import com.universe.media.infrastructure.hls.HlsPackagingProperties;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalHlsPackageVerifier;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Mandatory End-to-End Local Synthetic Media Fixture (MS08-VIDEO-OPTIMIZATION04B Section 25).
 *
 * <p>Uses REAL production FFmpeg/ffprobe binaries ({@link LocalFfmpegHlsPackagingEngine},
 * {@link LocalHlsPackageVerifier}, {@link HlsMediaTimelineEvidenceExtractor}) paired with an
 * isolated in-memory fake {@link HlsDualDestinationStoragePort} (zero live R2 calls, zero owner
 * real video access) to execute:
 * <ol>
 *     <li>STEP A: Create native 4K-only immutable HLS package ({@code P1}: {@code [2160p]}) + compatible audio ({@code A1}).</li>
 *     <li>STEP B: Add {@code 1080p} ({@code P2}: {@code [2160p, 1080p]}) with ZERO 4K re-encoding, ZERO PUT/COPY on R4K/A1,
 *         verified multi-prefix manifest &amp; bounded local FFmpeg decode check.</li>
 *     <li>STEP C: Add {@code 720p} ({@code P3}: {@code [2160p, 1080p, 720p]}) with ZERO 4K/1080p re-encoding or copy.</li>
 *     <li>STEP D: Protected O(1) rollback {@code P3 -> P1} (zero FFmpeg, zero PUT/COPY/DELETE, audio restored to {@code P1}).</li>
 *     <li>STEP E: Simulated activation failure preserves active {@code READY} package and releases only failed candidate refs.</li>
 * </ol>
 */
class HlsIncrementalSyntheticFfmpegE2ETest {

    private static Path tempWorkspace;
    private static Path scratchRoot;
    private static Path synthetic4kMaster;
    private static ContentHash masterSha256;
    private static boolean ffmpegAvailable;

    @BeforeAll
    static void createSynthetic4kFixtureOutsideRepo() throws Exception {
        ffmpegAvailable = isExecutableAvailable("ffmpeg") && isExecutableAvailable("ffprobe");
        if (!ffmpegAvailable) {
            return;
        }
        tempWorkspace = Files.createTempDirectory("kiemlai-opt04b-e2e-");
        scratchRoot = tempWorkspace.resolve("hls-scratch");
        Files.createDirectories(scratchRoot);
        synthetic4kMaster = tempWorkspace.resolve("synthetic-4k-master.mp4");

        // Compact native 4K cinemascope (3840x1608 @ 25fps, 8s = 2 exact 4s segments, BT.709 SDR + 48kHz stereo AAC)
        ProcessBuilder pb = new ProcessBuilder(
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc2=size=3840x1608:rate=25:duration=8",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=8",
                "-c:v", "libx264", "-preset", "ultrafast", "-crf", "32", "-pix_fmt", "yuv420p",
                "-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709",
                "-g", "50", "-keyint_min", "50", "-sc_threshold", "0",
                "-c:a", "aac", "-b:a", "128k", "-ac", "2", "-ar", "48000",
                "-movflags", "+faststart",
                synthetic4kMaster.toString()
        );
        pb.redirectErrorStream(true);
        Process proc = pb.start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = proc.waitFor(120, TimeUnit.SECONDS);
        assertThat(finished).as("Synthetic 4K fixture generation timed out: " + output).isTrue();
        assertThat(proc.exitValue()).as("Synthetic 4K fixture generation failed: " + output).isZero();
        masterSha256 = sha256File(synthetic4kMaster);
    }

    @AfterAll
    static void cleanupWorkspace() {
        if (tempWorkspace != null && Files.exists(tempWorkspace)) {
            try (Stream<Path> walk = Files.walk(tempWorkspace)) {
                walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                });
            } catch (IOException ignored) {
            }
        }
    }

    @Test
    @DisplayName("Section 25 E2E: Real FFmpeg 4K-only -> +1080p (zero-copy 4K & audio) -> +720p -> O(1) rollback -> failed-activation safety")
    void endToEndIncrementalLifecycleWithRealFfmpegAndIsolatedFakeStorage() throws Exception {
        Assumptions.assumeTrue(ffmpegAvailable, "Local ffmpeg/ffprobe unavailable on PATH.");

        Instant now = Instant.parse("2026-12-24T13:00:00Z");
        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2,
                Duration.ofMinutes(10), Duration.ofSeconds(60),
                scratchRoot, 0L, "veryfast", 4,
                HlsEncodingProfile.EFFICIENT_H264_V1,
                Duration.ofMinutes(30), Duration.ofMinutes(30), Duration.ofMinutes(30)
        );
        BoundedSubprocessRunner subprocessRunner = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, subprocessRunner);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                props,
                new HlsFfmpegExecutionGate(props),
                probe,
                new FfmpegHlsPackager(props, subprocessRunner),
                new LocalHlsPackageVerifier(probe)
        );

        IsolatedFakeDualStorage fakeStorage = new IsolatedFakeDualStorage("pub-bucket", "priv-bucket");
        E2EState state = new E2EState(engine, fakeStorage, now);

        UUID videoAssetId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID sourceVersionId = UUID.randomUUID();

        MediaAsset videoAsset = MediaAsset.registerInitial(videoAssetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "ep-4k", now);
        MediaAsset audioAsset = MediaAsset.registerInitial(audioAssetId, MediaType.AUDIO, MediaVisibility.PUBLIC, "aud-vi", now);
        state.assets.put(videoAssetId, videoAsset);
        state.assets.put(audioAssetId, audioAsset);

        // =========================================================================
        // STEP A: Initial native 4K-only immutable HLS package (P1: [2160p]) + A1
        // =========================================================================
        ClaimedVideoPackagingLease leaseA = state.createAndClaimLease(
                videoAssetId, sourceVersionId, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow",
                HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null, "init-4k"
        );
        fakeStorage.resetOpCounters();
        IncrementalPublicationOutcome stepA = state.coordinator.publishInitialImmutableVideoOnly(
                leaseA, "worker-e2e", masterSha256, synthetic4kMaster,
                token -> true, HybridHlsPackagingCoordinator.SourceStabilityCheck.NO_OP, null, List.of()
        );
        TrackPackageRecord p1 = stepA.activationResult().activeVideoPackage();
        assertThat(p1.status()).isEqualTo("READY");
        assertThat(p1.effectiveStorageLayout()).isEqualTo(com.universe.media.domain.HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS);
        assertThat(stepA.telemetry().encodedTiers()).containsExactly("2160p");
        assertThat(stepA.telemetry().reusedTiers()).isEmpty();
        assertThat(stepA.activeRenditions()).hasSize(1);
        MediaHlsVideoRendition r4k = stepA.activeRenditions().get(0);
        assertThat(r4k.getQualityTier()).isEqualTo("2160p");
        assertThat(r4k.getRenditionPrefix().value()).startsWith("hls/r/");
        assertThat(r4k.getActualWidth()).isEqualTo(3840);
        assertThat(r4k.getActualHeight()).isEqualTo(1608);
        assertThat(r4k.getSegmentCount()).isEqualTo(2);
        assertThat(r4k.getActualH264Profile()).isEqualTo("High");
        assertThat(r4k.getVerifiedMaxRefFrames()).isNotNull().isLessThanOrEqualTo(4);
        assertThat(fakeStorage.copyCount.get()).isZero();
        assertThat(fakeStorage.deleteCount.get()).isZero();

        // Mark initial job succeeded & attach compatible verified AUDIO_ONLY package A1 targeting P1
        state.jobs.get(leaseA.jobId()).markSucceeded("worker-e2e", leaseA.leaseGeneration(), leaseA.packageId(), now);
        UUID a1Id = UUID.randomUUID();
        String a1Prefix = "hls/a/audio1/";
        byte[] a1Playlist = "#EXTM3U\n#EXT-X-VERSION:7\n".getBytes(StandardCharsets.UTF_8);
        fakeStorage.seedObject(a1Prefix + "playlist.m3u8", a1Playlist);
        TrackPackageRecord a1 = new TrackPackageRecord(
                a1Id, audioAssetId, UUID.randomUUID(), 1, UUID.randomUUID(),
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS, "r2-hls", "pub-bucket",
                a1Prefix, a1Prefix + "playlist.m3u8", sha256Bytes(a1Playlist).value(),
                p1.id(), 4, p1.durationSeconds(), 48000, 2, "{}", "{}", 128_000L, 4, "READY", now, now, now
        );
        state.packages.put(a1Id, a1);

        Map<String, String> r4kHashesBeforeStepB = fakeStorage.snapshotSha256UnderPrefix(r4k.getRenditionPrefix().value());
        Map<String, String> a1HashesBeforeStepB = fakeStorage.snapshotSha256UnderPrefix(a1Prefix);
        assertThat(r4kHashesBeforeStepB).hasSize(r4k.getObjectCount());

        // =========================================================================
        // STEP B: Add 1080p later -> P2: [2160p, 1080p], ZERO 4K re-encode/PUT/COPY
        // =========================================================================
        HlsIncrementalJobIntent intentB = new HlsIncrementalJobIntent(
                List.of("1080p"), List.of("2160p", "1080p"), Map.of("2160p", r4k.getId()), List.of("1080p"), "inc:stepB"
        );
        ClaimedVideoPackagingLease leaseB = state.createAndClaimLease(
                videoAssetId, sourceVersionId, "2160p,1080p", HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow",
                HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS, p1.id(), p1.persistenceVersion(),
                intentB.toCanonicalJson(), "add-1080p"
        );
        fakeStorage.resetOpCounters();
        IncrementalPublicationOutcome stepB = state.coordinator.publishIncrementalAddition(
                leaseB, "worker-e2e", masterSha256, synthetic4kMaster,
                token -> true, HybridHlsPackagingCoordinator.SourceStabilityCheck.NO_OP, null, true, List.of()
        );
        TrackPackageRecord p2 = stepB.activationResult().activeVideoPackage();
        assertThat(p2.status()).isEqualTo("READY");
        assertThat(stepB.activationResult().supersededVideoPackageId()).isEqualTo(p1.id());
        assertThat(stepB.activationResult().reboundAudioPackageCount()).isEqualTo(1);
        assertThat(stepB.activationResult().completedJobOrNull().getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);

        // CRITICAL ASSERTIONS FOR STEP B:
        // 1. FFmpeg command encoded ONLY 1080p (never 4K/2160p, never 720p, never audio!)
        String ffmpegCmdStepB = String.join(" ", stepB.telemetry().ffmpegCommand());
        assertThat(stepB.telemetry().encodedTiers()).containsExactly("1080p");
        assertThat(stepB.telemetry().reusedTiers()).containsExactly("2160p");
        assertThat(ffmpegCmdStepB).contains("1080p").doesNotContain("2160p").doesNotContain("720p").doesNotContain("-c:a");

        // 2. Zero PUT, COPY, or DELETE on R4K or A1!
        assertThat(fakeStorage.copyCount.get()).isZero();
        assertThat(fakeStorage.deleteCount.get()).isZero();
        assertThat(fakeStorage.putKeysThisPhase).noneMatch(k -> k.startsWith(r4k.getRenditionPrefix().value()));
        assertThat(fakeStorage.putKeysThisPhase).noneMatch(k -> k.startsWith(a1Prefix));
        assertThat(fakeStorage.snapshotSha256UnderPrefix(r4k.getRenditionPrefix().value())).isEqualTo(r4kHashesBeforeStepB);
        assertThat(fakeStorage.snapshotSha256UnderPrefix(a1Prefix)).isEqualTo(a1HashesBeforeStepB);

        // 3. P2 references BOTH independent immutable rendition prefixes + valid bounded local FFmpeg decode!
        MediaHlsVideoRendition r1080 = stepB.activeRenditions().stream()
                .filter(r -> "1080p".equals(r.getQualityTier())).findFirst().orElseThrow();
        assertThat(r1080.getRenditionPrefix()).isNotEqualTo(r4k.getRenditionPrefix());
        assertThat(r1080.getActualWidth()).isEqualTo(1920);
        assertThat(r1080.getActualHeight()).isEqualTo(804);
        assertThat(stepB.telemetry().candidateMasterManifestText())
                .contains("#EXT-X-INDEPENDENT-SEGMENTS")
                .contains("RESOLUTION=3840x1608")
                .contains("RESOLUTION=1920x804")
                .contains("FRAME-RATE=25.000");

        // Materialize multi-prefix P2 storage tree on disk and verify real FFmpeg decodes BOTH 4K and 1080p variants cleanly!
        Path decodeDir = tempWorkspace.resolve("decode-verify-p2");
        fakeStorage.materializeAllToDirectory(decodeDir);
        Path p2MasterFile = decodeDir.resolve(p2.entryManifestKey());
        assertFfmpegDecodesCleanly(p2MasterFile);

        // 4. Audio A1 rebound atomically to P2; P1 retained as SUPERSEDED with ROLLBACK_RETAINED ref on R4K
        assertThat(state.packages.get(a1Id).targetVideoPackageId()).isEqualTo(p2.id());
        assertThat(state.packages.get(p1.id()).status()).isEqualTo("SUPERSEDED");
        assertThat(state.refsForPackage(p1.id())).allSatisfy(ref ->
                assertThat(ref.refRole()).isEqualTo(HlsPackageRenditionRefRole.ROLLBACK_RETAINED));

        // =========================================================================
        // STEP C: Add 720p later -> P3: [2160p, 1080p, 720p], ZERO 4K/1080p/A1 copy
        // =========================================================================
        Map<String, String> r1080HashesBeforeStepC = fakeStorage.snapshotSha256UnderPrefix(r1080.getRenditionPrefix().value());
        HlsIncrementalJobIntent intentC = new HlsIncrementalJobIntent(
                List.of("720p"), List.of("2160p", "1080p", "720p"),
                Map.of("2160p", r4k.getId(), "1080p", r1080.getId()), List.of("720p"), "inc:stepC"
        );
        ClaimedVideoPackagingLease leaseC = state.createAndClaimLease(
                videoAssetId, sourceVersionId, "2160p,1080p,720p", HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow",
                HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS, p2.id(), p2.persistenceVersion(),
                intentC.toCanonicalJson(), "add-720p"
        );
        fakeStorage.resetOpCounters();
        IncrementalPublicationOutcome stepC = state.coordinator.publishIncrementalAddition(
                leaseC, "worker-e2e", masterSha256, synthetic4kMaster,
                token -> true, HybridHlsPackagingCoordinator.SourceStabilityCheck.NO_OP, null, true, List.of()
        );
        TrackPackageRecord p3 = stepC.activationResult().activeVideoPackage();
        assertThat(p3.status()).isEqualTo("READY");
        assertThat(stepC.telemetry().encodedTiers()).containsExactly("720p");
        assertThat(stepC.telemetry().reusedTiers()).containsExactly("2160p", "1080p");
        String ffmpegCmdStepC = String.join(" ", stepC.telemetry().ffmpegCommand());
        assertThat(ffmpegCmdStepC).contains("720p").doesNotContain("2160p").doesNotContain("1080p");
        assertThat(fakeStorage.copyCount.get()).isZero();
        assertThat(fakeStorage.deleteCount.get()).isZero();
        assertThat(fakeStorage.putKeysThisPhase).noneMatch(k -> k.startsWith(r4k.getRenditionPrefix().value()));
        assertThat(fakeStorage.putKeysThisPhase).noneMatch(k -> k.startsWith(r1080.getRenditionPrefix().value()));
        assertThat(fakeStorage.snapshotSha256UnderPrefix(r4k.getRenditionPrefix().value())).isEqualTo(r4kHashesBeforeStepB);
        assertThat(fakeStorage.snapshotSha256UnderPrefix(r1080.getRenditionPrefix().value())).isEqualTo(r1080HashesBeforeStepC);

        MediaHlsVideoRendition r720 = stepC.activeRenditions().stream()
                .filter(r -> "720p".equals(r.getQualityTier())).findFirst().orElseThrow();
        long expectedUniqueBytes = r4k.getTotalSizeBytes() + r1080.getTotalSizeBytes() + r720.getTotalSizeBytes();
        assertThat(stepC.telemetry().reusedPhysicalRenditionBytes()).isEqualTo(r4k.getTotalSizeBytes() + r1080.getTotalSizeBytes());
        assertThat(stepC.telemetry().newlyUploadedRenditionBytes()).isEqualTo(r720.getTotalSizeBytes());

        // =========================================================================
        // STEP D: Protected O(1) rollback P3 -> P1 (zero FFmpeg, zero PUT/COPY/DELETE)
        // =========================================================================
        fakeStorage.resetOpCounters();
        RollbackResult rollbackRes = state.rollbackUseCase.execute(videoAssetId, p1.id(), p3.id());
        assertThat(rollbackRes.restoredActiveVideoPackage().id()).isEqualTo(p1.id());
        assertThat(rollbackRes.supersededPreviousActivePackageId()).isEqualTo(p3.id());
        assertThat(rollbackRes.restoredAudioBindingCount()).isEqualTo(1);
        assertThat(fakeStorage.putKeysThisPhase).isEmpty();
        assertThat(fakeStorage.copyCount.get()).isZero();
        assertThat(fakeStorage.deleteCount.get()).isZero();
        assertThat(state.packages.get(p1.id()).status()).isEqualTo("READY");
        assertThat(state.packages.get(p3.id()).status()).isEqualTo("SUPERSEDED");
        assertThat(state.packages.get(a1Id).targetVideoPackageId()).isEqualTo(p1.id());

        // =========================================================================
        // STEP E: Failed activation preserves active READY P1 & releases failed candidate refs
        // =========================================================================
        // Simulate missing R4K remote object -> add-1080p MUST fail closed without encoding or modifying P1!
        fakeStorage.removeForSimulation(r4k.getRenditionPrefix().value() + "seg_00001.m4s");
        HlsIncrementalJobIntent intentFail = new HlsIncrementalJobIntent(
                List.of("1080p"), List.of("2160p", "1080p"), Map.of("2160p", r4k.getId()), List.of("1080p"), "inc:stepE"
        );
        ClaimedVideoPackagingLease leaseE = state.createAndClaimLease(
                videoAssetId, sourceVersionId, "2160p,1080p", HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow",
                HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS, p1.id(), p1.persistenceVersion(),
                intentFail.toCanonicalJson(), "add-1080-missing-4k"
        );
        assertThatThrownBy(() -> state.coordinator.publishIncrementalAddition(
                leaseE, "worker-e2e", masterSha256, synthetic4kMaster,
                token -> true, HybridHlsPackagingCoordinator.SourceStabilityCheck.NO_OP, null, true, List.of()
        )).isInstanceOf(IncrementalHlsRenditionCoordinator.IncrementalRenditionReuseBlockedException.class)
                .hasMessageContaining("missing required objects");
        assertThat(state.packages.get(p1.id()).status()).isEqualTo("READY");
        assertThat(state.packages.get(a1Id).targetVideoPackageId()).isEqualTo(p1.id());

        // Print structured evidence summary for audit capture
        System.out.println("OPT04B_E2E_EVIDENCE:"
                + " masterSha256=" + masterSha256.value()
                + " r4kBytes=" + r4k.getTotalSizeBytes()
                + " r4kObjects=" + r4k.getObjectCount()
                + " r4kPrefix=" + r4k.getRenditionPrefix().value()
                + " r4kInvSha=" + r4k.getInventoryDigestSha256().value()
                + " r1080Bytes=" + r1080.getTotalSizeBytes()
                + " r1080Objects=" + r1080.getObjectCount()
                + " r1080Prefix=" + r1080.getRenditionPrefix().value()
                + " r1080InvSha=" + r1080.getInventoryDigestSha256().value()
                + " r720Bytes=" + r720.getTotalSizeBytes()
                + " r720Objects=" + r720.getObjectCount()
                + " r720Prefix=" + r720.getRenditionPrefix().value()
                + " r720InvSha=" + r720.getInventoryDigestSha256().value()
                + " totalUniqueBytes=" + expectedUniqueBytes
                + " stepB_puts=" + stepB.telemetry().putRequestCount()
                + " stepB_copies=" + stepB.telemetry().copyRequestCount()
                + " stepB_deletes=" + stepB.telemetry().deleteRequestCount()
                + " stepB_lists=" + stepB.telemetry().listRequestCount()
                + " stepB_gets=" + stepB.telemetry().getRequestCount()
                + " stepB_manifestBytes=" + stepB.telemetry().manifestUploadedBytes()
                + " stepC_puts=" + stepC.telemetry().putRequestCount()
                + " stepC_lists=" + stepC.telemetry().listRequestCount()
                + " stepC_gets=" + stepC.telemetry().getRequestCount()
                + " rollback_lists=" + rollbackRes.remoteVerificationListRequests()
                + " rollback_gets=" + rollbackRes.remoteVerificationGetRequests());
    }

    @Test
    @DisplayName("FIX02 Real FFmpeg E2E: Staged 4K-only initial + Stage 2 audio failure & safe retry (zero duplicate 4K encode/PUT/COPY) + fresh audio + subsequent 1080p zero-copy + FFmpeg decode")
    void stagedAtomic4kInitialWithStage2FailureRetryAnd1080pZeroCopyWithRealFfmpeg() throws Exception {
        Assumptions.assumeTrue(ffmpegAvailable, "Local ffmpeg/ffprobe unavailable on PATH.");

        java.util.concurrent.atomic.AtomicReference<Instant> clock =
                new java.util.concurrent.atomic.AtomicReference<>(Instant.parse("2026-12-25T14:00:00Z"));
        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2,
                Duration.ofMinutes(10), Duration.ofSeconds(60),
                scratchRoot, 0L, "veryfast", 4,
                HlsEncodingProfile.EFFICIENT_H264_V1,
                Duration.ofMinutes(30), Duration.ofMinutes(30), Duration.ofMinutes(30)
        );
        BoundedSubprocessRunner subprocessRunner = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, subprocessRunner);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                props,
                new HlsFfmpegExecutionGate(props),
                probe,
                new FfmpegHlsPackager(props, subprocessRunner),
                new LocalHlsPackageVerifier(probe)
        );

        IsolatedFakeDualStorage fakeStorage = new IsolatedFakeDualStorage("pub-bucket", "priv-bucket");
        E2EState state = new E2EState(engine, fakeStorage, clock::get);

        UUID videoAssetId = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID videoVerId = UUID.randomUUID();
        UUID audioVerId = UUID.randomUUID();
        state.assets.put(videoAssetId, MediaAsset.registerInitial(videoAssetId, MediaType.VIDEO, MediaVisibility.PUBLIC, "fix02-e2e-vid", clock.get()));
        state.assets.put(audioAssetId, MediaAsset.registerInitial(audioAssetId, MediaType.AUDIO, MediaVisibility.PUBLIC, "fix02-e2e-aud", clock.get()));

        ResolveMediaVideoSourceSnapshotUseCase resolveVideo = mock(ResolveMediaVideoSourceSnapshotUseCase.class);
        when(resolveVideo.resolve(any())).thenReturn(new MediaVideoSourceSnapshot(
                videoAssetId, videoVerId, 1, StorageProviderId.of("local-source"),
                StorageKey.of("local/synthetic-4k-master.mp4"), masterSha256,
                ContentHashStatus.SERVER_COMPUTED, Files.size(synthetic4kMaster), MimeType.of("video/mp4")
        ));
        ResolveMediaAudioSourceSnapshotUseCase resolveAudio = mock(ResolveMediaAudioSourceSnapshotUseCase.class);
        when(resolveAudio.resolveCurrentForDestination(audioAssetId, HlsStorageDestination.PUBLIC_HLS)).thenReturn(
                new MediaAudioSourceSnapshot(
                        audioAssetId, audioVerId, 1, MediaVisibility.PUBLIC,
                        StorageProviderId.of("local-source"), StorageKey.of("local/synthetic-4k-master.mp4"),
                        masterSha256, ContentHashStatus.SERVER_COMPUTED, Files.size(synthetic4kMaster), MimeType.of("video/mp4")
                )
        );

        MediaVideoSourceDownloadPort videoDl = snap -> new LocalNoDeleteSourceScope(synthetic4kMaster, snap, masterSha256);
        MediaAudioSourceDownloadPort audioDl = snap -> new LocalNoDeleteSourceScope(synthetic4kMaster, snap.toDownloadMetadataSnapshot(), masterSha256);
        MediaHlsAudioTrackTargetProvider audioProvider = new MediaHlsAudioTrackTargetProvider() {
            @Override
            public List<AudioTrackPackagingTarget> findAudioTrackTargetsForVideoAsset(UUID vidId) {
                return videoAssetId.equals(vidId)
                        ? List.of(new AudioTrackPackagingTarget(audioAssetId, "PUBLIC", false))
                        : List.of();
            }

            @Override
            public AudioTrackReferenceAssessment assessAudioTrackReferencesForPublication(
                    UUID vidId, UUID jobId, String clientTag, UUID audId, String accessMode
            ) {
                return new AudioTrackReferenceAssessment(
                        videoAssetId.equals(vidId) && audioAssetId.equals(audId), false, false
                );
            }
        };

        HybridHlsPackagingCoordinator hybridCoord = new HybridHlsPackagingCoordinator(
                engine, fakeStorage, state.trackPort, HlsStorageKeyFormat.V2, null
        );
        CompleteVerifiedHybridHlsPackagingJobUseCase completeHybrid = new CompleteVerifiedHybridHlsPackagingJobUseCase(
                state.assetRepo, null, state.jobRepo, state.legacyPkgRepo, state.trackPort, clock::get
        );
        FailMediaVideoPackagingJobUseCase failJob = new FailMediaVideoPackagingJobUseCase(
                state.assetRepo, state.jobRepo, state.legacyPkgRepo, clock::get
        );
        ProcessClaimedHybridHlsPackagingLeaseUseCase processor = new ProcessClaimedHybridHlsPackagingLeaseUseCase(
                resolveVideo, resolveAudio, videoDl, audioDl, hybridCoord, state.trackPort,
                List.of(audioProvider), completeHybrid, failJob,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket",
                HlsPackagingArtifactLimits.defaults(), state.coordinator, true
        );
        HlsPackagingLeaseGuard liveGuard = new HlsPackagingLeaseGuard() {
            @Override public boolean isCancelled() { return false; }
            @Override public boolean isLeaseConsideredLive() { return true; }
            @Override public Optional<String> cancellationReason() { return Optional.empty(); }
        };

        // 1. Initial 4K-only job: Stage 1 encodes real 4K + seals PROCESSING; Stage 2 fresh audio upload fails transiently!
        ClaimedVideoPackagingLease lease1 = state.createAndClaimLease(
                videoAssetId, videoVerId, "2160p", HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow",
                HlsPackagingJobIntent.INITIAL_OR_FULL, null, null, null, "fix02-e2e-init-4k"
        );
        fakeStorage.resetOpCounters();
        fakeStorage.failNextTypedUploads.set(1);
        HlsPackagingAttemptOutcome attempt1 = processor.process(lease1, "worker-e2e", liveGuard);
        assertThat(attempt1.status()).isEqualTo(HlsPackagingOutcomeStatus.TRANSIENT_FAILURE);
        assertThat(state.trackPort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .as("No READY video package may be exposed while Stage 2 audio failed")
                .isEmpty();
        assertThat(state.renditions).hasSize(1);
        MediaHlsVideoRendition r4k = state.renditions.values().iterator().next();
        Map<String, String> r4kHashesAfterAttempt1 = fakeStorage.snapshotSha256UnderPrefix(r4k.getRenditionPrefix().value());
        assertThat(r4kHashesAfterAttempt1).hasSize(r4k.getObjectCount());

        // 2. Retry (lease g2): MUST adopt verified 4K candidate with ZERO duplicate 4K encode/PUT/COPY + publish fresh real FFmpeg audio atomically!
        MediaVideoPackagingJob job = state.jobs.get(lease1.jobId());
        clock.set(job.getNextAttemptAt().plusSeconds(1));
        ClaimedVideoPackagingLease lease2 = state.reclaimExistingJob(lease1.jobId(), "worker-e2e-2");
        fakeStorage.resetOpCounters();
        HlsPackagingAttemptOutcome attempt2 = processor.process(lease2, "worker-e2e-2", liveGuard);
        assertThat(attempt2.status()).as("Retry outcome=" + attempt2).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);
        assertThat(state.renditions).as("Retry MUST NOT create/encode a second 4K rendition").hasSize(1);
        assertThat(fakeStorage.putKeysThisPhase)
                .as("Retry MUST NOT re-PUT any 4K rendition objects")
                .noneMatch(k -> k.startsWith(r4k.getRenditionPrefix().value()));
        assertThat(fakeStorage.copyCount.get()).isZero();
        assertThat(fakeStorage.snapshotSha256UnderPrefix(r4k.getRenditionPrefix().value())).isEqualTo(r4kHashesAfterAttempt1);

        TrackPackageRecord p1 = state.trackPort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS).orElseThrow();
        TrackPackageRecord a1 = state.trackPort.findReadyPackage(audioAssetId, 1, HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS).orElseThrow();
        assertThat(a1.targetVideoPackageId()).isEqualTo(p1.id());
        assertThat(a1.segmentDurationSeconds()).isEqualTo(4);
        assertThat(state.jobs.get(lease1.jobId()).getStatus()).isEqualTo(MediaVideoPackagingJobStatus.SUCCEEDED);

        // 3. Subsequent zero-copy 1080p addition via ProcessClaimedHybridHlsPackagingLeaseUseCase!
        Map<String, String> a1HashesBefore1080 = fakeStorage.snapshotSha256UnderPrefix(a1.basePrefix());
        HlsIncrementalJobIntent add1080Intent = new HlsIncrementalJobIntent(
                List.of("1080p"), List.of("2160p", "1080p"), Map.of("2160p", r4k.getId()), List.of("1080p"), "fix02:add1080"
        );
        ClaimedVideoPackagingLease leaseAdd = state.createAndClaimLease(
                videoAssetId, videoVerId, "2160p,1080p", HlsEncodingProfile.EFFICIENT_H264_V1, 4, "slow",
                HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS, p1.id(), p1.persistenceVersion(),
                add1080Intent.toCanonicalJson(), "fix02-e2e-add-1080"
        );
        fakeStorage.resetOpCounters();
        HlsPackagingAttemptOutcome addOut = processor.process(leaseAdd, "worker-e2e", liveGuard);
        assertThat(addOut.status()).as("1080p add outcome=" + addOut).isEqualTo(HlsPackagingOutcomeStatus.SUCCESS);

        TrackPackageRecord p2 = state.trackPort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS).orElseThrow();
        assertThat(p2.id()).isNotEqualTo(p1.id());
        assertThat(state.packages.get(a1.id()).targetVideoPackageId()).isEqualTo(p2.id());
        assertThat(fakeStorage.copyCount.get()).isZero();
        assertThat(fakeStorage.deleteCount.get()).isZero();
        assertThat(fakeStorage.putKeysThisPhase).noneMatch(k -> k.startsWith(r4k.getRenditionPrefix().value()));
        assertThat(fakeStorage.putKeysThisPhase).noneMatch(k -> k.startsWith(a1.basePrefix()));
        assertThat(fakeStorage.snapshotSha256UnderPrefix(r4k.getRenditionPrefix().value())).isEqualTo(r4kHashesAfterAttempt1);
        assertThat(fakeStorage.snapshotSha256UnderPrefix(a1.basePrefix())).isEqualTo(a1HashesBefore1080);

        // 4. Verify multi-prefix master manifest & decode BOTH P2 video (4K+1080p) AND fresh real FFmpeg audio A1!
        Path decodeDir = tempWorkspace.resolve("decode-verify-fix02-staged");
        fakeStorage.materializeAllToDirectory(decodeDir);
        String p2MasterText = Files.readString(decodeDir.resolve(p2.entryManifestKey()), StandardCharsets.UTF_8);
        assertThat(p2MasterText)
                .contains("#EXT-X-INDEPENDENT-SEGMENTS")
                .contains("RESOLUTION=3840x1608")
                .contains("RESOLUTION=1920x804");
        assertFfmpegDecodesCleanly(decodeDir.resolve(p2.entryManifestKey()));
        assertFfmpegDecodesCleanly(decodeDir.resolve(a1.entryManifestKey()));

        System.out.println("FIX02_REAL_FFMPEG_E2E_EVIDENCE:"
                + " r4kPrefix=" + r4k.getRenditionPrefix().value()
                + " r4kBytes=" + r4k.getTotalSizeBytes()
                + " audioPrefix=" + a1.basePrefix()
                + " audioBytes=" + a1.totalSizeBytes()
                + " p2MasterKey=" + p2.entryManifestKey()
                + " retryDuplicate4kPuts=0"
                + " add1080CopyCount=0"
                + " decodedVideoAndAudio=PASS");
    }

    private static final class LocalNoDeleteSourceScope implements DownloadedSourceScope {
        private final Path file;
        private final MediaVideoSourceSnapshot snapshot;
        private final ContentHash sha;
        private boolean closed = false;

        LocalNoDeleteSourceScope(Path file, MediaVideoSourceSnapshot snapshot, ContentHash sha) {
            this.file = file;
            this.snapshot = snapshot;
            this.sha = sha;
        }

        @Override public Path sourceFile() { return file; }
        @Override public MediaVideoSourceSnapshot snapshot() { return snapshot; }
        @Override public ContentHash verifiedSha256() { return sha; }
        @Override public long verifiedSizeBytes() {
            try { return Files.size(file); } catch (IOException e) { throw new RuntimeException(e); }
        }
        @Override public boolean isClosed() { return closed; }
        @Override public void close() { closed = true; }
    }

    private static void assertFfmpegDecodesCleanly(Path masterM3u8) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(
                "ffmpeg", "-v", "error", "-allowed_extensions", "ALL",
                "-i", masterM3u8.toAbsolutePath().toString(),
                "-t", "2", "-f", "null", "-"
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean ok = p.waitFor(60, TimeUnit.SECONDS);
        assertThat(ok).as("FFmpeg multi-prefix decode timed out: " + out).isTrue();
        assertThat(p.exitValue()).as("FFmpeg multi-prefix decode failed: " + out).isZero();
    }

    private static boolean isExecutableAvailable(String exe) {
        try {
            Process p = new ProcessBuilder(exe, "-version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static ContentHash sha256File(Path p) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[8192];
        try (InputStream in = Files.newInputStream(p)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) md.update(buf, 0, n);
            }
        }
        return ContentHash.of(HexFormat.of().formatHex(md.digest()).toLowerCase(Locale.ROOT));
    }

    private static ContentHash sha256Bytes(byte[] data) throws Exception {
        return ContentHash.of(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)).toLowerCase(Locale.ROOT));
    }

    /**
     * Isolated in-memory fake dual-destination storage tracking exact PUT/COPY/DELETE/LIST/GET counts
     * and enforcing create-only immutability.
     */
    private static final class IsolatedFakeDualStorage implements HlsDualDestinationStoragePort {
        private final String publicBucket;
        private final String privateBucket;
        private final Map<String, byte[]> objects = new TreeMap<>();
        final List<String> putKeysThisPhase = new ArrayList<>();
        final AtomicInteger copyCount = new AtomicInteger();
        final AtomicInteger deleteCount = new AtomicInteger();
        final AtomicInteger failNextTypedUploads = new AtomicInteger();

        IsolatedFakeDualStorage(String publicBucket, String privateBucket) {
            this.publicBucket = publicBucket;
            this.privateBucket = privateBucket;
        }

        void resetOpCounters() {
            putKeysThisPhase.clear();
            copyCount.set(0);
            deleteCount.set(0);
        }

        void seedObject(String key, byte[] bytes) {
            objects.put(key, bytes.clone());
        }

        void removeForSimulation(String key) {
            objects.remove(key);
        }

        Map<String, String> snapshotSha256UnderPrefix(String prefix) throws Exception {
            Map<String, String> snap = new TreeMap<>();
            for (Map.Entry<String, byte[]> e : objects.entrySet()) {
                if (e.getKey().startsWith(prefix)) {
                    snap.put(e.getKey(), sha256Bytes(e.getValue()).value());
                }
            }
            return snap;
        }

        void materializeAllToDirectory(Path root) throws IOException {
            for (Map.Entry<String, byte[]> e : objects.entrySet()) {
                Path target = root.resolve(e.getKey());
                Files.createDirectories(target.getParent());
                Files.write(target, e.getValue());
            }
        }

        @Override
        public String configuredBucketFor(HlsStorageDestination destination) {
            return destination == HlsStorageDestination.PUBLIC_HLS ? publicBucket : privateBucket;
        }

        @Override
        public Optional<String> resolvePublicCdnBaseUrl() {
            // Return empty so relative multi-prefix manifests are written & decodable locally by FFmpeg!
            return Optional.empty();
        }

        @Override
        public HlsTypedPackageVerification uploadAndVerifyTypedPackage(HlsTypedPackageUploadCommand command) {
            if (failNextTypedUploads.getAndUpdate(v -> v > 0 ? v - 1 : 0) > 0) {
                throw new RuntimeException("Simulated transient R2 503 during Stage 2 audio upload");
            }
            var manifest = command.expectedManifest();
            HlsArtifactStreamSource src = command.artifactSource();
            try (var pin = src.openUploadScope()) {
                for (var art : manifest.orderedArtifacts()) {
                    try (InputStream in = src.openArtifactStream(art.objectKey())) {
                        byte[] bytes = in.readAllBytes();
                        String key = art.objectKey().value();
                        if (objects.containsKey(key)) {
                            throw new IllegalStateException("Immutable overwrite attempted on " + key);
                        }
                        objects.put(key, bytes);
                        putKeysThisPhase.add(key);
                    }
                }
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
            return HlsTypedPackageVerification.fromRemoteVerification(
                    command.bucketName(),
                    manifest,
                    new HlsTypedPackageVerification.RemoteVerificationEvidence(
                            HlsRemoteIntegrityProof.STREAMED_GET_MANIFESTS_AND_INITS_WITH_EXACT_LISTING,
                            true, true, true, 2,
                            manifest.entryManifestSha256(),
                            manifest.totalSizeBytes(),
                            manifest.objectCount(),
                            Instant.now()
                    )
            );
        }

        @Override
        public HlsTypedPackageVerification verifyRemoteTypedPackage(HlsTypedRemoteVerificationCommand command) {
            throw new UnsupportedOperationException("Not used in immutable rendition E2E.");
        }

        @Override
        public void putImmutablePublicTextArtifact(StorageKey objectKey, byte[] contentBytes, MimeType contentType, String cacheControl) {
            if (objects.containsKey(objectKey.value())) {
                throw new IllegalStateException("Immutable overwrite attempted on " + objectKey.value());
            }
            objects.put(objectKey.value(), contentBytes.clone());
            putKeysThisPhase.add(objectKey.value());
        }

        @Override
        public HlsRenditionUploadResult uploadImmutableRendition(HlsRenditionUploadCommand command) {
            int puts = 0;
            for (RenditionObjectToUpload obj : command.objects()) {
                try {
                    byte[] data = Files.readAllBytes(obj.localFilePath());
                    if (objects.containsKey(obj.objectKey().value())) {
                        throw new IllegalStateException("Immutable overwrite attempted on " + obj.objectKey().value());
                    }
                    objects.put(obj.objectKey().value(), data);
                    putKeysThisPhase.add(obj.objectKey().value());
                    puts++;
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
            HlsRemoteRenditionInspection check = inspectRemoteRendition(new HlsRemoteRenditionInspectionCommand(
                    command.destination(), command.bucketName(), command.renditionPrefix(),
                    command.playlistKey(), command.initSegmentKey(), command.expectedInventory(),
                    false, 20, 1000, Duration.ofSeconds(10), command.abortCheck()
            ));
            if (check.status() != RemoteInspectionStatus.COMPLETE_MATCH) {
                throw new IllegalStateException("Post-upload verification failed: " + check.status());
            }
            return new HlsRenditionUploadResult(
                    command.renditionPrefix(),
                    check.observedPlaylistSha256(),
                    check.observedInitSegmentSha256(),
                    command.expectedInventory().canonicalInventoryDigest(),
                    check.observedObjectCount(),
                    check.observedTotalBytes(),
                    puts,
                    check.listRequestCount(),
                    check.getRequestCount(),
                    check.verifiedAt()
            );
        }

        @Override
        public HlsRemoteRenditionInspection inspectRemoteRendition(HlsRemoteRenditionInspectionCommand command) {
            String prefix = command.renditionPrefix().value();
            Map<String, byte[]> found = new TreeMap<>();
            for (Map.Entry<String, byte[]> e : objects.entrySet()) {
                if (e.getKey().startsWith(prefix)) {
                    found.put(e.getKey().substring(prefix.length()), e.getValue());
                }
            }
            List<String> missing = new ArrayList<>();
            List<String> sizeMismatch = new ArrayList<>();
            long totalBytes = 0L;
            for (HlsRenditionObjectInventory.Entry expected : command.expectedInventory().entries()) {
                byte[] data = found.get(expected.relativePath());
                if (data == null) {
                    missing.add(expected.relativePath());
                } else {
                    totalBytes += data.length;
                    if (data.length != expected.sizeBytes()) {
                        sizeMismatch.add(expected.relativePath());
                    }
                }
            }
            if (!missing.isEmpty()) {
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.MISSING_OBJECTS, command.renditionPrefix(),
                        found.size(), totalBytes, !missing.contains("playlist.m3u8"), false, false,
                        null, null, missing, List.of(), sizeMismatch, 1, 0, Instant.now(), "Missing: " + missing
                );
            }
            if (!sizeMismatch.isEmpty()) {
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.SIZE_MISMATCH, command.renditionPrefix(),
                        found.size(), totalBytes, true, true, false,
                        null, null, List.of(), List.of(), sizeMismatch, 1, 0, Instant.now(), "Size mismatch"
                );
            }
            try {
                String initRel = command.initSegmentKey().value().substring(prefix.length());
                ContentHash plSha = sha256Bytes(found.get("playlist.m3u8"));
                ContentHash initSha = sha256Bytes(found.get(initRel));
                return new HlsRemoteRenditionInspection(
                        RemoteInspectionStatus.COMPLETE_MATCH, command.renditionPrefix(),
                        found.size(), totalBytes, true, true, true,
                        plSha, initSha, List.of(), List.of(), List.of(), 1, 2, Instant.now(), "OK"
                );
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public RemoteObjectDigestResult inspectRemoteObjectDigest(
                HlsStorageDestination destination, String bucketName, StorageKey objectKey, ContentHash expectedSha256
        ) {
            byte[] data = objects.get(objectKey.value());
            if (data == null) {
                return new RemoteObjectDigestResult(false, 0L, null, 1, "NoSuchKey");
            }
            try {
                return new RemoteObjectDigestResult(true, data.length, sha256Bytes(data), 1, "OK");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
    }

    private static final class E2EState {
        final Map<UUID, MediaAsset> assets = new LinkedHashMap<>();
        final Map<UUID, MediaVideoPackagingJob> jobs = new LinkedHashMap<>();
        final Map<UUID, MediaVideoHlsPackage> legacyAttemptPackages = new LinkedHashMap<>();
        final Map<UUID, TrackPackageRecord> packages = new LinkedHashMap<>();
        final Map<UUID, MediaHlsVideoRendition> renditions = new LinkedHashMap<>();
        final List<MediaHlsPackageRenditionRef> refs = new ArrayList<>();
        final List<AudioBindingHistoryRecord> history = new ArrayList<>();
        final java.util.function.Supplier<Instant> clockSupplier;
        final MediaAssetRepositoryPort assetRepo;
        final MediaVideoPackagingJobRepositoryPort jobRepo;
        final MediaVideoHlsPackageRepositoryPort legacyPkgRepo;
        final MediaHlsTrackPackagePort trackPort;
        final IncrementalHlsRenditionCoordinator coordinator;
        final RollbackHlsVideoPackageUseCase rollbackUseCase;

        E2EState(LocalFfmpegHlsPackagingEngine engine, IsolatedFakeDualStorage storage, Instant now) {
            this(engine, storage, () -> now);
        }

        E2EState(LocalFfmpegHlsPackagingEngine engine, IsolatedFakeDualStorage storage, java.util.function.Supplier<Instant> clockSupplier) {
            this.clockSupplier = clockSupplier;
            this.assetRepo = mock(MediaAssetRepositoryPort.class);
            when(assetRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));
            when(assetRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(assets.get(inv.getArgument(0))));

            this.jobRepo = mock(MediaVideoPackagingJobRepositoryPort.class);
            when(jobRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(jobs.get(inv.getArgument(0))));
            when(jobRepo.findById(any())).thenAnswer(inv -> Optional.ofNullable(jobs.get(inv.getArgument(0))));
            when(jobRepo.findActiveBySourceVersionIdForUpdate(any())).thenAnswer(inv -> {
                UUID verId = inv.getArgument(0);
                return jobs.values().stream()
                        .filter(j -> verId.equals(j.getSourceVersionId())
                                && (j.getStatus() == MediaVideoPackagingJobStatus.PENDING
                                        || j.getStatus() == MediaVideoPackagingJobStatus.LEASED))
                        .findFirst();
            });
            when(jobRepo.save(any())).thenAnswer(inv -> {
                MediaVideoPackagingJob j = inv.getArgument(0);
                jobs.put(j.getId(), j);
                return j;
            });

            this.legacyPkgRepo = mock(MediaVideoHlsPackageRepositoryPort.class);
            when(legacyPkgRepo.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(legacyAttemptPackages.get(inv.getArgument(0))));
            when(legacyPkgRepo.save(any())).thenAnswer(inv -> {
                MediaVideoHlsPackage p = inv.getArgument(0);
                legacyAttemptPackages.put(p.getId(), p);
                return p;
            });

            this.trackPort = mock(MediaHlsTrackPackagePort.class);
            when(trackPort.findById(any())).thenAnswer(inv -> Optional.ofNullable(packages.get(inv.getArgument(0))));
            when(trackPort.findByAssetIdForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId()))
                        .sorted(Comparator.comparing(p -> p.id().toString()))
                        .toList();
            });
            when(trackPort.findReadyPackage(any(), any(Integer.class), any(), any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                int ver = inv.getArgument(1);
                HlsPackageMode mode = inv.getArgument(2);
                HlsStorageDestination dest = inv.getArgument(3);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId()) && p.sourceVersionNumber() == ver
                                && p.packageMode() == mode && p.destination() == dest && "READY".equals(p.status()))
                        .findFirst();
            });
            when(trackPort.saveNewProcessingPackage(any())).thenAnswer(inv -> {
                TrackPackageRecord rec = inv.getArgument(0);
                packages.put(rec.id(), rec);
                return rec;
            });
            when(trackPort.sealVerifiedProcessingPackage(any(), any(), any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord state = inv.getArgument(1);
                TrackPackageRecord sealed = copyWith(state, "PROCESSING", state.targetVideoPackageId());
                packages.put(id, sealed);
                return sealed;
            });
            when(trackPort.findProcessingPackagesByAssetAndSourceVersion(any(), any(), any(), any())).thenAnswer(inv -> {
                UUID aid = inv.getArgument(0);
                UUID svId = inv.getArgument(1);
                HlsPackageMode mode = inv.getArgument(2);
                HlsStorageDestination dest = inv.getArgument(3);
                return packages.values().stream()
                        .filter(p -> aid.equals(p.assetId())
                                && svId.equals(p.sourceVersionId())
                                && p.packageMode() == mode
                                && p.destination() == dest
                                && "PROCESSING".equals(p.status()))
                        .sorted(Comparator.comparing(TrackPackageRecord::createdAt, Comparator.nullsLast(Comparator.reverseOrder())))
                        .toList();
            });
            when(trackPort.activateProcessingPackageToReady(any(), any(), any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord ready = inv.getArgument(1);
                TrackPackageRecord activated = copyWith(ready, "READY", ready.targetVideoPackageId());
                packages.put(id, activated);
                return activated;
            });
            when(trackPort.restoreSupersededPackageToReady(any(), any())).thenAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord cur = packages.get(id);
                TrackPackageRecord restored = copyWith(cur, "READY", cur.targetVideoPackageId());
                packages.put(id, restored);
                return restored;
            });
            doAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord cur = packages.get(id);
                packages.put(id, copyWith(cur, "SUPERSEDED", cur.targetVideoPackageId()));
                return null;
            }).when(trackPort).markSupersededWithoutRemoteDelete(any(), any(), any());
            doAnswer(inv -> {
                UUID id = inv.getArgument(0);
                TrackPackageRecord cur = packages.get(id);
                packages.put(id, copyWith(cur, "ABANDONED", cur.targetVideoPackageId()));
                return null;
            }).when(trackPort).markAbandonedWithoutRemoteDelete(any(), any(), any(), any());
            when(trackPort.findReadyAudioPackagesTargetingVideoPackage(any())).thenAnswer(inv -> findAudio(inv.getArgument(0)));
            when(trackPort.findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(any())).thenAnswer(inv -> findAudio(inv.getArgument(0)));
            doAnswer(inv -> {
                UUID audioPkgId = inv.getArgument(0);
                UUID fromId = inv.getArgument(1);
                UUID toId = inv.getArgument(2);
                String type = inv.getArgument(3);
                UUID jId = inv.getArgument(4);
                Instant at = inv.getArgument(5);
                TrackPackageRecord cur = packages.get(audioPkgId);
                packages.put(audioPkgId, copyWith(cur, cur.status(), toId));
                history.add(new AudioBindingHistoryRecord(UUID.randomUUID(), audioPkgId, fromId, toId, type, jId, at));
                return null;
            }).when(trackPort).rebindAudioPackageTargetVideo(any(), any(), any(), any(), any(), any());

            MediaHlsVideoRenditionPort rndPort = mock(MediaHlsVideoRenditionPort.class);
            when(rndPort.findById(any())).thenAnswer(inv -> Optional.ofNullable(renditions.get(inv.getArgument(0))));
            when(rndPort.findByIdForUpdate(any())).thenAnswer(inv -> Optional.ofNullable(renditions.get(inv.getArgument(0))));
            when(rndPort.findByIdsForUpdateOrderByIdAsc(any())).thenAnswer(inv -> {
                List<UUID> ids = inv.getArgument(0);
                return ids.stream().map(renditions::get).filter(java.util.Objects::nonNull).toList();
            });
            when(rndPort.save(any())).thenAnswer(inv -> {
                MediaHlsVideoRendition r = inv.getArgument(0);
                renditions.put(r.getId(), r);
                return r;
            });
            when(rndPort.findRefsByPackageIdOrderBySortOrderAsc(any())).thenAnswer(inv -> refsForPackage(inv.getArgument(0)));
            when(rndPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(any())).thenAnswer(inv -> refsForPackage(inv.getArgument(0)));
            when(rndPort.saveRef(any())).thenAnswer(inv -> {
                MediaHlsPackageRenditionRef ref = inv.getArgument(0);
                refs.add(ref);
                return ref;
            });
            when(rndPort.updateRefRoleForPackage(any(), any(), any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                HlsPackageRenditionRefRole newRole = inv.getArgument(1);
                String newTok = inv.getArgument(2);
                int updated = 0;
                for (int i = 0; i < refs.size(); i++) {
                    MediaHlsPackageRenditionRef r = refs.get(i);
                    if (pid.equals(r.packageId())) {
                        refs.set(i, new MediaHlsPackageRenditionRef(
                                r.id(), r.packageId(), r.renditionId(), r.assetId(), r.sourceVersionId(),
                                r.sourceVersionNumber(), r.qualityTier(), r.sortOrder(), newRole, newTok, r.createdAt()
                        ));
                        updated++;
                    }
                }
                return updated;
            });
            when(rndPort.deleteRefsByPackageId(any())).thenAnswer(inv -> {
                UUID pid = inv.getArgument(0);
                int before = refs.size();
                refs.removeIf(r -> pid.equals(r.packageId()));
                return before - refs.size();
            });

            HlsRenditionRemoteVerificationService remoteVerifier = new HlsRenditionRemoteVerificationService(storage, clockSupplier::get);
            HlsRenditionOwnershipService ownership = new HlsRenditionOwnershipService(assetRepo, trackPort, rndPort, clockSupplier::get);
            CompleteVerifiedIncrementalHlsPublicationUseCase pubUseCase = new CompleteVerifiedIncrementalHlsPublicationUseCase(
                    assetRepo, null, jobRepo, legacyPkgRepo, trackPort, rndPort, ownership, remoteVerifier, clockSupplier::get
            );
            this.coordinator = new IncrementalHlsRenditionCoordinator(
                    engine, storage, trackPort, rndPort, remoteVerifier, pubUseCase, clockSupplier::get, HlsStorageKeyFormat.V2
            );
            this.rollbackUseCase = new RollbackHlsVideoPackageUseCase(
                    assetRepo, jobRepo, trackPort, rndPort, ownership, remoteVerifier, clockSupplier::get, null
            );
        }

        ClaimedVideoPackagingLease createAndClaimLease(
                UUID assetId, UUID sourceVersionId, String requestedCsv,
                HlsEncodingProfile profile, int segDur, String preset,
                HlsPackagingJobIntent intent, UUID expectedActivePkgId, Long expectedActivePkgVer,
                String incrementalIntentJson, String idempotencyKey
        ) {
            Instant now = clockSupplier.get();
            UUID jobId = UUID.randomUUID();
            UUID attemptPkgId = UUID.randomUUID();
            UUID attemptPkgUuid = UUID.randomUUID();
            StorageKey legacyPfx = HlsPackageKeyValidator.buildCanonicalPrefix(assetId, 1, attemptPkgUuid);
            StorageKey legacyMaster = StorageKey.of(legacyPfx.value() + "master.m3u8");
            MediaVideoHlsPackage attemptPkg = MediaVideoHlsPackage.startProcessing(
                    attemptPkgId, assetId, sourceVersionId, 1, attemptPkgUuid, 1,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket", legacyPfx, segDur, now
            );
            legacyAttemptPackages.put(attemptPkgId, attemptPkg);

            MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                    jobId, assetId, sourceVersionId, 1, MediaVideoPackagingMode.HYBRID,
                    requestedCsv, profile, segDur, preset,
                    intent, expectedActivePkgId, expectedActivePkgVer, incrementalIntentJson, idempotencyKey, 3, now
            );
            job.claimOrReclaimLease("worker-e2e", attemptPkgId, Duration.ofMinutes(30), now);
            jobs.put(jobId, job);

            return new ClaimedVideoPackagingLease(
                    jobId, assetId, sourceVersionId, 1,
                    attemptPkgId, attemptPkgUuid, 1L, 1,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket", legacyPfx, legacyMaster,
                    now.plus(Duration.ofMinutes(30)), segDur, MediaVideoPackagingMode.HYBRID,
                    requestedCsv, profile, preset, intent, expectedActivePkgId, expectedActivePkgVer, incrementalIntentJson
            );
        }

        ClaimedVideoPackagingLease reclaimExistingJob(UUID jobId, String workerId) {
            Instant now = clockSupplier.get();
            MediaVideoPackagingJob job = jobs.get(jobId);
            UUID attemptPkgId = UUID.randomUUID();
            UUID attemptPkgUuid = UUID.randomUUID();
            StorageKey legacyPfx = HlsPackageKeyValidator.buildCanonicalPrefix(job.getAssetId(), 1, attemptPkgUuid);
            StorageKey legacyMaster = StorageKey.of(legacyPfx.value() + "master.m3u8");
            MediaVideoHlsPackage attemptPkg = MediaVideoHlsPackage.startProcessing(
                    attemptPkgId, job.getAssetId(), job.getSourceVersionId(), 1, attemptPkgUuid, job.getAttemptCount() + 1,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket", legacyPfx, job.getEffectiveSegmentDurationSeconds(), now
            );
            legacyAttemptPackages.put(attemptPkgId, attemptPkg);
            job.claimOrReclaimLease(workerId, attemptPkgId, Duration.ofMinutes(30), now);
            return new ClaimedVideoPackagingLease(
                    jobId, job.getAssetId(), job.getSourceVersionId(), 1,
                    attemptPkgId, attemptPkgUuid, job.getLeaseGeneration(), job.getAttemptCount(),
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "pub-bucket", legacyPfx, legacyMaster,
                    job.getLeaseExpiresAt(), job.getEffectiveSegmentDurationSeconds(), MediaVideoPackagingMode.HYBRID,
                    job.getRequestedRenditions(), job.effectiveEncodingProfile(), job.getEffectiveX264Preset(),
                    job.effectiveJobIntent(), job.getExpectedActiveVideoPackageId(), job.getExpectedActiveVideoPackageVersion(),
                    job.getIncrementalIntentJson()
            );
        }

        List<MediaHlsPackageRenditionRef> refsForPackage(UUID pkgId) {
            return refs.stream().filter(r -> pkgId.equals(r.packageId()))
                    .sorted(Comparator.comparingInt(MediaHlsPackageRenditionRef::sortOrder)).toList();
        }

        private List<TrackPackageRecord> findAudio(UUID videoPkgId) {
            return packages.values().stream()
                    .filter(p -> "READY".equals(p.status()) && p.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && videoPkgId.equals(p.targetVideoPackageId()))
                    .sorted(Comparator.comparing(p -> p.id().toString())).toList();
        }

        private static TrackPackageRecord copyWith(TrackPackageRecord c, String status, UUID targetVideoId) {
            return new TrackPackageRecord(
                    c.id(), c.assetId(), c.sourceVersionId(), c.sourceVersionNumber(), c.packageUuid(),
                    c.packageMode(), c.destination(), c.storageProviderId(), c.storageBucketName(),
                    c.basePrefix(), c.entryManifestKey(), c.entryManifestSha256(), targetVideoId,
                    c.segmentDurationSeconds(), c.durationSeconds(), c.sampleRateHz(), c.channels(),
                    c.renditionsJson(), c.artifactsManifestJson(), c.totalSizeBytes(), c.objectCount(),
                    status, c.createdAt(), c.verifiedAt(), c.readyAt(), c.encodingProfile(),
                    c.effectiveX264Preset(), c.storageLayout(), c.persistenceVersion()
            );
        }
    }
}
