package com.universe.media.infrastructure.hls;

import com.universe.media.application.exceptions.MediaAssetVersionContentHashMismatchException;
import com.universe.media.application.exceptions.StorageObjectNotFoundException;
import com.universe.media.application.hls.DownloadedSourceScope;
import com.universe.media.application.hls.HybridHlsAudioPackagingCoordinator;
import com.universe.media.application.hls.MediaAudioSourceSnapshot;
import com.universe.media.application.hls.MediaHlsLocalFirstContractService;
import com.universe.media.application.hls.MediaVideoSourceSnapshot;
import com.universe.media.application.hls.UnsupportedHlsSourceMediaException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRemoteIntegrityProof;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedPackageUploadCommand;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.LocalVideoSourceProbeDTO;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract.RegisteredLocalSourceDTO;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageAdapter;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Focused real-local-FFmpeg acceptance suite verifying:
 * <ul>
 *   <li>Cinematic 4K ({@code 3840x1608}) encodes ONLY {@code 2160p (3840x1608)}, {@code 1080p (1920x804)},
 *       and {@code 720p (1280x536)} with exact aspect ratio preservation.</li>
 *   <li>{@code 1080p} encodes ONLY {@code 1080p} + {@code 720p}; {@code 720p} encodes ONLY {@code 720p}.</li>
 *   <li>{@code <720p} ({@code 854x480}) is explicitly rejected by probe, register, and VIDEO_ONLY packaging.</li>
 *   <li>Embedded original audio is extracted directly from local MP4 into {@code PUBLIC_HLS} {@code AUDIO_ONLY}
 *       without uploading or copying the original MP4, while separate {@code PRIVATE} voice-over lands in
 *       {@code PRIVATE_HLS} only.</li>
 *   <li>Worker temp scratch is cleaned up while the owner's local originals stay completely untouched.</li>
 * </ul>
 */
class LocalFirstRealFfmpegPackagingAcceptanceTest {

    private static final Instant NOW = Instant.parse("2026-12-07T02:15:00Z");

    private static boolean isFfmpegAndFfprobeAvailable() {
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        try {
            var a = runner.execute(List.of("ffmpeg", "-version"), Path.of(System.getProperty("java.io.tmpdir")), Duration.ofSeconds(10), 4096);
            var b = runner.execute(List.of("ffprobe", "-version"), Path.of(System.getProperty("java.io.tmpdir")), Duration.ofSeconds(10), 4096);
            return a.exitCode() == 0 && b.exitCode() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isFfmpegRequiredInEnvironment() {
        return Boolean.parseBoolean(System.getProperty("screen.ffmpeg.ci.required", "false"))
                || "true".equalsIgnoreCase(System.getenv("CI_REQUIRE_FFMPEG"));
    }

    private static void requireOrAssumeFfmpegAvailable(String testLabel) {
        boolean available = isFfmpegAndFfprobeAvailable();
        if (isFfmpegRequiredInEnvironment()) {
            assertThat(available)
                    .as("Real ffmpeg/ffprobe binaries are mandatory when screen.ffmpeg.ci.required=true (%s)", testLabel)
                    .isTrue();
            return;
        }
        Assumptions.assumeTrue(available, "Local ffmpeg/ffprobe not installed; skipping " + testLabel + ".");
    }

    @Test
    @DisplayName("End-to-end local-first real FFmpeg packaging: 3840x1608, 1080p, 720p, <720p rejection, embedded audio, PRIVATE audio, HLS-only upload, cleanup")
    void shouldExecuteFullLocalFirstThreeRenditionAndDualDestinationPipeline(@TempDir Path tempDir) throws Exception {
        requireOrAssumeFfmpegAvailable("real FFmpeg packaging acceptance test");

        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        Duration genTimeout = Duration.ofSeconds(60);

        Path ownerRoot = Files.createDirectories(tempDir.resolve("owner-movies"));
        Path scratchDir = Files.createDirectories(tempDir.resolve("worker-scratch"));
        Path dlTempDir = Files.createDirectories(tempDir.resolve("dl-temp"));

        // Generate synthetic local sources in ownerRoot
        Path movie4k = ownerRoot.resolve("kiem-lai-3840x1608.mp4");
        Path movie1080 = ownerRoot.resolve("kiem-lai-1080p.mp4");
        Path movie720 = ownerRoot.resolve("kiem-lai-720p.mp4");
        Path movie480 = ownerRoot.resolve("too-small-480p.mp4");
        Path privateDubM4a = ownerRoot.resolve("thuyet-minh-vip.m4a");

        runChecked(runner, ownerRoot, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "color=c=0x1a3355:size=3840x1608:rate=24:duration=6",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=6",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k", "-ac", "2", "-movflags", "+faststart",
                movie4k.toString()
        ));
        runChecked(runner, ownerRoot, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "color=c=0x224466:size=1920x1080:rate=24:duration=6",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                movie1080.toString()
        ));
        runChecked(runner, ownerRoot, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "color=c=0x335577:size=1280x720:rate=24:duration=6",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                movie720.toString()
        ));
        runChecked(runner, ownerRoot, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "color=c=0x446688:size=854x480:rate=24:duration=4",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                movie480.toString()
        ));
        runChecked(runner, ownerRoot, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=48000:duration=6",
                "-c:a", "aac", "-b:a", "128k", "-ac", "2",
                privateDubM4a.toString()
        ));

        String original4kShaBefore = sha256File(movie4k);
        long original4kSizeBefore = Files.size(movie4k);

        // Wire real local-first adapter, probe, downloader, packaging engine, and coordinator
        LocalFirstSourceStorageAdapter localStorage = new LocalFirstSourceStorageAdapter(
                LocalFirstSourceStorageProperties.forDirectory(ownerRoot)
        );
        HlsPackagingProperties pkgProps = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 4,
                Duration.ofMinutes(5), Duration.ofSeconds(30),
                scratchDir, 1024L, "ultrafast", 6
        );
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(pkgProps, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(pkgProps, runner);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                pkgProps, new HlsFfmpegExecutionGate(pkgProps), probe, packager, verifier
        );

        Map<UUID, MediaAsset> assetStore = new LinkedHashMap<>();
        Map<UUID, MediaAssetVersion> versionStore = new LinkedHashMap<>();
        MediaAssetRepositoryPort assetRepo = mock(MediaAssetRepositoryPort.class);
        MediaAssetVersionRepositoryPort versionRepo = mock(MediaAssetVersionRepositoryPort.class);
        when(assetRepo.save(any(MediaAsset.class))).thenAnswer(inv -> {
            MediaAsset a = inv.getArgument(0);
            assetStore.put(a.getId(), a);
            return a;
        });
        when(assetRepo.findById(any(UUID.class))).thenAnswer(inv -> Optional.ofNullable(assetStore.get(inv.getArgument(0))));
        when(versionRepo.save(any(MediaAssetVersion.class))).thenAnswer(inv -> {
            MediaAssetVersion v = inv.getArgument(0);
            versionStore.put(v.getAssetId(), v);
            return v;
        });
        when(versionRepo.findByAssetIdAndVersionNumber(any(UUID.class), any(Integer.class))).thenAnswer(inv -> {
            MediaAssetVersion v = versionStore.get(inv.getArgument(0));
            return (v != null && v.getVersionNumber() == (Integer) inv.getArgument(1)) ? Optional.of(v) : Optional.empty();
        });

        MediaHlsLocalFirstContractService localFirstService = new MediaHlsLocalFirstContractService(
                assetRepo, versionRepo, () -> NOW, localStorage, probe, null
        );

        // 1. Probe cinematic 4K (3840x1608)
        LocalVideoSourceProbeDTO probe4k = localFirstService.probeLocalVideoSource("kiem-lai-3840x1608.mp4");
        assertThat(probe4k.eligibleForThreeRenditionPolicy()).isTrue();
        assertThat(probe4k.displayWidth()).isEqualTo(3840);
        assertThat(probe4k.displayHeight()).isEqualTo(1608);
        assertThat(probe4k.hasEmbeddedAudio()).isTrue();
        assertThat(probe4k.eligibleTiers()).extracting(t -> t.tierName() + ":" + t.width() + "x" + t.height())
                .containsExactly("720p:1280x536", "1080p:1920x804", "2160p:3840x1608");

        // 2. Register local 4K video (PRIVATE) + embedded original audio (PUBLIC) + private dub audio (PRIVATE)
        UUID entryId = UUID.randomUUID();
        RegisteredLocalSourceDTO regVideo = localFirstService.registerLocalVideoSource(
                "kiem-lai-3840x1608.mp4", "screen.local-video:" + entryId
        );
        RegisteredLocalSourceDTO regOrigAudio = localFirstService.registerLocalAudioSource(
                "kiem-lai-3840x1608.mp4", MediaVisibilityDTO.PUBLIC, "screen.local-audio:" + entryId
        );
        RegisteredLocalSourceDTO regPrivAudio = localFirstService.registerLocalAudioSource(
                "thuyet-minh-vip.m4a", MediaVisibilityDTO.PRIVATE, "screen.local-audio:" + entryId
        );

        assertThat(regVideo.visibility()).isEqualTo(MediaVisibilityDTO.PRIVATE);
        assertThat(regVideo.contentHash()).isEqualTo(original4kShaBefore);

        // 3. Zero-copy local-first video/audio resolvers + HybridHlsAudioPackagingCoordinator upload recording
        StorageProviderResolverPort providerResolver = id -> localStorage;
        HlsSourceDownloadProperties dlProps = new HlsSourceDownloadProperties(
                dlTempDir, 8 * 1024 * 1024, 50L * 1024 * 1024 * 1024, 3, 100L, Duration.ofMinutes(5), 1024L
        );
        LocalFirstVideoSourceResolver videoResolver = new LocalFirstVideoSourceResolver(providerResolver, dlProps);
        MediaAudioSourceResolver audioResolver = new MediaAudioSourceResolver(providerResolver, dlProps, pkgProps);

        RecordingDualHlsStorage recordingStorage = new RecordingDualHlsStorage();
        MediaHlsTrackPackagePort trackPackagePort = buildInMemoryTrackPackagePort();
        HybridHlsAudioPackagingCoordinator coordinator = new HybridHlsAudioPackagingCoordinator(
                engine, recordingStorage, trackPackagePort
        );

        MediaAssetVersion videoVer = versionStore.get(regVideo.assetId());
        MediaVideoSourceSnapshot videoSnap = new MediaVideoSourceSnapshot(
                regVideo.assetId(), videoVer.getId(), 1,
                LocalFirstSourceStorageAdapter.PROVIDER_ID, videoVer.getStorageLocation().key(),
                videoVer.getContentHash(), ContentHashStatus.SERVER_COMPUTED, videoVer.getSizeBytes(), MimeType.of("video/mp4")
        );

        TrackPackageRecord readyVideoPkg;
        try (DownloadedSourceScope videoScope = videoResolver.downloadVerifiedSource(videoSnap)) {
            assertThat(videoScope.sourceFile().toRealPath()).isEqualTo(movie4k.toRealPath());
            UUID videoPkgUuid = UUID.randomUUID();
            try (var localVideo = engine.packageVideoOnlySource(videoScope.sourceFile(), null, HlsStorageKeyFormat.V2)) {
                videoScope.verifySourceUnchanged();
                var inv = LocalHlsPackageInventory.fromVerifiedVideoResult(
                        localVideo, regVideo.assetId(), 1, videoPkgUuid,
                        StorageProviderId.of("r2-hls"), HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
                );
                var verif = recordingStorage.uploadAndVerifyTypedPackage(new HlsTypedPackageUploadCommand(
                        HlsStorageDestination.PUBLIC_HLS, recordingStorage.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS),
                        inv.expectedManifest(), inv.openArtifactStreamSource()
                ));
                readyVideoPkg = trackPackagePort.saveNewReadyPackage(new TrackPackageRecord(
                        UUID.randomUUID(), regVideo.assetId(), videoVer.getId(), 1, videoPkgUuid,
                        HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                        "r2-hls", recordingStorage.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS),
                        inv.expectedManifest().identity().basePrefix().value(),
                        inv.expectedManifest().identity().entryManifestKey().value(),
                        verif.entryManifestSha256().value(),
                        null, localVideo.plan().segmentDurationSeconds(), localVideo.probedSource().durationSeconds(),
                        null, null, localVideo.verificationReport().renditionsSummaryJson(),
                        "{}", verif.verifiedTotalBytes(), verif.verifiedObjectCount(),
                        "READY", NOW, NOW, NOW
                ));
            }
        }

        // Verify VIDEO_ONLY uploaded ONLY to PUBLIC_HLS with exact 3 renditions (no MP4 source upload!)
        assertThat(readyVideoPkg.packageMode()).isEqualTo(HlsPackageMode.VIDEO_ONLY);
        assertThat(readyVideoPkg.destination()).isEqualTo(HlsStorageDestination.PUBLIC_HLS);
        assertThat(recordingStorage.uploadedByDestination.get(HlsStorageDestination.PUBLIC_HLS))
                .anyMatch(k -> k.endsWith("2160p/playlist.m3u8"))
                .anyMatch(k -> k.endsWith("1080p/playlist.m3u8"))
                .anyMatch(k -> k.endsWith("720p/playlist.m3u8"))
                .noneMatch(k -> k.contains("1440p") || k.contains("480p") || k.contains("360p"))
                .noneMatch(k -> k.contains("kiem-lai-3840x1608.mp4"));

        // Verify embedded original audio packaged from the SAME local MP4 directly to PUBLIC_HLS
        MediaAssetVersion origAudioVer = versionStore.get(regOrigAudio.assetId());
        MediaAudioSourceSnapshot origAudioSnap = new MediaAudioSourceSnapshot(
                regOrigAudio.assetId(), origAudioVer.getId(), 1, com.universe.media.domain.MediaVisibility.PUBLIC,
                LocalFirstSourceStorageAdapter.PROVIDER_ID, origAudioVer.getStorageLocation().key(),
                origAudioVer.getContentHash(), ContentHashStatus.SERVER_COMPUTED, origAudioVer.getSizeBytes(), MimeType.of("audio/mp4")
        );
        TrackPackageRecord readyOrigAudioPkg;
        try (DownloadedSourceScope audioScope = audioResolver.downloadVerifiedAudioSource(origAudioSnap)) {
            readyOrigAudioPkg = coordinator.packageAudioOnlyTrack(
                    regOrigAudio.assetId(), origAudioVer.getId(), 1,
                    audioScope.sourceFile(), HlsStorageDestination.PUBLIC_HLS, readyVideoPkg.id(),
                    0, readyVideoPkg.durationSeconds(),
                    HlsLadderPlanner.DEFAULT_MAX_DURATION_DRIFT_SECONDS, "lease-1", token -> true
            );
        }
        assertThat(readyOrigAudioPkg.packageMode()).isEqualTo(HlsPackageMode.AUDIO_ONLY);
        assertThat(readyOrigAudioPkg.destination()).isEqualTo(HlsStorageDestination.PUBLIC_HLS);
        assertThat(readyOrigAudioPkg.targetVideoPackageId()).isEqualTo(readyVideoPkg.id());

        // Verify separate PRIVATE dub audio packaged strictly to PRIVATE_HLS (never PUBLIC_HLS)
        MediaAssetVersion privAudioVer = versionStore.get(regPrivAudio.assetId());
        MediaAudioSourceSnapshot privAudioSnap = new MediaAudioSourceSnapshot(
                regPrivAudio.assetId(), privAudioVer.getId(), 1, com.universe.media.domain.MediaVisibility.PRIVATE,
                LocalFirstSourceStorageAdapter.PROVIDER_ID, privAudioVer.getStorageLocation().key(),
                privAudioVer.getContentHash(), ContentHashStatus.SERVER_COMPUTED, privAudioVer.getSizeBytes(), MimeType.of("audio/mp4")
        );
        TrackPackageRecord readyPrivAudioPkg;
        try (DownloadedSourceScope privScope = audioResolver.downloadVerifiedAudioSource(privAudioSnap)) {
            readyPrivAudioPkg = coordinator.packageAudioOnlyTrack(
                    regPrivAudio.assetId(), privAudioVer.getId(), 1,
                    privScope.sourceFile(), HlsStorageDestination.PRIVATE_HLS, readyVideoPkg.id(),
                    0, readyVideoPkg.durationSeconds(),
                    HlsLadderPlanner.DEFAULT_MAX_DURATION_DRIFT_SECONDS, "lease-1", token -> true
            );
        }
        assertThat(readyPrivAudioPkg.destination()).isEqualTo(HlsStorageDestination.PRIVATE_HLS);
        assertThat(recordingStorage.uploadedByDestination.get(HlsStorageDestination.PRIVATE_HLS))
                .anyMatch(k -> k.endsWith("playlist.m3u8"))
                .noneMatch(k -> k.contains("thuyet-minh-vip.m4a"));

        // 4. Verify 1080p produces ONLY 1080p + 720p (real FFmpeg encode + ffprobe dimensions check)
        try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult res1080 = engine.packageVideoOnlySource(movie1080)) {
            assertThat(res1080.plan().videoTiers()).extracting(HlsLadderPlanner.VideoTierSpec::label)
                    .containsExactly("720p", "1080p");
            var pl1080 = probe.probeHlsMediaPlaylist(res1080.packageRoot().resolve("1080p/playlist.m3u8"));
            var pl720 = probe.probeHlsMediaPlaylist(res1080.packageRoot().resolve("720p/playlist.m3u8"));
            assertThat(pl1080.width()).isEqualTo(1920);
            assertThat(pl1080.height()).isEqualTo(1080);
            assertThat(pl720.width()).isEqualTo(1280);
            assertThat(pl720.height()).isEqualTo(720);
            assertThat(Files.exists(res1080.packageRoot().resolve("2160p"))).isFalse();
        }

        // 5. Verify 720p produces ONLY 720p
        try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult res720 = engine.packageVideoOnlySource(movie720)) {
            assertThat(res720.plan().videoTiers()).extracting(HlsLadderPlanner.VideoTierSpec::label)
                    .containsExactly("720p");
            assertThat(Files.exists(res720.packageRoot().resolve("1080p"))).isFalse();
        }

        // 6. Verify <720p (854x480) is explicitly rejected everywhere (probe, register, packageVideoOnlySource)
        LocalVideoSourceProbeDTO probe480 = localFirstService.probeLocalVideoSource("too-small-480p.mp4");
        assertThat(probe480.eligibleForThreeRenditionPolicy()).isFalse();
        assertThat(probe480.eligibleTiers()).isEmpty();
        assertThatThrownBy(() -> localFirstService.registerLocalVideoSource("too-small-480p.mp4", "screen.local-video:" + entryId))
                .isInstanceOf(UnsupportedHlsSourceMediaException.class);
        assertThatThrownBy(() -> engine.packageVideoOnlySource(movie480))
                .isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class);

        // 7. Verify worker scratch & dlTemp are completely clean AND owner's original 4K MP4 is 100% intact
        try (Stream<Path> dlRemaining = Files.list(dlTempDir)) {
            assertThat(dlRemaining.toList()).isEmpty();
        }
        try (Stream<Path> scratchRemaining = Files.list(scratchDir)) {
            assertThat(scratchRemaining.toList()).isEmpty();
        }
        assertThat(Files.exists(movie4k)).isTrue();
        assertThat(Files.size(movie4k)).isEqualTo(original4kSizeBefore);
        assertThat(sha256File(movie4k)).isEqualTo(original4kShaBefore);

        // Emit measured local FFmpeg HLS artifact byte totals for report evidence
        System.out.println("MEASURED_LOCAL_FIRST_4K_MP4_BYTES=" + original4kSizeBefore);
        System.out.println("MEASURED_LOCAL_FIRST_VIDEO_HLS_BYTES=" + readyVideoPkg.totalSizeBytes());
        System.out.println("MEASURED_LOCAL_FIRST_ORIG_AUDIO_HLS_BYTES=" + readyOrigAudioPkg.totalSizeBytes());
        System.out.println("MEASURED_LOCAL_FIRST_PRIV_AUDIO_HLS_BYTES=" + readyPrivAudioPkg.totalSizeBytes());
    }

    @Test
    @DisplayName("LF-02 real FFmpeg: source modification or deletion during encode aborts BEFORE remote upload and BEFORE READY publication")
    void shouldAbortBeforeRemoteUploadAndBeforeReadyPublicationWhenLocalSourceMutatesDuringEncode(@TempDir Path tempDir) throws Exception {
        requireOrAssumeFfmpegAvailable("real FFmpeg LF-02 stability test");

        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        Duration genTimeout = Duration.ofSeconds(60);

        Path ownerRoot = Files.createDirectories(tempDir.resolve("owner-lf02"));
        Path scratchDir = Files.createDirectories(tempDir.resolve("scratch-lf02"));
        Path dlTempDir = Files.createDirectories(tempDir.resolve("dl-lf02"));

        Path movie720 = ownerRoot.resolve("lf02-720p.mp4");
        runChecked(runner, ownerRoot, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "color=c=0x112233:size=1280x720:rate=24:duration=4",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                movie720.toString()
        ));

        byte[] originalBytes = Files.readAllBytes(movie720);
        String originalSha = sha256File(movie720);

        LocalFirstSourceStorageAdapter localStorage = new LocalFirstSourceStorageAdapter(
                LocalFirstSourceStorageProperties.forDirectory(ownerRoot)
        );
        HlsPackagingProperties pkgProps = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 4,
                Duration.ofMinutes(5), Duration.ofSeconds(30),
                scratchDir, 1024L, "ultrafast", 6
        );
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(pkgProps, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(pkgProps, runner);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);

        // Wrap real FFmpeg engine to simulate the local source being modified during/immediately after FFmpeg reads it
        LocalFfmpegHlsPackagingEngine mutatingEngine = new LocalFfmpegHlsPackagingEngine(
                pkgProps, new HlsFfmpegExecutionGate(pkgProps), probe, packager, verifier
        ) {
            @Override
            public LocalHlsPackagingResult packageVideoOnlySource(Path sourceFile)
                    throws IOException, InterruptedException, TimeoutException {
                LocalHlsPackagingResult res = super.packageVideoOnlySource(sourceFile);
                byte[] tampered = Files.readAllBytes(sourceFile);
                tampered[tampered.length - 1] ^= 0x5A;
                Files.write(sourceFile, tampered);
                return res;
            }
        };

        LocalFirstVideoSourceResolver videoResolver = new LocalFirstVideoSourceResolver(
                id -> localStorage,
                new HlsSourceDownloadProperties(dlTempDir, 8 * 1024 * 1024, 50L * 1024 * 1024 * 1024, 3, 100L, Duration.ofMinutes(5), 1024L)
        );

        RecordingDualHlsStorage recordingStorage = new RecordingDualHlsStorage();
        MediaHlsTrackPackagePort trackPackagePort = buildInMemoryTrackPackagePort();

        UUID videoAssetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        StorageKey key = LocalFirstSourceStorageAdapter.buildRegistrationStorageKey(videoAssetId, "lf02-720p.mp4");
        MediaVideoSourceSnapshot snap = new MediaVideoSourceSnapshot(
                videoAssetId, versionId, 1, LocalFirstSourceStorageAdapter.PROVIDER_ID, key,
                ContentHash.of(originalSha), ContentHashStatus.SERVER_COMPUTED, originalBytes.length, MimeType.of("video/mp4")
        );

        // 1. Mutation during real FFmpeg encode -> MUST abort BEFORE upload & BEFORE READY commit
        long tStart = System.nanoTime();
        try (DownloadedSourceScope scope = videoResolver.downloadVerifiedSource(snap)) {
            assertThat(scope.requiresPostEncodeStabilityCheck()).isTrue();
            assertThatThrownBy(() -> {
                try (var localRes = mutatingEngine.packageVideoOnlySource(scope.sourceFile())) {
                    scope.verifySourceUnchanged();
                    throw new AssertionError("Should have failed LF-02 before upload");
                }
            }).isInstanceOf(MediaAssetVersionContentHashMismatchException.class);
        }
        long elapsedMs = (System.nanoTime() - tStart) / 1_000_000L;

        assertThat(recordingStorage.uploadedByDestination.get(HlsStorageDestination.PUBLIC_HLS)).isEmpty();
        assertThat(recordingStorage.uploadedByDestination.get(HlsStorageDestination.PRIVATE_HLS)).isEmpty();
        assertThat(trackPackagePort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)).isEmpty();
        assertThat(Files.exists(movie720)).as("Owner local source must NEVER be deleted on stability mismatch").isTrue();
        try (Stream<Path> scratchRemaining = Files.list(scratchDir)) {
            assertThat(scratchRemaining.toList()).isEmpty();
        }
        System.out.println("MEASURED_LF02_POST_ENCODE_ABORT_MS=" + elapsedMs);

        // Restore original bytes and test deletion during encode
        Files.write(movie720, originalBytes);
        LocalFfmpegHlsPackagingEngine deletingEngine = new LocalFfmpegHlsPackagingEngine(
                pkgProps, new HlsFfmpegExecutionGate(pkgProps), probe, packager, verifier
        ) {
            @Override
            public LocalHlsPackagingResult packageVideoOnlySource(Path sourceFile)
                    throws IOException, InterruptedException, TimeoutException {
                LocalHlsPackagingResult res = super.packageVideoOnlySource(sourceFile);
                Files.delete(sourceFile);
                return res;
            }
        };
        try (DownloadedSourceScope scope = videoResolver.downloadVerifiedSource(snap)) {
            assertThatThrownBy(() -> {
                try (var localRes = deletingEngine.packageVideoOnlySource(scope.sourceFile())) {
                    scope.verifySourceUnchanged();
                    throw new AssertionError("Should have failed LF-02 before upload");
                }
            }).isInstanceOf(StorageObjectNotFoundException.class);
        }
        assertThat(recordingStorage.uploadedByDestination.get(HlsStorageDestination.PUBLIC_HLS)).isEmpty();
        assertThat(trackPackagePort.findReadyPackage(videoAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS)).isEmpty();
        try (Stream<Path> scratchRemaining = Files.list(scratchDir)) {
            assertThat(scratchRemaining.toList()).isEmpty();
        }
    }

    private static void runChecked(BoundedSubprocessRunner runner, Path workDir, Duration timeout, List<String> cmd) throws Exception {
        BoundedSubprocessRunner.ProcessResult res = runner.execute(cmd, workDir, timeout, 16_384);
        assertThat(res.exitCode()).as("FFmpeg failed: %s", res.output()).isZero();
    }

    private static String sha256File(Path path) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(Files.readAllBytes(path));
        return HexFormat.of().formatHex(md.digest()).toLowerCase(Locale.ROOT);
    }

    private static final class RecordingDualHlsStorage implements HlsDualDestinationStoragePort {
        final Map<HlsStorageDestination, List<String>> uploadedByDestination = new LinkedHashMap<>();

        RecordingDualHlsStorage() {
            uploadedByDestination.put(HlsStorageDestination.PUBLIC_HLS, new ArrayList<>());
            uploadedByDestination.put(HlsStorageDestination.PRIVATE_HLS, new ArrayList<>());
        }

        @Override
        public HlsTypedPackageVerification uploadAndVerifyTypedPackage(HlsTypedPackageUploadCommand command) {
            var manifest = command.expectedManifest();
            List<String> keys = uploadedByDestination.get(command.destination());
            for (var artifact : manifest.orderedArtifacts()) {
                keys.add(artifact.objectKey().value());
            }
            return HlsTypedPackageVerification.fromRemoteVerification(
                    command.bucketName(),
                    manifest,
                    new HlsTypedPackageVerification.RemoteVerificationEvidence(
                            HlsRemoteIntegrityProof.STREAMED_GET_ALL_ARTIFACTS_WITH_EXACT_LISTING,
                            true,
                            true,
                            true,
                            manifest.objectCount(),
                            manifest.entryManifestSha256(),
                            manifest.totalSizeBytes(),
                            manifest.objectCount(),
                            NOW
                    )
            );
        }

        @Override
        public String configuredBucketFor(HlsStorageDestination destination) {
            return destination == HlsStorageDestination.PUBLIC_HLS ? "kiemlai-hls-public-test" : "kiemlai-hls-private-test";
        }

        @Override
        public Optional<String> resolvePublicCdnBaseUrl() {
            return Optional.of("https://hls.kiemlai.test");
        }

        @Override
        public HlsTypedPackageVerification verifyRemoteTypedPackage(
                com.universe.media.application.ports.storage.HlsTypedRemoteVerificationCommand command
        ) {
            throw new UnsupportedOperationException("Not used in local-first upload test");
        }

        @Override
        public void putImmutablePublicTextArtifact(StorageKey objectKey, byte[] contentBytes, MimeType contentType, String cacheControl) {
            uploadedByDestination.get(HlsStorageDestination.PUBLIC_HLS).add(objectKey.value());
        }
    }

    private static MediaHlsTrackPackagePort buildInMemoryTrackPackagePort() {
        List<TrackPackageRecord> records = new ArrayList<>();
        MediaHlsTrackPackagePort port = mock(MediaHlsTrackPackagePort.class);
        when(port.saveNewReadyPackage(any(TrackPackageRecord.class))).thenAnswer(inv -> {
            TrackPackageRecord rec = inv.getArgument(0);
            records.removeIf(r -> r.id().equals(rec.id()));
            records.add(rec);
            return rec;
        });
        when(port.findById(any(UUID.class))).thenAnswer(inv -> {
            UUID id = inv.getArgument(0);
            return records.stream().filter(r -> id.equals(r.id())).findFirst();
        });
        when(port.findReadyPackage(any(UUID.class), any(Integer.class), any(HlsPackageMode.class), any(HlsStorageDestination.class)))
                .thenAnswer(inv -> {
                    UUID assetId = inv.getArgument(0);
                    int ver = inv.getArgument(1);
                    HlsPackageMode mode = inv.getArgument(2);
                    HlsStorageDestination dest = inv.getArgument(3);
                    return records.stream()
                            .filter(r -> assetId.equals(r.assetId())
                                    && r.sourceVersionNumber() == ver
                                    && r.packageMode() == mode
                                    && r.destination() == dest
                                    && "READY".equals(r.status()))
                            .findFirst();
                });
        when(port.findReadyPackageForUpdate(any(UUID.class), any(Integer.class), any(HlsPackageMode.class), any(HlsStorageDestination.class)))
                .thenAnswer(inv -> port.findReadyPackage(
                        inv.getArgument(0), inv.getArgument(1), inv.getArgument(2), inv.getArgument(3)
                ));
        return port;
    }
}
