package com.universe.media.infrastructure.hls;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Tag("local-ffmpeg")
@EnabledIf("isFfmpegAndFfprobeAvailable")
@DisplayName("MS-08 HLS-TRACK-CONTRACT01: Real Local FFmpeg/FFprobe Synthetic Interop Verification")
class HlsRealFfmpegInteropTest {

    private static final StorageProviderId R2_HLS = StorageProviderId.of("r2-hls");

    static boolean isFfmpegAndFfprobeAvailable() {
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        Path cwd = Path.of(".").toAbsolutePath().normalize();
        try {
            var ff = runner.execute(List.of("ffmpeg", "-version"), cwd, Duration.ofSeconds(5), 4096);
            var fp = runner.execute(List.of("ffprobe", "-version"), cwd, Duration.ofSeconds(5), 4096);
            return ff.exitCode() == 0 && fp.exitCode() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    @Test
    @DisplayName("Real FFmpeg/FFprobe produces decodable VIDEO_ONLY + AUDIO_ONLY streams, selects multi-audio streams, and rejects offsets/mismatches")
    void shouldVerifyRealSyntheticFfmpegVideoOnlyAndAudioOnlyInterop(@TempDir Path tempDir) throws Exception {
        Path mediaDir = Files.createDirectories(tempDir.resolve("media"));
        Path scratchDir = tempDir.resolve("scratch");
        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        Duration genTimeout = Duration.ofSeconds(30);

        Path syntheticMp4 = mediaDir.resolve("synth-av.mp4");
        Path multiAudioMp4 = mediaDir.resolve("synth-multi-audio.mp4");
        Path videoOnlyMp4 = mediaDir.resolve("synth-silent.mp4");
        Path dubWav = mediaDir.resolve("synth-dub.wav");
        Path mismatchedMp3 = mediaDir.resolve("synth-18s.mp3");
        Path offsetAudioMov = mediaDir.resolve("synth-offset-3s.mov");

        // 1. Generate tiny 6s 1280x720 H.264/AAC MP4 + 6s WAV + 18s MP3 + +3.0s offset MOV + multi-audio MP4 + silent MP4
        runChecked(runner, mediaDir, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=6",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=6",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-ac", "2", "-ar", "48000", "-shortest",
                syntheticMp4.toString()
        ));
        runChecked(runner, mediaDir, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=24:duration=6",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=6",
                "-f", "lavfi", "-i", "sine=frequency=880:sample_rate=48000:duration=6",
                "-map", "0:v:0", "-map", "1:a:0", "-map", "2:a:0",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-ac", "2", "-ar", "48000",
                multiAudioMp4.toString()
        ));
        runChecked(runner, mediaDir, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=24:duration=6",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                videoOnlyMp4.toString()
        ));
        runChecked(runner, mediaDir, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=44100:duration=6",
                "-ac", "2", dubWav.toString()
        ));
        runChecked(runner, mediaDir, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "sine=frequency=520:sample_rate=48000:duration=18",
                "-ac", "2", "-c:a", "aac", mismatchedMp3.toString().replace(".mp3", ".m4a")
        ));
        Path mismatchedM4a = mediaDir.resolve("synth-18s.m4a");
        // MOV supports explicit positive start_time offset cleanly via -output_ts_offset
        runChecked(runner, mediaDir, genTimeout, List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "error",
                "-f", "lavfi", "-i", "sine=frequency=330:sample_rate=48000:duration=6",
                "-ac", "2", "-c:a", "pcm_s16le", "-output_ts_offset", "3.0",
                offsetAudioMov.toString()
        ));

        HlsPackagingProperties props = HlsPackagingProperties.localDefaults(scratchDir);
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(props, runner);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                props, new HlsFfmpegExecutionGate(props), probe, packager, verifier
        );

        UUID videoAssetId = UUID.randomUUID();
        UUID videoPkgId = UUID.randomUUID();
        UUID origAudioAssetId = UUID.randomUUID();
        UUID origAudioPkgId = UUID.randomUUID();
        UUID dubAudioAssetId = UUID.randomUUID();
        UUID dubAudioPkgId = UUID.randomUUID();

        // A. Shared VIDEO_ONLY ladder from audio-bearing MP4 has zero audio stream
        final double refVideoDuration;
        try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult videoResult = engine.packageVideoOnlySource(syntheticMp4)) {
            assertThat(videoResult.plan().packageMode()).isEqualTo(HlsPackageMode.VIDEO_ONLY);
            assertThat(videoResult.plan().includeAudio()).isFalse();
            assertThat(Files.exists(videoResult.packageRoot().resolve("audio"))).isFalse();
            refVideoDuration = videoResult.probedSource().durationSeconds();

            // Verify actual playlist probes purely video/h264 (1 stream, no audio)
            Path videoPl = videoResult.packageRoot().resolve("video/720p/playlist.m3u8");
            FfprobeMediaSourceProbe.HlsPlaylistProbe videoPlProbe = probe.probeHlsMediaPlaylist(videoPl);
            assertThat(videoPlProbe.streamCount()).isEqualTo(1);
            assertThat(videoPlProbe.codecType()).isEqualTo("video");
            assertThat(videoPlProbe.codecName()).isEqualTo("h264");

            // Decode segments via real ffmpeg null muxer to prove playable fMP4 video
            runChecked(runner, videoResult.packageRoot(), genTimeout, List.of(
                    "ffmpeg", "-y", "-hide_banner", "-v", "error", "-allowed_extensions", "ALL",
                    "-i", videoPl.toString(), "-f", "null", "-"
            ));

            var videoInv = LocalHlsPackageInventory.fromVerifiedVideoResult(
                    videoResult, videoAssetId, 1, videoPkgId, R2_HLS, HlsStorageDestination.PUBLIC_HLS
            );
            assertThat(videoInv.expectedManifest().identity().basePrefix().value())
                    .startsWith(HlsPackageKeyValidator.VIDEO_PREFIX_ROOT);
        }

        // B. Original AUDIO_ONLY extracted from syntheticMp4 produces decodable 48kHz AAC-LC stereo with monotonic tfdt
        try (LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult origAudio =
                     engine.packageAudioOnlySource(syntheticMp4, 6, 0, refVideoDuration, 2.0)) {
            assertThat(origAudio.verificationReport().bmffTfdtVerified()).isTrue();
            assertThat(origAudio.verificationReport().codecName()).isEqualTo("aac");
            assertThat(origAudio.verificationReport().sampleRateHz()).isEqualTo(48_000);
            assertThat(origAudio.verificationReport().channels()).isEqualTo(2);
            assertThat(origAudio.verificationReport().probedStartTimeSeconds()).isBetween(-0.05, 0.25);

            Path audioPl = origAudio.packageRoot().resolve("playlist.m3u8");
            runChecked(runner, origAudio.packageRoot(), genTimeout, List.of(
                    "ffmpeg", "-y", "-hide_banner", "-v", "error", "-allowed_extensions", "ALL",
                    "-i", audioPl.toString(), "-f", "null", "-"
            ));

            var origInv = LocalHlsPackageInventory.fromVerifiedAudioResult(
                    origAudio, origAudioAssetId, 1, origAudioPkgId, R2_HLS, HlsStorageDestination.PUBLIC_HLS
            );
            assertThat(origInv.expectedManifest().stage3MasterManifest()).isEmpty();
        }

        // C. Independent alternative audio WAV (44.1kHz -> resampled cleanly to 48kHz AAC-LC) + zero video output
        try (LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult dubAudio =
                     engine.packageAudioOnlySource(dubWav, 6, 0, refVideoDuration, 2.0)) {
            assertThat(dubAudio.verificationReport().sampleRateHz()).isEqualTo(48_000);
            assertThat(dubAudio.verificationReport().bmffTfdtVerified()).isTrue();
            var dubInv = LocalHlsPackageInventory.fromVerifiedAudioResult(
                    dubAudio, dubAudioAssetId, 1, dubAudioPkgId, R2_HLS, HlsStorageDestination.PRIVATE_HLS
            );
            assertThat(dubInv.expectedManifest().identity().destination()).isEqualTo(HlsStorageDestination.PRIVATE_HLS);
        }

        // D. Multi-audio-stream MP4 selects type-relative audio stream index 1 cleanly (0:a:1)
        try (LocalFfmpegHlsPackagingEngine.LocalHlsAudioPackagingResult altTrack =
                     engine.packageAudioOnlySource(multiAudioMp4, 6, 1, refVideoDuration, 2.0)) {
            assertThat(altTrack.probedSource().audioStreamCount()).isEqualTo(2);
            assertThat(altTrack.probedSource().selectedAudioStreamIndex()).isEqualTo(1);
            assertThat(altTrack.ffmpegCommand()).contains("-map", "0:a:1");
        }

        // E. Negative checks with real ffprobe: mismatched 18s duration, +3.0s leading offset, missing audio, missing video
        assertThatThrownBy(() -> engine.packageAudioOnlySource(mismatchedM4a, 6, 0, refVideoDuration, 2.0))
                .isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                .hasMessageContaining("diverges from target video duration");

        assertThatThrownBy(() -> engine.packageAudioOnlySource(offsetAudioMov, 6, 0, refVideoDuration, 2.0))
                .isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                .hasMessageContaining("exceeds allowed alignment window");

        assertThatThrownBy(() -> probe.probeAudioSource(videoOnlyMp4))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("no decodable audio stream");

        assertThatThrownBy(() -> probe.probeSource(dubWav))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("no decodable video stream");
    }

    private static void runChecked(
            BoundedSubprocessRunner runner,
            Path workDir,
            Duration timeout,
            List<String> cmd
    ) throws Exception {
        var res = runner.execute(cmd, workDir, timeout, 64 * 1024);
        if (res.exitCode() != 0) {
            throw new AssertionError("Command failed (exit=" + res.exitCode() + "): " + cmd + " -> " + res.output());
        }
    }
}
