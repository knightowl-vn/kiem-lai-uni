package com.universe.media.infrastructure.hls;

import com.universe.media.application.ports.storage.HlsArtifactStreamSource;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor;
import com.universe.media.application.ports.storage.HlsTypedPackageIdentity;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsUploadStage;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("MS-08 HLS-TRACK-CONTRACT01: Shared VIDEO_ONLY and Independent AUDIO_ONLY Packaging Foundation Tests")
class HlsTrackContractAndPackagingTest {

    private static final StorageProviderId R2_HLS = StorageProviderId.of("r2-hls");
    private static final UUID VIDEO_ASSET_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final UUID VIDEO_PKG_UUID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
    private static final UUID ORIG_AUDIO_ASSET_ID = UUID.fromString("22222222-3333-4444-5555-666666666666");
    private static final UUID ORIG_AUDIO_PKG_UUID = UUID.fromString("bbbbbbbb-cccc-dddd-eeee-ffffffffffff");
    private static final UUID DUB_AUDIO_ASSET_ID = UUID.fromString("33333333-4444-5555-6666-777777777777");
    private static final UUID DUB_AUDIO_PKG_UUID = UUID.fromString("cccccccc-dddd-eeee-ffff-000000000000");

    @Test
    @DisplayName("Tests 1-3, 10-11: Legacy COMBINED_LEGACY preserved while VIDEO_ONLY has no audio and AUDIO_ONLY has no video")
    void shouldPlanBuildVerifyCombinedLegacyVideoOnlyAndAudioOnly(@TempDir Path tempDir) throws Exception {
        HlsPackagingProperties props = HlsPackagingProperties.localDefaults(tempDir.resolve("scratch"));
        Path mp4Source = Files.write(tempDir.resolve("episode.mp4"), new byte[]{1, 2, 3, 4});
        Path dubAudioSource = Files.write(tempDir.resolve("dub-vi.mp3"), new byte[]{5, 6, 7, 8});

        AtomicInteger videoEncodeCalls = new AtomicInteger(0);
        AtomicInteger audioEncodeCalls = new AtomicInteger(0);

        BoundedSubprocessRunner stubRunner = new StubMediaRunner(mp4Source, dubAudioSource, videoEncodeCalls, audioEncodeCalls, 12.0, false);
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, stubRunner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(props, stubRunner);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                props, new HlsFfmpegExecutionGate(props), probe, packager, verifier
        );

        // 1. COMBINED_LEGACY still produces video + audio/main + master.m3u8 identically
        try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult combined = engine.packageLocalSource(mp4Source)) {
            assertThat(combined.plan().packageMode()).isEqualTo(HlsPackageMode.COMBINED_LEGACY);
            assertThat(combined.plan().includeAudio()).isTrue();
            assertThat(combined.plan().audioRelativeDir()).isEqualTo("audio/main");
            assertThat(combined.ffmpegCommand()).contains("-map", "0:a:0");

            LocalHlsPackageInventory legacyInv = LocalHlsPackageInventory.fromVerifiedResult(
                    combined, VIDEO_ASSET_ID, 1, VIDEO_PKG_UUID, R2_HLS
            );
            assertThat(legacyInv.expectedManifest().identity().basePrefix().value())
                    .isEqualTo("objects/hls/" + VIDEO_ASSET_ID + "/v1/" + VIDEO_PKG_UUID + "/");
            assertThat(legacyInv.expectedManifest().orderedArtifacts())
                    .anyMatch(d -> d.relativePath().equals("audio/main/seg_00000.m4s"));
        }

        // 2. VIDEO_ONLY produces shared video ladder with ZERO audio output even from audio-bearing MP4
        int priorVideoCalls = videoEncodeCalls.get();
        try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult videoOnly = engine.packageVideoOnlySource(mp4Source)) {
            assertThat(videoEncodeCalls.get()).isEqualTo(priorVideoCalls + 1);
            assertThat(videoOnly.plan().packageMode()).isEqualTo(HlsPackageMode.VIDEO_ONLY);
            assertThat(videoOnly.plan().includeAudio()).isFalse();
            assertThat(videoOnly.ffmpegCommand()).contains("-an", "-sn", "-dn").doesNotContain("0:a:0");
            assertThat(Files.exists(videoOnly.packageRoot().resolve("audio"))).isFalse();

            LocalHlsPackageInventory.LocalHlsTypedPackageInventory videoInv =
                    LocalHlsPackageInventory.fromVerifiedVideoResult(
                            videoOnly, VIDEO_ASSET_ID, 1, VIDEO_PKG_UUID, R2_HLS, HlsStorageDestination.PUBLIC_HLS
                    );
            HlsTypedPackageManifest manifest = videoInv.expectedManifest();
            assertThat(manifest.identity().packageMode()).isEqualTo(HlsPackageMode.VIDEO_ONLY);
            assertThat(manifest.identity().destination()).isEqualTo(HlsStorageDestination.PUBLIC_HLS);
            assertThat(manifest.identity().basePrefix().value())
                    .isEqualTo("objects/hls/video/" + VIDEO_ASSET_ID + "/v1/" + VIDEO_PKG_UUID + "/");
            assertThat(manifest.stage3MasterManifest()).isPresent();
            assertThat(manifest.orderedArtifacts())
                    .noneMatch(a -> a.relativePath().startsWith("audio/"));
        }

        // 3, 10, 11. AUDIO_ONLY produces AAC-LC 48kHz stereo fMP4 init + segments + playlist.m3u8 with ZERO video
        int videoCallsAfterVideoPkg = videoEncodeCalls.get();
        try (LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult audioOnly =
                     engine.packageAudioOnlySource(dubAudioSource, 6, 0, 12.0, 2.0)) {
            assertThat(videoEncodeCalls.get()).isEqualTo(videoCallsAfterVideoPkg);
            assertThat(audioEncodeCalls.get()).isEqualTo(1);
            assertThat(audioOnly.ffmpegCommand())
                    .contains("-vn", "-sn", "-dn", "-c:a:0", "aac", "-profile:a:0", "aac_low", "-ar", "48000", "-ac", "2");
            assertThat(audioOnly.verificationReport().bmffTfdtVerified()).isTrue();
            assertThat(audioOnly.verificationReport().sampleRateHz()).isEqualTo(48_000);
            assertThat(audioOnly.verificationReport().channels()).isEqualTo(2);

            LocalHlsPackageInventory.LocalHlsTypedPackageInventory audioInv =
                    LocalHlsPackageInventory.fromVerifiedAudioResult(
                            audioOnly, DUB_AUDIO_ASSET_ID, 1, DUB_AUDIO_PKG_UUID, R2_HLS, HlsStorageDestination.PRIVATE_HLS
                    );
            HlsTypedPackageManifest audioManifest = audioInv.expectedManifest();
            assertThat(audioManifest.identity().packageMode()).isEqualTo(HlsPackageMode.AUDIO_ONLY);
            assertThat(audioManifest.identity().destination()).isEqualTo(HlsStorageDestination.PRIVATE_HLS);
            assertThat(audioManifest.identity().basePrefix().value())
                    .isEqualTo("objects/hls/audio/" + DUB_AUDIO_ASSET_ID + "/v1/" + DUB_AUDIO_PKG_UUID + "/");
            assertThat(audioManifest.stage3MasterManifest()).isEmpty();
            assertThat(audioManifest.orderedArtifacts())
                    .extracting(HlsTypedArtifactDescriptor::relativePath)
                    .containsExactly("init.mp4", "seg_00000.m4s", "seg_00001.m4s", "playlist.m3u8");
        }
    }

    @Test
    @DisplayName("Tests 4-6: Dedicated audio probe accepts audio-only input and rejects missing audio; legacy video probe still requires video")
    void shouldKeepStrictVideoProbeWhileAllowingAudioOnlyProbe(@TempDir Path tempDir) throws Exception {
        Path silentMp4 = Files.write(tempDir.resolve("silent.mp4"), new byte[]{1, 2});
        Path audioMp3 = Files.write(tempDir.resolve("voiceover.mp3"), new byte[]{3, 4});

        BoundedSubprocessRunner runner = new BoundedSubprocessRunner() {
            @Override
            public ProcessResult execute(List<String> cmd, Path workDir, Duration timeout, int maxBytes) {
                String target = cmd.get(cmd.size() - 1);
                if (target.endsWith("silent.mp4")) {
                    return new ProcessResult(0, """
                            {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","duration":"12.0"},
                             "streams":[{"codec_type":"video","codec_name":"h264","width":1280,"height":720,"pix_fmt":"yuv420p","avg_frame_rate":"24/1","r_frame_rate":"24/1"}]}
                            """, 5);
                }
                return new ProcessResult(0, """
                        {"format":{"format_name":"mp3","duration":"12.0","start_time":"0.0"},
                         "streams":[{"codec_type":"audio","codec_name":"mp3","channels":2,"sample_rate":"44100","bit_rate":"192000","duration":"12.0","start_time":"0.0","tags":{"language":"vie"}}]}
                        """, 5);
            }
        };

        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe("ffprobe", runner, Duration.ofSeconds(10));

        // 4. Audio-only input accepted by probeAudioSource
        FfprobeMediaSourceProbe.ProbedAudioSource probedAudio = probe.probeAudioSource(audioMp3);
        assertThat(probedAudio.hasVideoStream()).isFalse();
        assertThat(probedAudio.audioCodec()).isEqualTo("mp3");
        assertThat(probedAudio.sampleRateHz()).isEqualTo(44_100);
        assertThat(probedAudio.language()).isEqualTo("vie");

        // 5. Missing audio stream rejected cleanly by probeAudioSource
        assertThatThrownBy(() -> probe.probeAudioSource(silentMp4))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("no decodable audio stream");

        // 6. Missing video stream STILL rejected by legacy probeSource (not weakened)
        assertThatThrownBy(() -> probe.probeSource(audioMp3))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("no decodable video stream");
    }

    @Test
    @DisplayName("Tests 7-9: Independent canonical prefixes never collide, reject traversal/cross-mode paths, and preserve audio/main legacy rules")
    void shouldValidateIndependentPrefixesAndRejectCrossModeOrTraversalKeys() {
        UUID sharedUuid = UUID.fromString("44444444-5555-6666-7777-888888888888");

        StorageKey combinedPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.COMBINED_LEGACY, sharedUuid, 1, VIDEO_PKG_UUID);
        StorageKey videoPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.VIDEO_ONLY, sharedUuid, 1, VIDEO_PKG_UUID);
        StorageKey audioPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, sharedUuid, 1, VIDEO_PKG_UUID);

        assertThat(combinedPrefix).isNotEqualTo(videoPrefix).isNotEqualTo(audioPrefix);
        assertThat(videoPrefix).isNotEqualTo(audioPrefix);

        // Typed identities construct disjoint canonical object keys and preserve destination metadata
        HlsTypedPackageIdentity pubVideo = HlsTypedPackageIdentity.ofVideoOnly(
                VIDEO_ASSET_ID, 1, VIDEO_PKG_UUID, R2_HLS, HlsStorageDestination.PUBLIC_HLS
        );
        HlsTypedPackageIdentity privAudio = HlsTypedPackageIdentity.ofAudioOnly(
                DUB_AUDIO_ASSET_ID, 2, DUB_AUDIO_PKG_UUID, R2_HLS, HlsStorageDestination.PRIVATE_HLS
        );
        assertThat(pubVideo.masterManifestKey()).contains(StorageKey.of(pubVideo.basePrefix().value() + "master.m3u8"));
        assertThat(privAudio.masterManifestKey()).isEmpty();
        assertThat(privAudio.entryManifestKey().value()).endsWith("/playlist.m3u8");

        // Legacy audio/main rules still work identically for COMBINED_LEGACY
        assertThat(HlsPackageKeyValidator.validateAndClassifyRelativePath("audio/main/seg_00000.m4s").uploadStage())
                .isEqualTo(HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS);
        assertThatThrownBy(() -> HlsPackageKeyValidator.buildAndValidateObjectKey(combinedPrefix, "audio/dub/playlist.m3u8"))
                .isInstanceOf(IllegalArgumentException.class);

        // Cross-mode leaks & path traversal rejected fail-closed
        for (String badVideoPath : List.of("audio/main/playlist.m3u8", "audio/vi/init.mp4", "../master.m3u8", "video/720p/%2e%2e/x.m4s")) {
            assertThatThrownBy(() -> HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.VIDEO_ONLY, videoPrefix, badVideoPath))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String badAudioPath : List.of("master.m3u8", "video/720p/playlist.m3u8", "audio/main/playlist.m3u8", "sub/init.mp4", "../seg_00000.m4s", "seg_00000.m4s?x=1")) {
            assertThatThrownBy(() -> HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, audioPrefix, badAudioPath))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        // AUDIO_ONLY manifest rejects STAGE_3 master manifests
        HlsTypedArtifactDescriptor initDesc = new HlsTypedArtifactDescriptor(
                HlsPackageMode.AUDIO_ONLY,
                "init.mp4",
                HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, audioPrefix, "init.mp4"),
                512L, ContentHash.of("a".repeat(64)),
                HlsArtifactType.INIT_SEGMENT, HlsPackageKeyValidator.MIME_AUDIO_FMP4_INIT, HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS
        );
        HlsTypedArtifactDescriptor segDesc = new HlsTypedArtifactDescriptor(
                HlsPackageMode.AUDIO_ONLY,
                "seg_00000.m4s",
                HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, audioPrefix, "seg_00000.m4s"),
                1024L, ContentHash.of("b".repeat(64)),
                HlsArtifactType.MEDIA_SEGMENT, HlsPackageKeyValidator.MIME_AUDIO_FMP4_SEGMENT, HlsUploadStage.STAGE_1_INIT_AND_SEGMENTS
        );
        HlsTypedArtifactDescriptor plDesc = new HlsTypedArtifactDescriptor(
                HlsPackageMode.AUDIO_ONLY,
                "playlist.m3u8",
                HlsPackageKeyValidator.buildAndValidateObjectKey(HlsPackageMode.AUDIO_ONLY, audioPrefix, "playlist.m3u8"),
                256L, ContentHash.of("c".repeat(64)),
                HlsArtifactType.MEDIA_PLAYLIST, HlsPackageKeyValidator.MIME_HLS_PLAYLIST, HlsUploadStage.STAGE_2_MEDIA_PLAYLISTS
        );
        HlsTypedPackageIdentity audioId = HlsTypedPackageIdentity.ofAudioOnly(
                sharedUuid, 1, VIDEO_PKG_UUID, R2_HLS, HlsStorageDestination.PRIVATE_HLS
        );
        HlsTypedPackageManifest audioManifest = new HlsTypedPackageManifest(audioId, List.of(plDesc, segDesc, initDesc), "{\"mode\":\"AUDIO_ONLY\"}");
        assertThat(audioManifest.objectCount()).isEqualTo(3);
        assertThat(audioManifest.stage3MasterManifest()).isEmpty();
    }

    @Test
    @DisplayName("Tests 12-14: Audio verifier rejects missing/stray files, duration mismatch, negative start_time, and non-monotonic BMFF tfdt")
    void shouldFailClosedOnAudioDurationMismatchTimestampAnomaliesAndStrayArtifacts(@TempDir Path tempDir) throws Exception {
        HlsLadderPlanner planner = new HlsLadderPlanner();
        FfprobeMediaSourceProbe.ProbedAudioSource dubSource = new FfprobeMediaSourceProbe.ProbedAudioSource(
                "mp3", false, 1, 0, "mp3", 2, 48_000, 128_000L, 18.0, 0.0, "vie"
        );

        // 13a. Plan-time duration drift fails fast without stretching/trimming (18.0s vs 12.0s video > 2.0s tolerance)
        assertThatThrownBy(() -> planner.planAudioOnly(dubSource, 6, 12.0, 2.0))
                .isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                .hasMessageContaining("diverges from target video duration");

        // Negative and +3.0s positive leading source start timestamps fail fast without silent shift
        FfprobeMediaSourceProbe.ProbedAudioSource negStartSource = new FfprobeMediaSourceProbe.ProbedAudioSource(
                "wav", false, 1, 0, "pcm_s16le", 2, 48_000, 1536_000L, 12.0, -0.5, "vie"
        );
        assertThatThrownBy(() -> planner.planAudioOnly(negStartSource, 6, 12.0, 2.0))
                .isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                .hasMessageContaining("exceeds allowed alignment window");

        FfprobeMediaSourceProbe.ProbedAudioSource posOffsetSource = new FfprobeMediaSourceProbe.ProbedAudioSource(
                "m4a", false, 1, 0, "aac", 2, 48_000, 128_000L, 12.0, 3.0, "vie"
        );
        assertThatThrownBy(() -> planner.planAudioOnly(posOffsetSource, 6, 12.0, 2.0))
                .isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                .hasMessageContaining("exceeds allowed alignment window");

        // Prepare verifier with controllable ffprobe playlist output
        double[] probedDuration = {12.0};
        double[] probedStart = {0.0};
        int[] probedPackets = {562};
        FfprobeMediaSourceProbe stubProbe = new FfprobeMediaSourceProbe("ffprobe", new BoundedSubprocessRunner(), Duration.ofSeconds(10)) {
            @Override
            public HlsAudioPlaylistProbe probeHlsAudioPlaylist(Path playlistPath) {
                return new HlsAudioPlaylistProbe(1, "audio", "aac", "LC", 48_000, 2, probedStart[0], probedDuration[0], probedPackets[0]);
            }
        };
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(stubProbe);
        HlsLadderPlanner.AudioPackagingPlan plan = planner.planAudioOnly(
                new FfprobeMediaSourceProbe.ProbedAudioSource(
                        "mp3", false, 1, 0, "mp3", 2, 48_000, 128_000L, 12.0, 0.0, "vie"
                ),
                6, 12.0, 2.0
        );

        Path audioPkg = tempDir.resolve("audio-pkg");
        writeValidAudioPackage(audioPkg, 0L, 288_000L);
        assertThat(verifier.verifyAudioOnly(audioPkg, plan).bmffTfdtVerified()).isTrue();

        // 12a. Unreferenced stray file rejected
        Path stray = Files.write(audioPkg.resolve("stray.bin"), new byte[]{9, 9});
        assertThatThrownBy(() -> verifier.verifyAudioOnly(audioPkg, plan))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("Unreferenced stray file");
        Files.delete(stray);

        // 12b. Disallowed master.m3u8 inside AUDIO_ONLY package rejected
        Path badMaster = Files.writeString(audioPkg.resolve("master.m3u8"), "#EXTM3U\n");
        assertThatThrownBy(() -> verifier.verifyAudioOnly(audioPkg, plan))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("must not contain master.m3u8");
        Files.delete(badMaster);

        // 14a. Non-monotonic BMFF tfdt timestamp rejected (seg_00001 has tfdt <= seg_00000)
        writeAudioSegment(audioPkg.resolve("seg_00001.m4s"), 0L);
        assertThatThrownBy(() -> verifier.verifyAudioOnly(audioPkg, plan))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("Non-monotonic audio segment tfdt");
        writeAudioSegment(audioPkg.resolve("seg_00001.m4s"), 288_000L);

        // 14b. Negative start_time from ffprobe rejected
        probedStart[0] = -0.25;
        assertThatThrownBy(() -> verifier.verifyAudioOnly(audioPkg, plan))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("start_time");
        probedStart[0] = 0.0;

        // 13b. Packaged output #EXTINF vs probed duration mismatch rejected
        probedDuration[0] = 9.0;
        assertThatThrownBy(() -> verifier.verifyAudioOnly(audioPkg, plan))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("#EXTINF duration sum");

        // 13c. Packaged output duration mismatch vs target video duration rejected
        probedDuration[0] = 12.0;
        HlsLadderPlanner.AudioPackagingPlan mismatchedVideoRefPlan = new HlsLadderPlanner.AudioPackagingPlan(
                128, 2, 48_000, 6, 0, "vie", 18.0, 2.0
        );
        assertThatThrownBy(() -> verifier.verifyAudioOnly(audioPkg, mismatchedVideoRefPlan))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("diverges from target video duration");

        // 13d. Sparse/truncated packet stream masquerading as full duration rejected
        probedPackets[0] = 10;
        assertThatThrownBy(() -> verifier.verifyAudioOnly(audioPkg, plan))
                .isInstanceOf(LocalHlsPackageVerifier.HlsPackageVerificationException.class)
                .hasMessageContaining("sparse or truncated");
    }

    @Test
    @DisplayName("Tests 15-16: Adding alternative audio leaves shared video intact without video re-encode, and failures release scratch cleanly")
    void shouldAddIndependentAudioWithoutVideoReencodeAndCleanupFailuresSafely(@TempDir Path tempDir) throws Exception {
        Path scratchRoot = tempDir.resolve("scratch");
        HlsPackagingProperties props = HlsPackagingProperties.localDefaults(scratchRoot);
        Path mp4Source = Files.write(tempDir.resolve("movie.mp4"), new byte[]{1, 2, 3, 4});
        Path dubSource = Files.write(tempDir.resolve("dub-vi.m4a"), new byte[]{5, 6, 7, 8});
        Path brokenDub = Files.write(tempDir.resolve("broken-dub.mp3"), new byte[]{9, 10});

        AtomicInteger videoEncodeCalls = new AtomicInteger(0);
        AtomicInteger audioEncodeCalls = new AtomicInteger(0);
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner() {
            @Override
            public ProcessResult execute(List<String> cmd, Path workDir, Duration timeout, int maxBytes) throws IOException {
                String exe = cmd.get(0);
                if ("ffprobe".equals(exe)) {
                    String target = cmd.get(cmd.size() - 1);
                    if (target.endsWith("broken-dub.mp3")) {
                        return new ProcessResult(0, """
                                {"format":{"format_name":"mp3","duration":"45.0","start_time":"0.0"},
                                 "streams":[{"codec_type":"audio","codec_name":"mp3","channels":2,"sample_rate":"48000","bit_rate":"128000","duration":"45.0","start_time":"0.0"}]}
                                """, 5);
                    }
                    if (target.endsWith("playlist.m3u8")) {
                        if (workDir.toString().contains("video")) {
                            return new ProcessResult(0, """
                                    {"format":{"duration":"12.0"},
                                     "streams":[{"codec_type":"video","codec_name":"h264","width":1280,"height":720,"nb_read_packets":"288"}]}
                                    """, 5);
                        }
                        return new ProcessResult(0, """
                                {"format":{"duration":"12.0","start_time":"0.0"},
                                 "streams":[{"codec_type":"audio","codec_name":"aac","profile":"LC","sample_rate":48000,"channels":2,"start_time":"0.0","nb_read_packets":"562"}]}
                                """, 5);
                    }
                    if (target.endsWith("movie.mp4")) {
                        return new ProcessResult(0, """
                                {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","duration":"12.0"},
                                 "streams":[
                                   {"codec_type":"video","codec_name":"h264","width":1280,"height":720,"pix_fmt":"yuv420p","avg_frame_rate":"24/1","r_frame_rate":"24/1"},
                                   {"codec_type":"audio","codec_name":"aac","channels":2,"sample_rate":"48000","duration":"12.0","start_time":"0.0","tags":{"language":"jpn"}}
                                 ]}
                                """, 5);
                    }
                    return new ProcessResult(0, """
                            {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","duration":"12.0","start_time":"0.0"},
                             "streams":[{"codec_type":"audio","codec_name":"aac","channels":2,"sample_rate":"48000","duration":"12.0","start_time":"0.0","tags":{"language":"vie"}}]}
                            """, 5);
                }
                // ffmpeg invocations
                if (cmd.contains("-vn")) {
                    audioEncodeCalls.incrementAndGet();
                    writeValidAudioPackage(workDir, 0L, 288_000L);
                } else {
                    videoEncodeCalls.incrementAndGet();
                    writeVideoOnlyPackage(workDir);
                }
                return new ProcessResult(0, "", 10);
            }
        };

        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(props, runner);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                props, new HlsFfmpegExecutionGate(props), probe, packager, verifier
        );

        // Step 1: Produce shared VIDEO_ONLY ladder once
        try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult videoResult = engine.packageVideoOnlySource(mp4Source)) {
            assertThat(videoEncodeCalls.get()).isEqualTo(1);
            assertThat(audioEncodeCalls.get()).isEqualTo(0);

            LocalHlsPackageInventory.LocalHlsTypedPackageInventory videoInventory =
                    LocalHlsPackageInventory.fromVerifiedVideoResult(
                            videoResult, VIDEO_ASSET_ID, 1, VIDEO_PKG_UUID, R2_HLS, HlsStorageDestination.PUBLIC_HLS
                    );
            ContentHash sharedVideoMasterSha = videoInventory.expectedManifest().entryManifestSha256();
            double videoDuration = videoResult.probedSource().durationSeconds();

            // Step 2: Produce independent original AUDIO_ONLY from MP4 (0 additional video encodes)
            try (LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult origAudio =
                         engine.packageAudioOnlySource(mp4Source, 6, 0, videoDuration, 2.0)) {
                assertThat(videoEncodeCalls.get()).isEqualTo(1);
                assertThat(audioEncodeCalls.get()).isEqualTo(1);

                LocalHlsPackageInventory.LocalHlsTypedPackageInventory origInv =
                        LocalHlsPackageInventory.fromVerifiedAudioResult(
                                origAudio, ORIG_AUDIO_ASSET_ID, 1, ORIG_AUDIO_PKG_UUID, R2_HLS, HlsStorageDestination.PUBLIC_HLS
                        );
                assertThat(origInv.expectedManifest().identity().destination()).isEqualTo(HlsStorageDestination.PUBLIC_HLS);
            }

            // Step 3: Produce alternative dubbed AUDIO_ONLY independently (0 video encodes)
            try (LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult dubAudio =
                         engine.packageAudioOnlySource(dubSource, 6, 0, videoDuration, 2.0)) {
                assertThat(videoEncodeCalls.get()).isEqualTo(1);
                assertThat(audioEncodeCalls.get()).isEqualTo(2);

                LocalHlsPackageInventory.LocalHlsTypedPackageInventory dubInv =
                        LocalHlsPackageInventory.fromVerifiedAudioResult(
                                dubAudio, DUB_AUDIO_ASSET_ID, 1, DUB_AUDIO_PKG_UUID, R2_HLS, HlsStorageDestination.PRIVATE_HLS
                        );
                try (HlsArtifactStreamSource streamSource = dubInv.openArtifactStreamSource()) {
                    try (InputStream in = streamSource.openArtifactStream(dubInv.expectedManifest().identity().entryManifestKey())) {
                        assertThat(new String(in.readAllBytes(), StandardCharsets.UTF_8)).contains("#EXT-X-ENDLIST");
                    }
                }
            }

            // Step 4: Failed alternative audio attempt does NOT invoke video encode, leaves shared video intact, releases scratch
            assertThatThrownBy(() -> engine.packageAudioOnlySource(brokenDub, 6, 0, videoDuration, 2.0))
                    .isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                    .hasMessageContaining("diverges from target video duration");
            assertThat(videoEncodeCalls.get()).isEqualTo(1);
            assertThat(audioEncodeCalls.get()).isEqualTo(2);

            LocalHlsPackageInventory.LocalHlsTypedPackageInventory recheckVideo =
                    LocalHlsPackageInventory.fromVerifiedVideoResult(
                            videoResult, VIDEO_ASSET_ID, 1, VIDEO_PKG_UUID, R2_HLS, HlsStorageDestination.PUBLIC_HLS
                    );
            assertThat(recheckVideo.expectedManifest().entryManifestSha256()).isEqualTo(sharedVideoMasterSha);
        }

        // After try-with-resources closure, scratchRoot contains zero leaked attempt directories
        try (Stream<Path> remaining = Files.list(scratchRoot)) {
            assertThat(remaining).isEmpty();
        }
    }

    private static final class StubMediaRunner extends BoundedSubprocessRunner {
        private final Path mp4Source;
        private final Path dubSource;
        private final AtomicInteger videoCalls;
        private final AtomicInteger audioCalls;
        private final double duration;
        private final boolean omitAudioStreamInVideo;

        private StubMediaRunner(
                Path mp4Source,
                Path dubSource,
                AtomicInteger videoCalls,
                AtomicInteger audioCalls,
                double duration,
                boolean omitAudioStreamInVideo
        ) {
            this.mp4Source = mp4Source;
            this.dubSource = dubSource;
            this.videoCalls = videoCalls;
            this.audioCalls = audioCalls;
            this.duration = duration;
            this.omitAudioStreamInVideo = omitAudioStreamInVideo;
        }

        @Override
        public ProcessResult execute(List<String> command, Path workDir, Duration timeout, int maxOutputBytes) throws IOException {
            String exe = command.get(0);
            if ("ffprobe".equals(exe)) {
                String target = command.get(command.size() - 1);
                if (target.endsWith("playlist.m3u8")) {
                    String normalized = target.replace('\\', '/');
                    if (normalized.contains("/video/")) {
                        return new ProcessResult(0, """
                                {"format":{"duration":"%s"},
                                 "streams":[{"codec_type":"video","codec_name":"h264","width":1280,"height":720,"nb_read_packets":"288"}]}
                                """.formatted(duration), 5);
                    }
                    return new ProcessResult(0, """
                            {"format":{"duration":"%s","start_time":"0.0"},
                             "streams":[{"codec_type":"audio","codec_name":"aac","profile":"LC","sample_rate":48000,"channels":2,"start_time":"0.0","nb_read_packets":"562"}]}
                            """.formatted(duration), 5);
                }
                if (target.equals(mp4Source.toAbsolutePath().toString())) {
                    String streams = omitAudioStreamInVideo
                            ? """
                              [{"codec_type":"video","codec_name":"h264","width":1280,"height":720,"pix_fmt":"yuv420p","avg_frame_rate":"24/1","r_frame_rate":"24/1"}]
                              """
                            : """
                              [{"codec_type":"video","codec_name":"h264","width":1280,"height":720,"pix_fmt":"yuv420p","avg_frame_rate":"24/1","r_frame_rate":"24/1"},
                               {"codec_type":"audio","codec_name":"aac","channels":2,"sample_rate":"48000","duration":"%s","start_time":"0.0","tags":{"language":"jpn"}}]
                              """.formatted(duration);
                    return new ProcessResult(0, """
                            {"format":{"format_name":"mov,mp4,m4a,3gp,3g2,mj2","duration":"%s"},
                             "streams":%s}
                            """.formatted(duration, streams), 5);
                }
                if (target.equals(dubSource.toAbsolutePath().toString())) {
                    return new ProcessResult(0, """
                            {"format":{"format_name":"mp3","duration":"%s","start_time":"0.0"},
                             "streams":[{"codec_type":"audio","codec_name":"mp3","channels":2,"sample_rate":"44100","bit_rate":"192000","duration":"%s","start_time":"0.0","tags":{"language":"vie"}}]}
                            """.formatted(duration, duration), 5);
                }
            }
            if ("ffmpeg".equals(exe)) {
                if (command.contains("-vn")) {
                    audioCalls.incrementAndGet();
                    writeValidAudioPackage(workDir, 0L, 288_000L);
                } else if (command.contains("-an")) {
                    videoCalls.incrementAndGet();
                    writeVideoOnlyPackage(workDir);
                } else {
                    videoCalls.incrementAndGet();
                    writeCombined720pPackage(workDir);
                }
                return new ProcessResult(0, "", 10);
            }
            throw new AssertionError("Unexpected command: " + command);
        }
    }

    private static void writeVideoOnlyPackage(Path root) throws IOException {
        Path vDir = root.resolve("video/720p");
        Files.createDirectories(vDir);
        writeInitSegment(vDir.resolve("init.mp4"));
        writeAudioSegment(vDir.resolve("seg_00000.m4s"), 0L);
        writeAudioSegment(vDir.resolve("seg_00001.m4s"), 144_000L);
        Files.writeString(vDir.resolve("playlist.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:6
                #EXT-X-MEDIA-SEQUENCE:0
                #EXT-X-PLAYLIST-TYPE:VOD
                #EXT-X-MAP:URI="init.mp4"
                #EXTINF:6.000,
                seg_00000.m4s
                #EXTINF:6.000,
                seg_00001.m4s
                #EXT-X-ENDLIST
                """, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("master.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720,CODECS="avc1.64001f"
                video/720p/playlist.m3u8
                """, StandardCharsets.UTF_8);
    }

    private static void writeCombined720pPackage(Path root) throws IOException {
        Path vDir = root.resolve("video/720p");
        Path aDir = root.resolve("audio/main");
        Files.createDirectories(vDir);
        Files.createDirectories(aDir);
        writeInitSegment(vDir.resolve("init.mp4"));
        writeAudioSegment(vDir.resolve("seg_00000.m4s"), 0L);
        writeAudioSegment(vDir.resolve("seg_00001.m4s"), 144_000L);
        Files.writeString(vDir.resolve("playlist.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:6
                #EXT-X-MEDIA-SEQUENCE:0
                #EXT-X-PLAYLIST-TYPE:VOD
                #EXT-X-MAP:URI="init.mp4"
                #EXTINF:6.000,
                seg_00000.m4s
                #EXTINF:6.000,
                seg_00001.m4s
                #EXT-X-ENDLIST
                """, StandardCharsets.UTF_8);
        writeInitSegment(aDir.resolve("init.mp4"));
        writeAudioSegment(aDir.resolve("seg_00000.m4s"), 0L);
        writeAudioSegment(aDir.resolve("seg_00001.m4s"), 288_000L);
        Files.writeString(aDir.resolve("playlist.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:6
                #EXT-X-MEDIA-SEQUENCE:0
                #EXT-X-PLAYLIST-TYPE:VOD
                #EXT-X-MAP:URI="init.mp4"
                #EXTINF:6.000,
                seg_00000.m4s
                #EXTINF:6.000,
                seg_00001.m4s
                #EXT-X-ENDLIST
                """, StandardCharsets.UTF_8);
        Files.writeString(root.resolve("master.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="audio/main",DEFAULT=YES,URI="audio/main/playlist.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=2928000,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2",AUDIO="aud"
                video/720p/playlist.m3u8
                """, StandardCharsets.UTF_8);
    }

    private static void writeValidAudioPackage(Path root, long seg0Tfdt, long seg1Tfdt) throws IOException {
        Files.createDirectories(root);
        writeInitSegment(root.resolve("init.mp4"));
        writeAudioSegment(root.resolve("seg_00000.m4s"), seg0Tfdt);
        writeAudioSegment(root.resolve("seg_00001.m4s"), seg1Tfdt);
        Files.writeString(root.resolve("playlist.m3u8"), """
                #EXTM3U
                #EXT-X-VERSION:7
                #EXT-X-TARGETDURATION:6
                #EXT-X-MEDIA-SEQUENCE:0
                #EXT-X-PLAYLIST-TYPE:VOD
                #EXT-X-MAP:URI="init.mp4"
                #EXTINF:6.000,
                seg_00000.m4s
                #EXTINF:6.000,
                seg_00001.m4s
                #EXT-X-ENDLIST
                """, StandardCharsets.UTF_8);
    }

    private static void writeInitSegment(Path target) throws IOException {
        byte[] ftyp = bmffBox("ftyp", new byte[]{'i', 's', 'o', '5', 0, 0, 0, 1});
        byte[] moov = bmffBox("moov", new byte[]{0, 0, 0, 0});
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(ftyp);
        out.write(moov);
        Files.write(target, out.toByteArray());
    }

    private static void writeAudioSegment(Path target, long decodeTime) throws IOException {
        ByteBuffer tfdtPayload = ByteBuffer.allocate(12);
        tfdtPayload.putInt(0x01000000); // version 1, flags 0
        tfdtPayload.putLong(decodeTime);
        byte[] tfdt = bmffBox("tfdt", tfdtPayload.array());
        byte[] traf = bmffBox("traf", tfdt);
        byte[] moof = bmffBox("moof", traf);
        byte[] mdat = bmffBox("mdat", new byte[]{1, 2, 3, 4});
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(moof);
        out.write(mdat);
        Files.write(target, out.toByteArray());
    }

    private static byte[] bmffBox(String type, byte[] payload) {
        ByteBuffer buf = ByteBuffer.allocate(8 + payload.length);
        buf.putInt(8 + payload.length);
        buf.put(type.getBytes(StandardCharsets.US_ASCII));
        buf.put(payload);
        return buf.array();
    }
}
