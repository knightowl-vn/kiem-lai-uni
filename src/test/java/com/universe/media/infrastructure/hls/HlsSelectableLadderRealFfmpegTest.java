package com.universe.media.infrastructure.hls;

import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Mandatory real-FFmpeg / real-FFprobe selectable rendition ladder acceptance matrix
 * covering Q-01 through Q-07, cinematic 3840x1608 aspect-ratio preservation, zero upscaling,
 * legacy null auto-ladder compatibility, and fail-closed rejection of unsupported selections (CP06-B1).
 */
@DisplayName("MS08 CP06-B1 — Selectable Ladder & Real FFmpeg Encoding Matrix (Q-01..Q-07)")
class HlsSelectableLadderRealFfmpegTest {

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

    private static void requireOrAssumeFfmpegAvailable() {
        boolean required = Boolean.parseBoolean(System.getProperty("screen.ffmpeg.ci.required", "false"))
                || "true".equalsIgnoreCase(System.getenv("CI_REQUIRE_FFMPEG"));
        boolean available = isFfmpegAndFfprobeAvailable();
        if (required && !available) {
            throw new AssertionError("Real FFmpeg/FFprobe is required (-Dscreen.ffmpeg.ci.required=true) but unavailable.");
        }
        Assumptions.assumeTrue(available, "FFmpeg/FFprobe not available in local environment.");
    }

    @Test
    @DisplayName("Planner enforces cinematic 3840x1608 dimensions, zero upscaling, null auto-ladder, and rejects unsupported tiers")
    void plannerEnforcesSelectableTiersAndRejectsUnsupportedSelections() {
        HlsLadderPlanner planner = new HlsLadderPlanner();

        HlsLadderPlanner.ProbedVideoSource cinematic4k = new HlsLadderPlanner.ProbedVideoSource(
                3840, 1608, 0, "1:1", "160:67", 3840, 1608, "24/1", "24/1", 24.0, 120.0,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709", true, 1, "aac", 2, 48000, "zh"
        );
        HlsLadderPlanner.ProbedVideoSource source1080p = new HlsLadderPlanner.ProbedVideoSource(
                1920, 1080, 0, "1:1", "16:9", 1920, 1080, "24/1", "24/1", 24.0, 120.0,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709", true, 1, "aac", 2, 48000, "zh"
        );
        HlsLadderPlanner.ProbedVideoSource source720p = new HlsLadderPlanner.ProbedVideoSource(
                1280, 720, 0, "1:1", "16:9", 1280, 720, "24/1", "24/1", 24.0, 120.0,
                "h264", "yuv420p", 8, "bt709", "bt709", "bt709", true, 1, "aac", 2, 48000, "zh"
        );

        // Null preserves legacy auto-ladder
        var auto4k = planner.planVideoOnly(
                cinematic4k, 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT, null
        );
        assertThat(auto4k.videoTiers()).extracting(HlsLadderPlanner.VideoTierSpec::label)
                .containsExactly("720p", "1080p", "2160p");
        assertThat(auto4k.videoTiers()).extracting(t -> t.width() + "x" + t.height())
                .containsExactly("1280x536", "1920x804", "3840x1608");

        // Explicit single tier 2160p on cinematic 4K
        var only4k = planner.planVideoOnly(
                cinematic4k, 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromCanonicalCsvOrNull("2160p")
        );
        assertThat(only4k.videoTiers()).hasSize(1);
        assertThat(only4k.videoTiers().get(0).label()).isEqualTo("2160p");
        assertThat(only4k.videoTiers().get(0).width()).isEqualTo(3840);
        assertThat(only4k.videoTiers().get(0).height()).isEqualTo(1608);

        // Unsupported 2160p on 1080p source -> rejected naming supported tiers
        assertThatThrownBy(() -> planner.planVideoOnly(
                source1080p, 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromCanonicalCsvOrNull("2160p,1080p")
        )).isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                .hasMessageContaining("2160p")
                .hasMessageContaining("1080p")
                .hasMessageContaining("720p");

        // Unsupported 1080p on 720p source -> rejected naming supported tier 720p
        assertThatThrownBy(() -> planner.planVideoOnly(
                source720p, 6, HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P, HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromCanonicalCsvOrNull("1080p")
        )).isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                .hasMessageContaining("1080p")
                .hasMessageContaining("720p");
    }

    @Test
    @DisplayName("Real FFmpeg executes all 7 combinations Q-01..Q-07 on 3840x1608 cinematic 4K source and passes verifier + inventory")
    void realFfmpegExecutesAllSevenSelectableRenditionCombinations(@TempDir Path tempRoot) throws Exception {
        requireOrAssumeFfmpegAvailable();

        Path sourceDir = tempRoot.resolve("sources");
        Path scratchDir = tempRoot.resolve("scratch");
        Files.createDirectories(sourceDir);
        Files.createDirectories(scratchDir);

        BoundedSubprocessRunner runner = new BoundedSubprocessRunner();
        Path cinematic4kMp4 = sourceDir.resolve("cinematic_4k_3840x1608.mp4");
        // Generate synthetic 2-second 3840x1608 H.264 8-bit yuv420p MP4 with AAC audio
        var genRes = runner.execute(List.of(
                "ffmpeg", "-y", "-hide_banner", "-v", "warning", "-nostdin",
                "-f", "lavfi", "-i", "color=c=navy:s=3840x1608:r=24:d=2",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=2",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-ac", "2", "-ar", "48000",
                cinematic4kMp4.toAbsolutePath().toString()
        ), sourceDir, Duration.ofSeconds(60), 64 * 1024);
        assertThat(genRes.exitCode()).as("Synthetic 4K generation failed: %s", genRes.output()).isZero();

        HlsPackagingProperties props = new HlsPackagingProperties(
                true, "ffmpeg", "ffprobe", 1, 4,
                Duration.ofMinutes(5), Duration.ofSeconds(30),
                scratchDir, 0L, "ultrafast", 2
        );
        FfprobeMediaSourceProbe probe = new FfprobeMediaSourceProbe(props, runner);
        FfmpegHlsPackager packager = new FfmpegHlsPackager(props, runner);
        LocalHlsPackageVerifier verifier = new LocalHlsPackageVerifier(probe);
        LocalFfmpegHlsPackagingEngine engine = new LocalFfmpegHlsPackagingEngine(
                props, new HlsFfmpegExecutionGate(1), probe, packager, verifier
        );

        record MatrixCase(String code, String csv, List<String> expectedTiers, List<String> expectedResolutions) {}
        List<MatrixCase> matrix = List.of(
                new MatrixCase("Q-01", "2160p", List.of("2160p"), List.of("3840x1608")),
                new MatrixCase("Q-02", "1080p", List.of("1080p"), List.of("1920x804")),
                new MatrixCase("Q-03", "720p", List.of("720p"), List.of("1280x536")),
                new MatrixCase("Q-04", "2160p,1080p", List.of("1080p", "2160p"), List.of("1920x804", "3840x1608")),
                new MatrixCase("Q-05", "2160p,720p", List.of("720p", "2160p"), List.of("1280x536", "3840x1608")),
                new MatrixCase("Q-06", "1080p,720p", List.of("720p", "1080p"), List.of("1280x536", "1920x804")),
                new MatrixCase("Q-07", "2160p,1080p,720p", List.of("720p", "1080p", "2160p"), List.of("1280x536", "1920x804", "3840x1608"))
        );

        for (MatrixCase tc : matrix) {
            HlsRequestedRenditions req = HlsRequestedRenditions.fromCanonicalCsvOrNull(tc.csv());
            try (LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult res =
                         engine.packageVideoOnlySource(cinematic4kMp4, 2,
                                 HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                                 HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                                 req)) {
                assertThat(res.plan().videoTiers())
                        .as("%s tiers", tc.code())
                        .extracting(HlsLadderPlanner.VideoTierSpec::label)
                        .containsExactlyElementsOf(tc.expectedTiers());
                assertThat(res.plan().videoTiers())
                        .as("%s resolutions", tc.code())
                        .extracting(t -> t.width() + "x" + t.height())
                        .containsExactlyElementsOf(tc.expectedResolutions());
                assertThat(res.ffmpegCommand()).contains("-nostdin");

                // Single-tier case must NOT invoke split=1
                if (tc.expectedTiers().size() == 1) {
                    assertThat(res.ffmpegCommand().stream().noneMatch(a -> a.contains("split="))).isTrue();
                }

                // Verify exact master.m3u8 variant count & VOD playlists
                String master = Files.readString(res.packageRoot().resolve("master.m3u8"), StandardCharsets.UTF_8);
                long variantCount = master.lines().filter(l -> l.startsWith("#EXT-X-STREAM-INF:")).count();
                assertThat(variantCount).as("%s master.m3u8 variant count", tc.code()).isEqualTo(tc.expectedTiers().size());
                for (String tier : tc.expectedTiers()) {
                    Path tierDir = res.packageRoot().resolve("video/" + tier);
                    Path playlistPath = tierDir.resolve("playlist.m3u8");
                    assertThat(Files.isRegularFile(playlistPath)).isTrue();
                    String playlist = Files.readString(playlistPath, StandardCharsets.UTF_8);
                    assertThat(playlist).contains("#EXT-X-ENDLIST");
                    assertThat(playlist).contains("#EXT-X-MAP:URI=\"");
                    try (var files = Files.list(tierDir)) {
                        List<String> names = files.map(p -> p.getFileName().toString()).toList();
                        assertThat(names).anyMatch(n -> n.startsWith("init") && n.endsWith(".mp4"));
                        assertThat(names).anyMatch(n -> n.startsWith("seg_") && n.endsWith(".m4s"));
                    }
                }

                // Verify LocalHlsPackageInventory builds valid typed manifest (>= 4 objects, V106 compatible!)
                var inv = LocalHlsPackageInventory.fromVerifiedVideoResult(
                        res, UUID.randomUUID(), 1, UUID.randomUUID(),
                        StorageProviderId.of("r2-hls"), HlsStorageDestination.PUBLIC_HLS
                );
                assertThat(inv.expectedManifest().objectCount()).isGreaterThanOrEqualTo(4);
                assertThat(req.matchesActualRenditionIds(
                        res.verificationReport().videoSegmentCountsByTier().keySet()
                )).isTrue();
            }
        }
    }
}
