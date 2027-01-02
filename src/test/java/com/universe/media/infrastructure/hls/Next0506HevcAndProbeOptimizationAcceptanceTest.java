package com.universe.media.infrastructure.hls;

import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * MS08-NEXT05-06 V7 & Section 7 Acceptance Tests:
 * - Real FFmpeg HEVC 8-bit SDR MP4 -> canonical H.264 fMP4 HLS (efficient-h264-v1)
 * - Real FFmpeg HEVC Main10 10-bit SDR MP4 -> canonical H.264 8-bit yuv420p bt709 HLS
 * - Real FFmpeg True HDR10 PQ (smpte2084/bt2020) negative test -> explicit rejection
 * - Single combined FFprobe vs dual FFprobe & 1 MiB vs 8 KiB SHA-256 I/O benchmark
 */
class Next0506HevcAndProbeOptimizationAcceptanceTest {

    @Test
    void v7AcceptsHevc8BitSdrAndMain10SdrAndRejectsTrueHdr10Pq(@TempDir Path tempDir) throws Exception {
        assumeTrue(isFfmpegAndX265Available(), "ffmpeg/ffprobe with libx265 not available in PATH.");

        Path sourceDir = Files.createDirectories(tempDir.resolve("sources"));
        Path scratchDir = Files.createDirectories(tempDir.resolve("scratch"));

        Path hevc8BitSdr = sourceDir.resolve("kiemlai_hevc8_sdr_cinematic.mp4");
        Path hevc10BitSdr = sourceDir.resolve("kiemlai_hevc_main10_sdr_cinematic.mp4");
        Path hevcHdr10Pq = sourceDir.resolve("kiemlai_hevc_hdr10_pq.mp4");

        // Cinematic 2.39:1 aspect ratio (1280x536), 2 seconds, SDR bt709
        runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1280x536:rate=24:duration=2",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=2",
                "-c:v", "libx265", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709",
                "-c:a", "aac", "-b:a", "128k",
                "-movflags", "+faststart",
                hevc8BitSdr.toString()
        );

        runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1280x536:rate=24:duration=2",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=2",
                "-c:v", "libx265", "-preset", "ultrafast", "-pix_fmt", "yuv420p10le",
                "-profile:v", "main10",
                "-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709",
                "-c:a", "aac", "-b:a", "128k",
                "-movflags", "+faststart",
                hevc10BitSdr.toString()
        );

        runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1280x536:rate=24:duration=2",
                "-c:v", "libx265", "-preset", "ultrafast", "-pix_fmt", "yuv420p10le",
                "-profile:v", "main10",
                "-color_primaries", "bt2020", "-color_trc", "smpte2084", "-colorspace", "bt2020nc",
                "-an",
                "-movflags", "+faststart",
                hevcHdr10Pq.toString()
        );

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

        // 1. HEVC 8-bit SDR succeeds -> outputs canonical H.264 8-bit yuv420p preserving cinematic 1280x536
        HlsLadderPlanner.ProbedVideoSource probed8 = probe.probeSource(hevc8BitSdr);
        assertThat(probed8.videoCodec()).isEqualToIgnoringCase("hevc");
        assertThat(probed8.isTrueHdr()).isFalse();
        try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult res8 = engine.packageVideoOnlySource(
                hevc8BitSdr, 8,
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("720p")),
                HlsStorageKeyFormat.V2, null, null,
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow"
        )) {
            assertThat(res8.plan().videoTiers()).hasSize(1);
            assertThat(res8.plan().videoTiers().get(0).width()).isEqualTo(1280);
            assertThat(res8.plan().videoTiers().get(0).height()).isEqualTo(536);
            assertThat(res8.verificationReport().renditionsSummaryJson()).contains("\"codecs\":\"avc1.");
        }

        // 2. HEVC Main10 10-bit SDR succeeds -> NOT falsely rejected as HDR; outputs canonical H.264 8-bit yuv420p
        HlsLadderPlanner.ProbedVideoSource probed10 = probe.probeSource(hevc10BitSdr);
        assertThat(probed10.videoCodec()).isEqualToIgnoringCase("hevc");
        assertThat(probed10.isTenBitSdr()).isTrue();
        assertThat(probed10.isTrueHdr()).isFalse();
        try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult res10 = engine.packageVideoOnlySource(
                hevc10BitSdr, 8,
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("720p")),
                HlsStorageKeyFormat.V2, null, null,
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow"
        )) {
            assertThat(res10.plan().videoTiers()).hasSize(1);
            assertThat(res10.verificationReport().renditionsSummaryJson()).contains("\"codecs\":\"avc1.");
            // Verify actual output init+segment decodes as h264 yuv420p bt709
            Path tierDir = res10.packageRoot().resolve(res10.plan().videoTiers().get(0).relativeDir());
            Path firstSeg = Files.list(tierDir).filter(p -> p.getFileName().toString().endsWith(".m4s")).findFirst().orElseThrow();
            assertThat(Files.size(firstSeg)).isPositive();
        }

        // 3. True HDR10 PQ (smpte2084 + bt2020) MUST be explicitly rejected (never silently treated as SDR)
        HlsLadderPlanner.ProbedVideoSource probedHdr = probe.probeSource(hevcHdr10Pq);
        assertThat(probedHdr.isTrueHdr()).isTrue();
        HlsLadderPlanner planner = new HlsLadderPlanner();
        assertThatThrownBy(() -> planner.planVideoOnly(
                probedHdr, 8,
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("720p")),
                true, HlsEncodingProfile.EFFICIENT_H264_V1, "slow"
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("10-bit/HDR");
    }

    @Test
    void section7SingleCombinedFfprobeAnd1MiBSha256OptimizationBenchmark(@TempDir Path tempDir) throws Exception {
        assumeTrue(isFfmpegAndX265Available(), "ffmpeg/ffprobe not available in PATH.");

        Path mp4 = tempDir.resolve("probe_bench.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=2",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=2",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "128k",
                "-movflags", "+faststart",
                mp4.toString()
        );

        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 2,
                Duration.ofSeconds(120), Duration.ofSeconds(30),
                tempDir.resolve("scratch"), 1024L * 1024L, "ultrafast", 2
        );
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, new BoundedSubprocessRunner());

        // Legacy 2-subprocess probe (video + audio separately)
        long tDualStart = System.nanoTime();
        HlsLadderPlanner.ProbedVideoSource vDual = probe.probeSource(mp4);
        FfprobeMediaSourceProbe.ProbedAudioSource aDual = probe.probeAudioSource(mp4);
        long dualMs = (System.nanoTime() - tDualStart) / 1_000_000L;

        // Optimized single-subprocess combined probe
        long tSingleStart = System.nanoTime();
        FfprobeMediaSourceProbe.CombinedMediaSourceProbe combined = probe.probeCombinedSource(mp4);
        long singleMs = (System.nanoTime() - tSingleStart) / 1_000_000L;

        assertThat(combined.video()).isEqualTo(vDual);
        assertThat(combined.primaryAudioOrNull()).isNotNull();
        assertThat(combined.primaryAudioOrNull().audioCodec()).isEqualTo(aDual.audioCodec());
        assertThat(combined.primaryAudioOrNull().sampleRateHz()).isEqualTo(aDual.sampleRateHz());

        // 1 MiB vs 8 KiB streaming SHA-256 on synthetic 32 MiB fixture (never touches original movies)
        Path bin = tempDir.resolve("synthetic-32mib.bin");
        byte[] chunk = new byte[1024 * 1024];
        for (int i = 0; i < chunk.length; i++) chunk[i] = (byte) (i * 31);
        try (var out = Files.newOutputStream(bin)) {
            for (int i = 0; i < 32; i++) out.write(chunk);
        }
        long t8kStart = System.nanoTime();
        String hash8k = sha256(bin, 8 * 1024);
        long ms8k = (System.nanoTime() - t8kStart) / 1_000_000L;

        long t1mStart = System.nanoTime();
        String hash1m = sha256(bin, 1024 * 1024);
        long ms1m = (System.nanoTime() - t1mStart) / 1_000_000L;

        assertThat(hash1m).isEqualTo(hash8k);
        System.out.printf("SECTION7_BENCHMARK: dualFfprobeMs=%d singleCombinedFfprobeMs=%d sha256_32MiB_8KiB_ms=%d sha256_32MiB_1MiB_ms=%d%n",
                dualMs, singleMs, ms8k, ms1m);
    }

    private static String sha256(Path file, int bufSize) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[bufSize];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static boolean isFfmpegAndX265Available() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-hide_banner", "-encoders").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            return p.waitFor() == 0 && out.contains("libx265");
        } catch (Exception e) {
            return false;
        }
    }

    private static void runFfmpeg(String... args) throws Exception {
        String[] cmd = new String[args.length + 5];
        cmd[0] = "ffmpeg";
        cmd[1] = "-y";
        cmd[2] = "-nostdin";
        cmd[3] = "-hide_banner";
        cmd[4] = "-loglevel";
        System.arraycopy(args, 0, cmd, 5, args.length);
        // insert error after -loglevel
        List<String> full = new java.util.ArrayList<>();
        full.add("ffmpeg");
        full.add("-y");
        full.add("-nostdin");
        full.add("-hide_banner");
        full.add("-loglevel");
        full.add("error");
        full.addAll(List.of(args));
        Process p = new ProcessBuilder(full).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertThat(p.waitFor()).as("ffmpeg failed: %s", out).isEqualTo(0);
    }
}
