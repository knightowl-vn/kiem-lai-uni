package com.universe.media.infrastructure.hls;

import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsRequestedRenditions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * TDD verification suite for MS08-VIDEO-OPTIMIZATION03:
 * - Named H.264 encoding profile registry (compat-h264-v1 & efficient-h264-v1)
 * - Standards-based ITU-T H.264 Annex A Level & DPB conformance validation
 * - Dynamic FPS/GOP calculation, all 7 rendition combinations, no-upscale & aspect preservation
 * - Per-stream FFmpeg command generation and bounded rendition-aware encode timeouts
 */
@Timeout(value = 15, unit = TimeUnit.SECONDS)
class HlsEncodingProfileAndLevelConformanceTest {

    private final HlsLadderPlanner planner = new HlsLadderPlanner();

    private static HlsLadderPlanner.ProbedVideoSource probedSource(
            int width,
            int height,
            String avgFpsRaw,
            String rFpsRaw,
            double effectiveFps,
            boolean hasAudio
    ) {
        return new HlsLadderPlanner.ProbedVideoSource(
                width,
                height,
                0,
                "1:1",
                "",
                width,
                height,
                avgFpsRaw,
                rFpsRaw,
                effectiveFps,
                60.0,
                "h264",
                "yuv420p",
                8,
                "bt709",
                "bt709",
                "bt709",
                hasAudio,
                hasAudio ? 1 : 0,
                hasAudio ? "aac" : null,
                hasAudio ? 2 : 0,
                hasAudio ? 48_000 : 0,
                hasAudio ? "und" : null
        );
    }

    @Test
    @DisplayName("A/B/D: Closed profile registry resolves valid IDs, preserves legacy defaults, and fails closed on unknown IDs")
    void shouldResolveNamedProfilesAndFailClosedOnUnknown(@TempDir Path tempDir) {
        assertThat(HlsEncodingProfile.parseRequired("compat-h264-v1")).isEqualTo(HlsEncodingProfile.COMPAT_H264_V1);
        assertThat(HlsEncodingProfile.parseRequired("efficient-h264-v1")).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(HlsEncodingProfile.fromIdOrNull(null)).isNull();
        assertThat(HlsEncodingProfile.effectiveOrLegacyDefault(null)).isEqualTo(HlsEncodingProfile.COMPAT_H264_V1);

        assertThatThrownBy(() -> HlsEncodingProfile.parseRequired(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsEncodingProfile.parseRequired("   "))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsEncodingProfile.parseRequired("av1-4k-v1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported HLS encoding profile");
        assertThatThrownBy(() -> HlsEncodingProfile.parseRequired("EFFICIENT-H264-V1"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HlsEncodingProfile.fromIdOrNull("unknown-profile"))
                .isInstanceOf(IllegalArgumentException.class);

        // Existing defaults remain compat-h264-v1, 6s, veryfast, 60m
        HlsPackagingProperties defaults = HlsPackagingProperties.localDefaults(tempDir);
        assertThat(defaults.defaultEncodingProfile()).isEqualTo(HlsEncodingProfile.COMPAT_H264_V1);
        assertThat(defaults.defaultSegmentDurationSeconds()).isEqualTo(6);
        assertThat(defaults.x264Preset()).isEqualTo("veryfast");
        assertThat(defaults.encodeTimeout()).isEqualTo(Duration.ofMinutes(60));
    }

    @Test
    @DisplayName("C/E/G: efficient-h264-v1 applies exact accepted tier specs and supports all 7 rendition combinations on 3840x1608@25")
    void shouldPlanExactEfficientTiersAcrossAllSevenRenditionCombinations() {
        HlsLadderPlanner.ProbedVideoSource kiemLai4k = probedSource(3840, 1608, "25/1", "25/1", 25.0, true);

        List<List<String>> all7 = List.of(
                List.of("2160p"),
                List.of("1080p"),
                List.of("720p"),
                List.of("2160p", "1080p"),
                List.of("2160p", "720p"),
                List.of("1080p", "720p"),
                List.of("2160p", "1080p", "720p")
        );

        for (List<String> combo : all7) {
            HlsRequestedRenditions req = HlsRequestedRenditions.fromRequestOrNull(combo);
            HlsLadderPlanner.HlsPackagingPlan plan = planner.planVideoOnly(
                    kiemLai4k,
                    HlsEncodingProfile.EFFICIENT_H264_V1.effectiveSegmentDurationSeconds(6),
                    HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                    HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                    req,
                    false,
                    HlsEncodingProfile.EFFICIENT_H264_V1
            );

            assertThat(plan.encodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
            assertThat(plan.segmentDurationSeconds()).isEqualTo(8);
            assertThat(plan.gopSizeFrames()).isEqualTo(200); // 25fps * 8s
            assertThat(plan.videoTiers())
                    .extracting(HlsLadderPlanner.VideoTierSpec::label)
                    .containsExactlyInAnyOrderElementsOf(combo);
        }

        // Verify exact per-tier parameters on full 3-tier plan
        HlsLadderPlanner.HlsPackagingPlan fullPlan = planner.planVideoOnly(
                kiemLai4k,
                8,
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("2160p", "1080p", "720p")),
                false,
                HlsEncodingProfile.EFFICIENT_H264_V1
        );

        HlsLadderPlanner.VideoTierSpec t720 = fullPlan.videoTiers().get(0);
        assertThat(t720.label()).isEqualTo("720p");
        assertThat(t720.width()).isEqualTo(1280);
        assertThat(t720.height()).isEqualTo(536);
        assertThat(t720.crf()).isEqualTo(25);
        assertThat(t720.maxrateKbps()).isEqualTo(1800);
        assertThat(t720.bufsizeKbps()).isEqualTo(3600);
        assertThat(t720.h264Level()).isEqualTo("3.1");
        assertThat(t720.maxRefFrames()).isEqualTo(4);
        assertThat(t720.expectedCodecString()).isEqualTo("avc1.64001f");

        HlsLadderPlanner.VideoTierSpec t1080 = fullPlan.videoTiers().get(1);
        assertThat(t1080.label()).isEqualTo("1080p");
        assertThat(t1080.width()).isEqualTo(1920);
        assertThat(t1080.height()).isEqualTo(804);
        assertThat(t1080.crf()).isEqualTo(24);
        assertThat(t1080.maxrateKbps()).isEqualTo(3500);
        assertThat(t1080.bufsizeKbps()).isEqualTo(7000);
        assertThat(t1080.h264Level()).isEqualTo("4.0");
        assertThat(t1080.maxRefFrames()).isEqualTo(4);
        assertThat(t1080.expectedCodecString()).isEqualTo("avc1.640028");

        HlsLadderPlanner.VideoTierSpec t2160 = fullPlan.videoTiers().get(2);
        assertThat(t2160.label()).isEqualTo("2160p");
        assertThat(t2160.width()).isEqualTo(3840);
        assertThat(t2160.height()).isEqualTo(1608);
        assertThat(t2160.crf()).isEqualTo(25);
        assertThat(t2160.maxrateKbps()).isEqualTo(8500);
        assertThat(t2160.bufsizeKbps()).isEqualTo(17000);
        assertThat(t2160.h264Level()).isEqualTo("5.1");
        assertThat(t2160.maxRefFrames()).isEqualTo(4);
        assertThat(t2160.expectedCodecString()).isEqualTo("avc1.640033");
    }

    @Test
    @DisplayName("F: No-upscale regression preserved under efficient-h264-v1")
    void shouldRejectUpscalingUnderEfficientProfile() {
        HlsLadderPlanner.ProbedVideoSource src1080 = probedSource(1920, 804, "25/1", "25/1", 25.0, false);
        assertThatThrownBy(() -> planner.planVideoOnly(
                src1080,
                8,
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("2160p")),
                false,
                HlsEncodingProfile.EFFICIENT_H264_V1
        )).isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                .hasMessageContaining("no upscaling");
    }

    @ParameterizedTest
    @CsvSource({
            "3840, 1608, 25/1,       25.0,   8500, 17000, 5.1, 4, 5.1, 4, avc1.640033",
            "3840, 2160, 30/1,       30.0,   8500, 17000, 5.1, 4, 5.1, 4, avc1.640033",
            "3840, 2160, 50/1,       50.0,   8500, 17000, 5.1, 4, 5.2, 4, avc1.640034",
            "3840, 2160, 60/1,       60.0,   8500, 17000, 5.1, 4, 5.2, 4, avc1.640034",
            "3840, 2160, 60000/1001, 59.94,  8500, 17000, 5.1, 4, 5.2, 4, avc1.640034",
            "1920, 804,  25/1,       25.0,   3500, 7000,  4.0, 4, 4.0, 4, avc1.640028",
            "1920, 1080, 30/1,       30.0,   3500, 7000,  4.0, 4, 4.0, 4, avc1.640028",
            "1920, 1080, 30000/1001, 29.97,  3500, 7000,  4.0, 4, 4.0, 4, avc1.640028",
            "1920, 1080, 60/1,       60.0,   3500, 7000,  4.0, 4, 4.2, 4, avc1.64002a",
            "1280, 536,  25/1,       25.0,   1800, 3600,  3.1, 4, 3.1, 4, avc1.64001f",
            "1280, 720,  30/1,       30.0,   1800, 3600,  3.1, 4, 3.1, 4, avc1.64001f",
            "1280, 720,  24000/1001, 23.976, 1800, 3600,  3.1, 4, 3.1, 4, avc1.64001f",
            "1280, 720,  60/1,       60.0,   1800, 3600,  3.1, 4, 3.2, 4, avc1.640020",
            "1080, 1920, 30/1,       30.0,   3500, 7000,  4.0, 4, 4.0, 4, avc1.640028"
    })
    @DisplayName("H: Standards-based ITU-T H.264 Annex A level & DPB validation resolves compliant level, ref<=4, and avc1 codec")
    void shouldValidateAndResolveCompliantH264LevelAndDpb(
            int width,
            int height,
            String rationalFps,
            double effectiveFps,
            int maxrateKbps,
            int bufsizeKbps,
            String preferredLevel,
            int maxRef,
            String expectedLevel,
            int expectedRef,
            String expectedCodec
    ) {
        HlsH264LevelConformance.ConformanceResult result = HlsH264LevelConformance.validateAndResolve(
                width, height, rationalFps, effectiveFps, maxrateKbps, bufsizeKbps, preferredLevel, maxRef
        );

        assertThat(result.levelString()).isEqualTo(expectedLevel);
        assertThat(result.effectiveRefFrames()).isEqualTo(expectedRef);
        assertThat(result.effectiveRefFrames()).isLessThanOrEqualTo(4);
        assertThat(result.codecString()).isEqualTo(expectedCodec);
    }

    @Test
    @DisplayName("H: Nonconforming or invalid sources fail closed before encoding")
    void shouldFailClosedForUnsupportedH264LevelOrInvalidMetadata() {
        // 4K 120fps exceeds Level 5.2 MaxMBPS (32,400 * 120 = 3,888,000 > 2,073,600)
        assertThatThrownBy(() -> HlsH264LevelConformance.validateAndResolve(
                3840, 2160, "120/1", 120.0, 8500, 17000, "5.1", 4
        )).isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                .hasMessageContaining("H.264");

        // 8K exceeds Level 5.2 MaxFS (36,864 MBs)
        assertThatThrownBy(() -> HlsH264LevelConformance.validateAndResolve(
                7680, 4320, "24/1", 24.0, 8500, 17000, "5.1", 4
        )).isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class)
                .hasMessageContaining("H.264");

        // Extreme aspect dimension exceeding sqrt(MaxFS * 8) macroblock width bound
        assertThatThrownBy(() -> HlsH264LevelConformance.validateAndResolve(
                10000, 32, "25/1", 25.0, 1800, 3600, "3.1", 4
        )).isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class);

        // Invalid FPS (0, negative, NaN)
        assertThatThrownBy(() -> HlsH264LevelConformance.validateAndResolve(
                1920, 1080, "0/0", 0.0, 3500, 7000, "4.0", 4
        )).isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class);
        assertThatThrownBy(() -> HlsH264LevelConformance.validateAndResolve(
                1920, 1080, "0/0", Double.NaN, 3500, 7000, "4.0", 4
        )).isInstanceOf(HlsLadderPlanner.UnsupportedHlsSourceException.class);
    }

    @Test
    @DisplayName("I/J: Dynamic GOP/FPS calculation (never hardcoded 200) and per-stream FFmpeg args for efficient vs compat profiles")
    void shouldEmitProfileSpecificFfmpegCommandWithDynamicGopAndPerStreamLevelAndRef() {
        FfmpegHlsPackager packager = new FfmpegHlsPackager(
                "ffmpeg", new BoundedSubprocessRunner(), 4, Duration.ofMinutes(60), "veryfast"
        );

        // 23.976fps @ 8s -> GOP = round(23.976 * 8) = 192 (NOT hardcoded 200)
        HlsLadderPlanner.ProbedVideoSource ntsc24 = probedSource(3840, 1608, "24000/1001", "24000/1001", 24000.0 / 1001.0, false);
        HlsLadderPlanner.HlsPackagingPlan effPlan = planner.planVideoOnly(
                ntsc24,
                8,
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("2160p", "1080p")),
                false,
                HlsEncodingProfile.EFFICIENT_H264_V1
        );
        assertThat(effPlan.gopSizeFrames()).isEqualTo(192);

        List<String> effCmd = packager.buildFfmpegCommand(Path.of("input.mp4"), effPlan);
        // efficient-h264-v1 forces preset=slow even though packager default preset is veryfast
        int presetIdx = effCmd.indexOf("-preset");
        assertThat(effCmd.get(presetIdx + 1)).isEqualTo("slow");
        assertThat(effCmd).containsSequence("-hls_time", "8");
        assertThat(effCmd).containsSequence("-force_key_frames:v", "expr:gte(t,n_forced*8)");
        // Tier 0 = 1080p, Tier 1 = 2160p (planner preserves APPROVED_TIERS ascending order)
        assertThat(effCmd).containsSequence("-threads:v:0", "2", "-crf:v:0", "24", "-maxrate:v:0", "3500k", "-bufsize:v:0", "7000k");
        assertThat(effCmd).containsSequence("-level:v:0", "4.0");
        assertThat(effCmd).containsSequence("-x264-params:v:0", "ref=4:threads=2:lookahead_threads=1");
        assertThat(effCmd).containsSequence("-g:v:0", "192", "-keyint_min:v:0", "192");

        assertThat(effCmd).containsSequence("-threads:v:1", "2", "-crf:v:1", "25", "-maxrate:v:1", "8500k", "-bufsize:v:1", "17000k");
        assertThat(effCmd).containsSequence("-level:v:1", "5.1");
        assertThat(effCmd).containsSequence("-x264-params:v:1", "ref=4:threads=2:lookahead_threads=1");
        assertThat(effCmd).containsSequence("-g:v:1", "192", "-keyint_min:v:1", "192");

        // compat-h264-v1 preserves legacy veryfast preset, 6s segments, GOP=144, and original CRF/maxrate
        HlsLadderPlanner.HlsPackagingPlan compatPlan = planner.planVideoOnly(
                ntsc24,
                6,
                HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                HlsRequestedRenditions.fromRequestOrNull(List.of("2160p", "1080p")),
                false,
                HlsEncodingProfile.COMPAT_H264_V1
        );
        assertThat(compatPlan.gopSizeFrames()).isEqualTo(144);
        List<String> compatCmd = packager.buildFfmpegCommand(Path.of("input.mp4"), compatPlan);
        assertThat(compatCmd.get(compatCmd.indexOf("-preset") + 1)).isEqualTo("veryfast");
        assertThat(compatCmd).containsSequence("-hls_time", "6");
        assertThat(compatCmd).containsSequence("-crf:v:0", "22", "-maxrate:v:0", "5000k", "-bufsize:v:0", "10000k");
        assertThat(compatCmd).containsSequence("-crf:v:1", "22", "-maxrate:v:1", "14000k", "-bufsize:v:1", "28000k");
    }

    @Test
    @DisplayName("K: Bounded rendition-aware encode timeout policy preserves 60m compat default and allocates bounded budgets for efficient-h264-v1")
    void shouldResolveBoundedRenditionAwareEncodeTimeouts(@TempDir Path tempDir) {
        HlsPackagingProperties props = HlsPackagingProperties.localDefaults(tempDir);

        assertThat(props.resolveEncodeTimeout(HlsEncodingProfile.COMPAT_H264_V1, 1)).isEqualTo(Duration.ofMinutes(60));
        assertThat(props.resolveEncodeTimeout(HlsEncodingProfile.COMPAT_H264_V1, 3)).isEqualTo(Duration.ofMinutes(60));
        assertThat(props.resolveEncodeTimeout(null, 3)).isEqualTo(Duration.ofMinutes(60));

        assertThat(props.resolveEncodeTimeout(HlsEncodingProfile.EFFICIENT_H264_V1, 1)).isEqualTo(Duration.ofMinutes(300));
        assertThat(props.resolveEncodeTimeout(HlsEncodingProfile.EFFICIENT_H264_V1, 2)).isEqualTo(Duration.ofMinutes(360));
        assertThat(props.resolveEncodeTimeout(HlsEncodingProfile.EFFICIENT_H264_V1, 3)).isEqualTo(Duration.ofMinutes(420));
    }
}
