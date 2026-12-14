package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsMasterManifestComposer;
import com.universe.media.application.hls.HlsPlaybackTokenService;
import com.universe.media.application.hls.HlsTypedPackageManifestJsonCodec;
import com.universe.media.application.hls.HybridHlsPackagingCoordinator;
import com.universe.media.application.hls.MediaHlsPlaybackContractService;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsCompactPackageToken;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsVideoRenditionTier;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;

/**
 * CP06-C verification suite for Compact Immutable R2 Storage Keys (V2) alongside full
 * backward compatibility with existing V1 packages.
 */
class HlsCompactStorageKeyV2Test {

    private static final StorageProviderId R2_HLS = StorageProviderId.of("r2-hls");
    private static final ContentHash SHA_A = ContentHash.of("a".repeat(64));
    private static final ContentHash SHA_B = ContentHash.of("b".repeat(64));
    private static final ContentHash SHA_C = ContentHash.of("c".repeat(64));
    private static final ContentHash SHA_D = ContentHash.of("d".repeat(64));

    @Test
    void compactPackageTokenRoundTripsUuidAndRejectsNonCanonicalBits() {
        for (int i = 0; i < 16; i++) {
            UUID uuid = UUID.randomUUID();
            String token = HlsCompactPackageToken.encode(uuid);
            assertThat(token).hasSize(22);
            assertThat(HlsCompactPackageToken.isCanonical(token)).isTrue();
            assertThat(HlsCompactPackageToken.decodeStrict(token)).isEqualTo(uuid);
        }

        // Fixed boundary UUIDs (all-zero and all-ones)
        UUID zero = new UUID(0L, 0L);
        assertThat(HlsCompactPackageToken.encode(zero)).isEqualTo("AAAAAAAAAAAAAAAAAAAAAA");
        assertThat(HlsCompactPackageToken.decodeStrict("AAAAAAAAAAAAAAAAAAAAAA")).isEqualTo(zero);

        UUID ones = new UUID(-1L, -1L);
        assertThat(HlsCompactPackageToken.encode(ones)).isEqualTo("_____________________w");
        assertThat(HlsCompactPackageToken.decodeStrict("_____________________w")).isEqualTo(ones);

        // 22nd character outside [AQgw] has non-zero unused trailing bits -> rejected
        assertThat(HlsCompactPackageToken.isCanonical("AAAAAAAAAAAAAAAAAAAAAB")).isFalse();
        assertThat(HlsCompactPackageToken.isCanonical("0123456789ABCDEFabcdef")).isFalse();
        assertThat(HlsCompactPackageToken.isCanonical("too-short")).isFalse();
        assertThat(HlsCompactPackageToken.isCanonical("AAAAAAAAAAAAAAAAAAAAAA==")).isFalse();
        assertThatThrownBy(() -> HlsCompactPackageToken.decodeStrict("AAAAAAAAAAAAAAAAAAAAAB"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void keyValidatorSupportsDualV1AndV2FormatsAndRejectsCrossModeOrTraversal() {
        UUID assetId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String token = HlsCompactPackageToken.encode(pkgUuid);

        // V1 default prefix
        StorageKey v1VideoPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid
        );
        assertThat(v1VideoPrefix.value()).isEqualTo("objects/hls/video/" + assetId + "/v1/" + pkgUuid + "/");

        // V2 compact video & audio prefixes
        StorageKey v2VideoPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        );
        assertThat(v2VideoPrefix.value()).isEqualTo("hls/v/" + token + "/");

        StorageKey v2AudioPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, assetId, 2, pkgUuid, HlsStorageKeyFormat.V2
        );
        assertThat(v2AudioPrefix.value()).isEqualTo("hls/a/" + token + "/");

        // COMBINED_LEGACY rejects V2
        assertThatThrownBy(() -> HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.COMBINED_LEGACY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        )).isInstanceOf(IllegalArgumentException.class);

        // Prefix validation matches identity for V2
        var parsedV2Video = HlsPackageKeyValidator.validatePrefixMatchesIdentity(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid, v2VideoPrefix
        );
        assertThat(parsedV2Video.keyFormat()).isEqualTo(HlsStorageKeyFormat.V2);
        assertThat(parsedV2Video.entryManifestKey().value()).isEqualTo("hls/v/" + token + "/master.m3u8");

        var parsedV2Audio = HlsPackageKeyValidator.validatePrefixMatchesIdentity(
                HlsPackageMode.AUDIO_ONLY, assetId, 2, pkgUuid, v2AudioPrefix
        );
        assertThat(parsedV2Audio.keyFormat()).isEqualTo(HlsStorageKeyFormat.V2);
        assertThat(parsedV2Audio.entryManifestKey().value()).isEqualTo("hls/a/" + token + "/playlist.m3u8");

        // Cross-mode prefix mismatch rejected
        assertThatThrownBy(() -> HlsPackageKeyValidator.validatePrefixMatchesIdentity(
                HlsPackageMode.AUDIO_ONLY, assetId, 1, pkgUuid, v2VideoPrefix
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsPackageKeyValidator.validatePrefixMatchesIdentity(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid, v2AudioPrefix
        )).isInstanceOf(IllegalArgumentException.class);

        // Wrong packageUuid rejected
        assertThatThrownBy(() -> HlsPackageKeyValidator.validatePrefixMatchesIdentity(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, UUID.randomUUID(), v2VideoPrefix
        )).isInstanceOf(IllegalArgumentException.class);

        // V2 relative video tier paths accepted (no "video/" wrapper)
        var segClass = HlsPackageKeyValidator.validateAndClassifyRelativePath(
                HlsPackageMode.VIDEO_ONLY, "1080p/seg_00001.m4s"
        );
        assertThat(segClass.artifactType()).isEqualTo(HlsArtifactType.MEDIA_SEGMENT);
        assertThat(segClass.uploadStage()).isEqualTo(HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS);

        var plClass = HlsPackageKeyValidator.validateAndClassifyRelativePath(
                HlsPackageMode.VIDEO_ONLY, "2160p/playlist.m3u8"
        );
        assertThat(plClass.artifactType()).isEqualTo(HlsArtifactType.MEDIA_PLAYLIST);
        assertThat(plClass.uploadStage()).isEqualTo(HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS);

        // V1 relative video tier paths still accepted
        assertThat(HlsPackageKeyValidator.validateAndClassifyRelativePath(
                HlsPackageMode.VIDEO_ONLY, "video/720p/seg_00001.m4s"
        ).artifactType()).isEqualTo(HlsArtifactType.MEDIA_SEGMENT);

        // Public text artifact allowlist supports V1, V2, and subtitles
        assertThat(HlsPackageKeyValidator.isAllowedPublicTextArtifactKey("objects/hls/" + assetId + "/v1/" + pkgUuid + "/master.m3u8")).isTrue();
        assertThat(HlsPackageKeyValidator.isAllowedPublicTextArtifactKey("hls/v/" + token + "/master.m3u8")).isTrue();
        assertThat(HlsPackageKeyValidator.isAllowedPublicTextArtifactKey("hls/a/" + token + "/playlist.m3u8")).isTrue();
        assertThat(HlsPackageKeyValidator.isAllowedPublicTextArtifactKey("objects/subtitles/sub.vtt")).isTrue();
        assertThat(HlsPackageKeyValidator.isAllowedPublicTextArtifactKey("hls/v/not-canonical/master.m3u8")).isFalse();
        assertThat(HlsPackageKeyValidator.isAllowedPublicTextArtifactKey("arbitrary/key.m3u8")).isFalse();
    }

    @Test
    void manifestJsonCodecAndPlaybackTokenServiceSupportV2CompactKeys() {
        UUID assetId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        HlsTypedPackageIdentity v2VideoId = HlsTypedPackageIdentity.ofVideoOnly(
                assetId, 1, pkgUuid, R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
        );
        String prefix = v2VideoId.basePrefix().value();
        HlsTypedPackageManifest v2Manifest = new HlsTypedPackageManifest(
                v2VideoId,
                List.of(
                        new HlsTypedArtifactDescriptor(HlsPackageMode.VIDEO_ONLY, "1080p/init_0.mp4",
                                StorageKey.of(prefix + "1080p/init_0.mp4"), 700, SHA_A,
                                HlsArtifactType.INIT_SEGMENT, MimeType.of("video/mp4"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS),
                        new HlsTypedArtifactDescriptor(HlsPackageMode.VIDEO_ONLY, "1080p/seg_00001.m4s",
                                StorageKey.of(prefix + "1080p/seg_00001.m4s"), 2048, SHA_B,
                                HlsArtifactType.MEDIA_SEGMENT, MimeType.of("video/iso.segment"), HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS),
                        new HlsTypedArtifactDescriptor(HlsPackageMode.VIDEO_ONLY, "1080p/playlist.m3u8",
                                StorageKey.of(prefix + "1080p/playlist.m3u8"), 300, SHA_C,
                                HlsArtifactType.MEDIA_PLAYLIST, MimeType.of("application/vnd.apple.mpegurl"), HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS),
                        new HlsTypedArtifactDescriptor(HlsPackageMode.VIDEO_ONLY, "master.m3u8",
                                StorageKey.of(prefix + "master.m3u8"), 200, SHA_D,
                                HlsArtifactType.MASTER_MANIFEST, MimeType.of("application/vnd.apple.mpegurl"), HlsUploadStage.STAGE_3_MASTER_MANIFEST)
                ),
                "{\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":1,\"playlist\":\"1080p/playlist.m3u8\"}],\"audio\":null}"
        );

        String serialized = HlsTypedPackageManifestJsonCodec.serialize(v2Manifest);
        HlsTypedPackageManifest deserialized = HlsTypedPackageManifestJsonCodec.deserialize(serialized);
        assertThat(deserialized.identity().basePrefix()).isEqualTo(v2VideoId.basePrefix());
        assertThat(deserialized.objectCount()).isEqualTo(4);
        assertThat(deserialized.orderedArtifacts()).extracting(HlsTypedArtifactDescriptor::relativePath)
                .containsExactly("1080p/init_0.mp4", "1080p/seg_00001.m4s", "1080p/playlist.m3u8", "master.m3u8");

        // Playback token service accepts V2 compact private audio prefix and rejects V2 video prefix
        HybridHlsPlaybackProperties props = new HybridHlsPlaybackProperties();
        props.setEnabled(true);
        props.setActiveKeyId("k1");
        props.setPrivateWorkerBaseUrl("https://audio.kiemlaiuni.com");
        props.setTokenTtl(Duration.ofSeconds(300));
        props.setSigningKeys(Map.of("k1", "test-secret-key-minimum-32-chars-0123456789"));
        HlsPlaybackTokenService tokenService = new HlsPlaybackTokenService(props);

        HlsTypedPackageIdentity v2AudioId = HlsTypedPackageIdentity.ofAudioOnly(
                assetId, 1, UUID.randomUUID(), R2_HLS, HlsStorageDestination.PRIVATE_HLS, HlsStorageKeyFormat.V2
        );
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        Instant now = Instant.parse("2026-04-15T12:00:00Z");

        var issued = tokenService.issuePrivateAudioToken(
                UUID.randomUUID(), entryId, trackId, assetId, v2AudioId.basePrefix().value(), 1, now
        );
        assertThat(issued.workerPlaylistUrl()).startsWith("https://audio.kiemlaiuni.com/t/");
        var verified = tokenService.verifyToken(issued.compactToken(), 1L, now.plusSeconds(30));
        assertThat(verified.basePrefix()).isEqualTo(v2AudioId.basePrefix().value());
        assertThat(verified.audioAssetId()).isEqualTo(assetId);

        assertThatThrownBy(() -> tokenService.issuePrivateAudioToken(
                UUID.randomUUID(), entryId, trackId, assetId, v2VideoId.basePrefix().value(), 1, now
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void coordinatorDefaultsToV1DormantFormatAndMasterComposerEmitsCompactV2Urls() {
        HybridHlsPackagingCoordinator defaultCoord = new HybridHlsPackagingCoordinator(
                mock(LocalFfmpegHlsPackagingEngine.class),
                mock(HlsDualDestinationStoragePort.class),
                mock(MediaHlsTrackPackagePort.class)
        );
        assertThat(defaultCoord.storageKeyFormat()).isEqualTo(HlsStorageKeyFormat.V1);
        assertThat(HlsStorageKeyFormat.fromPropertyOrDefault(null)).isEqualTo(HlsStorageKeyFormat.V1);
        assertThat(HlsStorageKeyFormat.fromPropertyOrDefault("  ")).isEqualTo(HlsStorageKeyFormat.V1);
        assertThat(HlsStorageKeyFormat.fromPropertyOrDefault("V2")).isEqualTo(HlsStorageKeyFormat.V2);

        // Master playlist composition works cleanly with V2 compact video & audio prefixes
        String v2VideoPrefix = "hls/v/" + HlsCompactPackageToken.encode(UUID.randomUUID()) + "/";
        String v2AudioKey = "hls/a/" + HlsCompactPackageToken.encode(UUID.randomUUID()) + "/playlist.m3u8";

        HlsMasterManifestComposer composer = new HlsMasterManifestComposer();
        String master = composer.composeStaticPublicMaster(
                "https://hls.kiemlaiuni.com",
                v2VideoPrefix,
                List.of(new HlsMasterManifestComposer.VideoVariant(5_000_000L, "1920x804", "avc1.640028", "1080p/playlist.m3u8")),
                List.of(new HlsMasterManifestComposer.AudioRendition(
                        HlsStorageDestination.PUBLIC_HLS, "vi", "Tiếng Việt", true, true,
                        "https://hls.kiemlaiuni.com/" + v2AudioKey
                ))
        );
        assertThat(master).contains("https://hls.kiemlaiuni.com/" + v2VideoPrefix + "1080p/playlist.m3u8");
        assertThat(master).contains("https://hls.kiemlaiuni.com/" + v2AudioKey);
        assertThat(master).doesNotContain("/video/");
    }

    @Test
    void realFfmpegV2CompactPackagingProducesCompactLayoutAndVerifiedInventory(@TempDir Path tempDir) throws Exception {
        boolean ffmpegRequired = Boolean.getBoolean("screen.ffmpeg.ci.required");
        boolean ffmpegAvailable = isFfmpegAvailable();
        if (!ffmpegRequired) {
            assumeTrue(ffmpegAvailable, "ffmpeg/ffprobe not available in local PATH.");
        } else {
            assertThat(ffmpegAvailable).as("screen.ffmpeg.ci.required=true requires ffmpeg/ffprobe").isTrue();
        }

        Path sourceDir = Files.createDirectories(tempDir.resolve("src"));
        Path scratchDir = Files.createDirectories(tempDir.resolve("scratch"));
        Path videoSource = sourceDir.resolve("sample-1080p.mp4");
        generateSyntheticMp4(videoSource);

        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2,
                Duration.ofSeconds(120), Duration.ofSeconds(30),
                scratchDir, 1024L * 1024L, "ultrafast", 4
        );
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(props, runner);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                props, new HlsFfmpegExecutionGate(1), probe, packager, verifier
        );

        UUID videoAssetId = UUID.randomUUID();
        UUID videoPkgUuid = UUID.randomUUID();
        String videoToken = HlsCompactPackageToken.encode(videoPkgUuid);
        HlsRequestedRenditions requested = HlsRequestedRenditions.ofTiers(
                Set.of(HlsVideoRenditionTier.P1080, HlsVideoRenditionTier.P720)
        );

        try (var result = engine.packageVideoOnlySource(videoSource, requested, HlsStorageKeyFormat.V2)) {
            assertThat(result.packageRoot().resolve("video")).doesNotExist();
            assertThat(result.packageRoot().resolve("1080p/playlist.m3u8")).isRegularFile();
            assertThat(result.packageRoot().resolve("720p/playlist.m3u8")).isRegularFile();

            String masterText = Files.readString(result.packageRoot().resolve("master.m3u8"));
            assertThat(masterText).contains("1080p/playlist.m3u8");
            assertThat(masterText).contains("720p/playlist.m3u8");
            assertThat(masterText).doesNotContain("video/");

            assertThat(result.verificationReport().renditionsSummaryJson())
                    .contains("\"playlist\":\"1080p/playlist.m3u8\"")
                    .contains("\"playlist\":\"720p/playlist.m3u8\"");

            var inventory = LocalHlsPackageInventory.fromVerifiedVideoResult(
                    result, videoAssetId, 1, videoPkgUuid, R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
            );
            HlsTypedPackageManifest manifest = inventory.expectedManifest();
            assertThat(manifest.identity().basePrefix().value()).isEqualTo("hls/v/" + videoToken + "/");
            assertThat(manifest.identity().entryManifestKey().value()).isEqualTo("hls/v/" + videoToken + "/master.m3u8");
            assertThat(manifest.orderedArtifacts())
                    .allSatisfy(d -> assertThat(d.objectKey().value()).startsWith("hls/v/" + videoToken + "/"));
            assertThat(manifest.orderedArtifacts())
                    .noneMatch(d -> d.relativePath().startsWith("video/"));
        }

        UUID audioAssetId = UUID.randomUUID();
        UUID audioPkgUuid = UUID.randomUUID();
        String audioToken = HlsCompactPackageToken.encode(audioPkgUuid);
        try (var audioResult = engine.packageAudioOnlySource(videoSource)) {
            var audioInv = LocalHlsPackageInventory.fromVerifiedAudioResult(
                    audioResult, audioAssetId, 1, audioPkgUuid, R2_HLS, HlsStorageDestination.PUBLIC_HLS, HlsStorageKeyFormat.V2
            );
            assertThat(audioInv.expectedManifest().identity().basePrefix().value()).isEqualTo("hls/a/" + audioToken + "/");
            assertThat(audioInv.expectedManifest().identity().entryManifestKey().value())
                    .isEqualTo("hls/a/" + audioToken + "/playlist.m3u8");
        }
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
                "-f", "lavfi", "-i", "testsrc2=size=1920x1080:rate=24:duration=4",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=4",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k",
                "-movflags", "+faststart",
                output.toString()
        ).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as("Synthetic MP4 generation failed: %s", out).isEqualTo(0);
    }
}
