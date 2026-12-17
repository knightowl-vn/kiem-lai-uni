package com.universe.homepage.application;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageVideoPreparePort;
import com.universe.homepage.application.ports.HomepageVideoPreparePort.VideoPrepareSpec;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.ports.HomepageVideoProbePort.HomepageVideoProbeMetadata;
import com.universe.homepage.application.usecase.PrepareAndUploadHomepageVideoUseCase;
import com.universe.homepage.application.usecase.PrepareAndUploadHomepageVideoUseCase.PrepareHomepageVideoCommand;
import com.universe.homepage.application.usecase.UploadHomepageVideoUseCase;
import com.universe.homepage.application.usecase.UploadHomepageVideoUseCase.HomepageVideoValidationException;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.infrastructure.media.FfmpegHomepageVideoPrepareAdapter;
import com.universe.homepage.infrastructure.media.FfprobeHomepageVideoProbeAdapter;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * UIUX-HOME06C.2C-CLOSE03 regression tests for optional decorative video preparation:
 * fast-path separation, structured dimension diagnostics, aspect-ratio-preserving downscale,
 * focal crop calculation, strict no-upscaling guard, explicit confirmation, post-prepare
 * validation before R2 upload, temp file cleanup, and real FFmpeg + FFprobe preparation.
 */
class PrepareAndUploadHomepageVideoUseCaseTest {

    @TempDir
    Path tempDir;

    private static byte[] syntheticMp4Bytes(int size) {
        byte[] out = new byte[Math.max(size, 32)];
        out[3] = 20;
        out[4] = 'f'; out[5] = 't'; out[6] = 'y'; out[7] = 'p';
        out[8] = 'i'; out[9] = 's'; out[10] = 'o'; out[11] = 'm';
        return out;
    }

    @Test
    @DisplayName("CLOSE03-1: Fast-path compliant upload detects oversized dimensions with structured diagnostics and preparable=true")
    void fastPathOversizedDimensionsReturnStructuredDiagnostics() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageVideoProbePort probe = mock(HomepageVideoProbePort.class);
        byte[] bytes = syntheticMp4Bytes(4096);

        // Portrait 1080x1920 uploaded to Desktop slot (matches owner smoke scenario)
        when(probe.probe(any())).thenReturn(new HomepageVideoProbeMetadata(
                "mov,mp4,m4a,3gp,3g2,mj2", "h264", 1, 0, 1080, 1920, 4.5d, 2_200_000L
        ));

        UploadHomepageVideoUseCase fastPath = new UploadHomepageVideoUseCase(gateway, probe);
        assertThatThrownBy(() -> fastPath.execute(
                new ByteArrayInputStream(bytes), bytes.length, "video/mp4", "portrait-clip.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(HomepageVideoValidationException.class)
                .hasMessageContaining("1080×1920")
                .hasMessageContaining("640×360 đến 1920×1080")
                .satisfies(ex -> {
                    var diag = ((HomepageVideoValidationException) ex).diagnostics();
                    assertThat(diag).isNotNull();
                    assertThat(diag.width()).isEqualTo(1080);
                    assertThat(diag.height()).isEqualTo(1920);
                    assertThat(diag.preparable()).isTrue();
                    assertThat(diag.failedChecks()).containsExactly("DIMENSIONS");
                });

        verify(gateway, never()).uploadHomepageVideo(any(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("CLOSE03-2: Low-resolution source (< minimum) is marked preparable=false and NEVER upscaled")
    void lowResolutionSourceNeverUpscaled() {
        HomepageVideoProbeMetadata lowResDesktop = new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 480, 270, 4.0d, 600_000L
        );
        assertThatThrownBy(() -> PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                lowResDesktop, false, "NATIVE", 50, 50, 0.0d, null, UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("không tự phóng to");

        HomepageVideoProbeMetadata lowResMobile = new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 300, 400, 4.0d, 500_000L
        );
        assertThatThrownBy(() -> PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                lowResMobile, true, "NATIVE", 50, 50, 0.0d, null, UploadHomepageVideoUseCase.MAX_MOBILE_VIDEO_BYTES
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("không tự phóng to");
    }

    @Test
    @DisplayName("CLOSE03-3: Aspect-ratio-preserving downscale and focal-guided crop calculate exact even dimensions without distortion")
    void aspectPreservingDownscaleAndFocalCropCalculations() {
        // 1. 4K 3840x2160 NATIVE Desktop -> downscales uniformly to 1920x1080
        HomepageVideoProbeMetadata fourK = new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 1, 3840, 2160, 20.0d, 15_000_000L
        );
        VideoPrepareSpec fourKSpec = PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                fourK, false, "NATIVE", 50, 50, 2.0d, 10.0d, UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES
        );
        assertThat(fourKSpec.cropWidth()).isEqualTo(3840);
        assertThat(fourKSpec.cropHeight()).isEqualTo(2160);
        assertThat(fourKSpec.targetWidth()).isEqualTo(1920);
        assertThat(fourKSpec.targetHeight()).isEqualTo(1080);
        assertThat(fourKSpec.trimStartSeconds()).isEqualTo(2.0d);
        assertThat(fourKSpec.trimDurationSeconds()).isEqualTo(10.0d);

        // 2. Portrait 1080x1920 cropped to 16:9 for Desktop -> 1080x608, focalY=0 vs 50 vs 100 shifts cropY cleanly
        HomepageVideoProbeMetadata portrait = new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 1080, 1920, 6.0d, 3_000_000L
        );
        VideoPrepareSpec topCrop = PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                portrait, false, "16:9", 50, 0, 0.0d, null, UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES
        );
        VideoPrepareSpec midCrop = PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                portrait, false, "16:9", 50, 50, 0.0d, null, UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES
        );
        VideoPrepareSpec botCrop = PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                portrait, false, "16:9", 50, 100, 0.0d, null, UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES
        );
        assertThat(topCrop.cropWidth()).isEqualTo(1080);
        assertThat(topCrop.cropHeight()).isEqualTo(606);
        assertThat(topCrop.targetWidth()).isEqualTo(1080);
        assertThat(topCrop.targetHeight()).isEqualTo(606);
        assertThat(topCrop.cropY()).isEqualTo(0);
        assertThat(midCrop.cropY()).isBetween(655, 658);
        assertThat(botCrop.cropY()).isEqualTo(1920 - 606);

        // 3. Landscape 1920x1080 cropped to 9:16 for Mobile -> 606x1080, focalX shifts cropX
        HomepageVideoProbeMetadata landscape = new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 1920, 1080, 6.0d, 3_000_000L
        );
        VideoPrepareSpec mobLeft = PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                landscape, true, "9:16", 0, 50, 0.0d, null, UploadHomepageVideoUseCase.MAX_MOBILE_VIDEO_BYTES
        );
        VideoPrepareSpec mobRight = PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                landscape, true, "9:16", 100, 50, 0.0d, null, UploadHomepageVideoUseCase.MAX_MOBILE_VIDEO_BYTES
        );
        assertThat(mobLeft.cropWidth()).isEqualTo(606);
        assertThat(mobLeft.cropHeight()).isEqualTo(1080);
        assertThat(mobLeft.targetWidth()).isEqualTo(606);
        assertThat(mobLeft.targetHeight()).isEqualTo(1080);
        assertThat(mobLeft.cropX()).isEqualTo(0);
        assertThat(mobRight.cropX()).isEqualTo(1920 - 606);
    }

    @Test
    @DisplayName("CLOSE03-4: Requires explicit user confirmation and enforces bounded source limits before FFmpeg")
    void enforcesConfirmationAndBoundedSourceLimits() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageVideoProbePort probe = mock(HomepageVideoProbePort.class);
        HomepageVideoPreparePort prepare = mock(HomepageVideoPreparePort.class);
        when(prepare.isEnabled()).thenReturn(true);

        PrepareAndUploadHomepageVideoUseCase useCase = new PrepareAndUploadHomepageVideoUseCase(gateway, probe, prepare);
        byte[] mp4 = syntheticMp4Bytes(4096);

        // 1. Missing explicit confirmation
        assertThatThrownBy(() -> useCase.execute(new PrepareHomepageVideoCommand(
                new ByteArrayInputStream(mp4), mp4.length, "video/mp4", "clip.mp4",
                "HERO", HomepageMediaSlotKey.DESKTOP_VIDEO, false, "16:9", 50, 50, 0.0d, 6.0d
        ))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("xác nhận");

        // 2. Source > 50 MiB rejected before probing/encoding
        assertThatThrownBy(() -> useCase.execute(new PrepareHomepageVideoCommand(
                new ByteArrayInputStream(mp4), PrepareAndUploadHomepageVideoUseCase.MAX_PREPARE_SOURCE_BYTES + 1, "video/mp4", "huge.mp4",
                "HERO", HomepageMediaSlotKey.DESKTOP_VIDEO, true, "16:9", 50, 50, 0.0d, 6.0d
        ))).isInstanceOf(UploadHomepageVideoUseCase.VideoPayloadTooLargeException.class);

        // 3. Source > 120s rejected before FFmpeg
        when(probe.probe(any())).thenReturn(new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 1920, 1080, 180.0d, 4_000_000L
        ));
        assertThatThrownBy(() -> useCase.execute(new PrepareHomepageVideoCommand(
                new ByteArrayInputStream(mp4), mp4.length, "video/mp4", "movie.mp4",
                "HERO", HomepageMediaSlotKey.DESKTOP_VIDEO, true, "NATIVE", 50, 50, 0.0d, 10.0d
        ))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("120 giây");

        verify(prepare, never()).prepare(any(), any(), any());
        verify(gateway, never()).uploadHomepageVideo(any(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("CLOSE03-5: Rejects non-compliant FFmpeg output BEFORE calling R2 gateway and cleans up temp files")
    void postPrepareValidationRejectsBadOutputBeforeGatewayAndCleansTempFiles() throws Exception {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageVideoProbePort probe = mock(HomepageVideoProbePort.class);
        HomepageVideoPreparePort prepare = mock(HomepageVideoPreparePort.class);
        when(prepare.isEnabled()).thenReturn(true);

        byte[] sourceBytes = syntheticMp4Bytes(4096);
        byte[] badPreparedBytes = syntheticMp4Bytes(2048);

        Path[] capturedPaths = new Path[2];
        doAnswer(inv -> {
            capturedPaths[0] = inv.getArgument(0);
            capturedPaths[1] = inv.getArgument(1);
            Files.write(capturedPaths[1], badPreparedBytes);
            return null;
        }).when(prepare).prepare(any(), any(), any());

        // First probe = valid portrait source; second probe = output still has audio (unexpected)
        when(probe.probe(any()))
                .thenReturn(new HomepageVideoProbeMetadata("mov,mp4", "h264", 1, 1, 1080, 1920, 6.0d, 3_000_000L))
                .thenReturn(new HomepageVideoProbeMetadata("mov,mp4", "h264", 1, 1, 1080, 608, 6.0d, 1_500_000L));

        PrepareAndUploadHomepageVideoUseCase useCase = new PrepareAndUploadHomepageVideoUseCase(gateway, probe, prepare);
        assertThatThrownBy(() -> useCase.execute(new PrepareHomepageVideoCommand(
                new ByteArrayInputStream(sourceBytes), sourceBytes.length, "video/mp4", "portrait.mp4",
                "HERO", HomepageMediaSlotKey.DESKTOP_VIDEO, true, "16:9", 50, 25, 0.0d, 6.0d
        ))).isInstanceOf(HomepageVideoValidationException.class)
                .hasMessageContaining("âm thanh");

        verify(gateway, never()).uploadHomepageVideo(any(), anyLong(), any(), any());
        assertThat(capturedPaths[0]).isNotNull();
        assertThat(capturedPaths[1]).isNotNull();
        assertThat(Files.exists(capturedPaths[0])).isFalse();
        assertThat(Files.exists(capturedPaths[1])).isFalse();
    }

    @Test
    @DisplayName("CLOSE03-6: Real FFmpeg + FFprobe end-to-end preparation normalizes portrait audio-bearing MP4 into compliant silent 16:9 Desktop H.264 MP4")
    void realFfmpegAndFfprobeEndToEndNormalization() throws Exception {
        String ffmpegBin = resolveBinary("homepage.video.ffmpeg-path", "ffmpeg");
        String ffprobeBin = resolveBinary("homepage.video.ffprobe-path", "ffprobe");
        boolean ciRequired = Boolean.parseBoolean(System.getProperty("screen.ffmpeg.ci.required", "false"))
                || "true".equalsIgnoreCase(System.getenv("CI"));
        boolean available = isExecutableAvailable(ffmpegBin) && isExecutableAvailable(ffprobeBin);
        if (ciRequired) {
            assertThat(available).as("ffmpeg & ffprobe must be available in CI").isTrue();
        } else {
            Assumptions.assumeTrue(available, "ffmpeg/ffprobe unavailable on this machine");
        }

        // Generate deterministic 1080x1920 portrait MP4 WITH AAC audio stream (3.5s)
        Path portraitWithAudio = tempDir.resolve("portrait-source.mp4");
        runFfmpeg(ffmpegBin, List.of(
                "-y", "-f", "lavfi", "-i", "testsrc2=size=1080x1920:rate=24:duration=3.5",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=3.5",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-shortest", "-movflags", "+faststart",
                portraitWithAudio.toAbsolutePath().toString()
        ));

        FfprobeHomepageVideoProbeAdapter realProbe = new FfprobeHomepageVideoProbeAdapter(ffprobeBin, 30, new ObjectMapper());
        FfmpegHomepageVideoPrepareAdapter realPrepare = new FfmpegHomepageVideoPrepareAdapter(true, ffmpegBin, 60, 2, 1);
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);

        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        Path capturedPrepared = tempDir.resolve("captured-prepared.mp4");

        when(gateway.uploadHomepageVideo(any(InputStream.class), anyLong(), eq("video/mp4"), eq("portrait-source.mp4")))
                .thenAnswer(inv -> {
                    InputStream in = inv.getArgument(0);
                    long len = inv.getArgument(1);
                    Files.copy(in, capturedPrepared, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    return new HomepageMediaAssetInfo(
                            assetId, versionId, 1, true, "VIDEO", "PUBLIC", "ACTIVE",
                            "portrait-source.mp4", "video/mp4", len,
                            "https://home-media.kiemlaiuni.com/homepage/videos/prepared-v1", null, false
                    );
                });

        PrepareAndUploadHomepageVideoUseCase useCase = new PrepareAndUploadHomepageVideoUseCase(gateway, realProbe, realPrepare);
        long srcSize = Files.size(portraitWithAudio);
        AdminHomepageMediaCandidateDTO result;
        try (InputStream in = Files.newInputStream(portraitWithAudio)) {
            result = useCase.execute(new PrepareHomepageVideoCommand(
                    in, srcSize, "video/mp4", "portrait-source.mp4",
                    "HERO", HomepageMediaSlotKey.DESKTOP_VIDEO,
                    true, "16:9", 50, 30, 0.5d, 2.5d
            ));
        }

        assertThat(result.assetId()).isEqualTo(assetId);
        assertThat(result.publishEligible()).isTrue();
        assertThat(result.publicDeliveryUrl()).startsWith("https://home-media.kiemlaiuni.com/");

        // Re-probe actual uploaded bytes with real FFprobe -> silent 1080x608 H.264 ~2.5s
        HomepageVideoProbeMetadata preparedMeta = realProbe.probe(capturedPrepared);
        assertThat(preparedMeta.videoCodec()).isEqualTo("h264");
        assertThat(preparedMeta.videoStreamCount()).isEqualTo(1);
        assertThat(preparedMeta.audioStreamCount()).isZero();
        assertThat(preparedMeta.width()).isEqualTo(1080);
        assertThat(preparedMeta.height()).isEqualTo(606);
        assertThat(preparedMeta.durationSeconds()).isBetween(1.5d, 3.2d);
        assertThat(Files.size(capturedPrepared)).isLessThanOrEqualTo(UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES);

        // Verify upload routed exclusively to r2-homepage gateway (zero MS08 HLS calls exist on this use case)
        verify(gateway, times(1)).uploadHomepageVideo(any(), anyLong(), eq("video/mp4"), eq("portrait-source.mp4"));
    }

    @Test
    @DisplayName("CLOSE04-1: Valid 16:10 Desktop source (1440x900) passes fast path directly without 16:9 conversion")
    void valid16By10DesktopPassesFastPathWithoutConversion() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageVideoProbePort probe = mock(HomepageVideoProbePort.class);
        byte[] bytes = syntheticMp4Bytes(4096);
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();

        when(probe.probe(any())).thenReturn(new HomepageVideoProbeMetadata(
                "mov,mp4,m4a,3gp,3g2,mj2", "h264", 1, 0, 1440, 900, 6.0d, 2_000_000L
        ));
        when(gateway.uploadHomepageVideo(any(), eq((long) bytes.length), eq("video/mp4"), eq("desktop-16x10.mp4")))
                .thenReturn(new HomepageMediaAssetInfo(
                        assetId, versionId, 1, true, "VIDEO", "PUBLIC", "ACTIVE",
                        "desktop-16x10.mp4", "video/mp4", bytes.length,
                        "https://home-media.kiemlaiuni.com/homepage/videos/16x10-v1", null, false
                ));

        UploadHomepageVideoUseCase fastPath = new UploadHomepageVideoUseCase(gateway, probe);
        AdminHomepageMediaCandidateDTO dto = fastPath.execute(
                new ByteArrayInputStream(bytes), bytes.length, "video/mp4", "desktop-16x10.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        );

        assertThat(dto.assetId()).isEqualTo(assetId);
        assertThat(dto.publishEligible()).isTrue();
        verify(gateway, times(1)).uploadHomepageVideo(any(), eq((long) bytes.length), eq("video/mp4"), eq("desktop-16x10.mp4"));
    }

    @Test
    @DisplayName("CLOSE04-2: Slightly oversized 1922x1080 and 1920x1200 (16:10) mark autoPreparable=true and preserve native aspect ratio during downscale")
    void slightlyOversized1922x1080And16By10PreserveNativeAspectRatio() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageVideoProbePort probe = mock(HomepageVideoProbePort.class);
        byte[] bytes = syntheticMp4Bytes(4096);

        // 1922x1080 Desktop -> diagnostics report autoPreparable=true, nativeAspectCompatible=true
        HomepageVideoProbeMetadata slightlyWide = new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 1922, 1080, 5.0d, 2_500_000L
        );
        when(probe.probe(any())).thenReturn(slightlyWide);
        UploadHomepageVideoUseCase fastPath = new UploadHomepageVideoUseCase(gateway, probe);
        assertThatThrownBy(() -> fastPath.execute(
                new ByteArrayInputStream(bytes), bytes.length, "video/mp4", "wide-1922.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(HomepageVideoValidationException.class)
                .satisfies(ex -> {
                    var diag = ((HomepageVideoValidationException) ex).diagnostics();
                    assertThat(diag.width()).isEqualTo(1922);
                    assertThat(diag.height()).isEqualTo(1080);
                    assertThat(diag.preparable()).isTrue();
                    assertThat(diag.autoPreparable()).isTrue();
                    assertThat(diag.nativeAspectCompatible()).isTrue();
                    assertThat(diag.durationExceeded()).isFalse();
                });

        // Native downscale of 1922x1080 -> 1920x1078 (zero physical crop, native aspect ratio preserved)
        VideoPrepareSpec wideSpec = PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                slightlyWide, false, "NATIVE", 50, 50, 0.0d, null, UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES
        );
        assertThat(wideSpec.cropX()).isZero();
        assertThat(wideSpec.cropY()).isZero();
        assertThat(wideSpec.cropWidth()).isEqualTo(1922);
        assertThat(wideSpec.cropHeight()).isEqualTo(1080);
        assertThat(wideSpec.targetWidth()).isEqualTo(1920);
        assertThat(wideSpec.targetHeight()).isEqualTo(1078);

        // Native downscale of 1920x1200 (16:10) -> 1728x1080 (exact 16:10, zero crop, zero distortion)
        HomepageVideoProbeMetadata tall16x10 = new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 1920, 1200, 6.0d, 3_000_000L
        );
        VideoPrepareSpec spec16x10 = PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                tall16x10, false, "NATIVE", 50, 50, 0.0d, null, UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES
        );
        assertThat(spec16x10.targetWidth()).isEqualTo(1728);
        assertThat(spec16x10.targetHeight()).isEqualTo(1080);
        assertThat((double) spec16x10.targetWidth() / spec16x10.targetHeight()).isEqualTo(1.6d);
    }

    @Test
    @DisplayName("CLOSE04-3: Longer video (>15s) and portrait-on-Desktop never silently slice or silently crop")
    void longerVideoAndPortraitOnDesktopNeverSilentlyTrimOrCrop() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        HomepageVideoProbePort probe = mock(HomepageVideoProbePort.class);
        byte[] bytes = syntheticMp4Bytes(4096);
        UploadHomepageVideoUseCase fastPath = new UploadHomepageVideoUseCase(gateway, probe);

        // 1. 25s Desktop source -> durationExceeded=true, autoPreparable=false; computeSafePrepareSpec rejects null trimDuration
        HomepageVideoProbeMetadata longSrc = new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 1280, 720, 25.0d, 2_000_000L
        );
        when(probe.probe(any())).thenReturn(longSrc);
        assertThatThrownBy(() -> fastPath.execute(
                new ByteArrayInputStream(bytes), bytes.length, "video/mp4", "long.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(HomepageVideoValidationException.class)
                .satisfies(ex -> {
                    var diag = ((HomepageVideoValidationException) ex).diagnostics();
                    assertThat(diag.durationExceeded()).isTrue();
                    assertThat(diag.autoPreparable()).isFalse();
                });

        assertThatThrownBy(() -> PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                longSrc, false, "NATIVE", 50, 50, 0.0d, null, UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES
        )).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Tùy chỉnh nâng cao");

        // Explicit trim segment succeeds cleanly
        VideoPrepareSpec trimmed = PrepareAndUploadHomepageVideoUseCase.computeSafePrepareSpec(
                longSrc, false, "NATIVE", 50, 50, 4.0d, 10.0d, UploadHomepageVideoUseCase.MAX_DESKTOP_VIDEO_BYTES
        );
        assertThat(trimmed.trimStartSeconds()).isEqualTo(4.0d);
        assertThat(trimmed.trimDurationSeconds()).isEqualTo(10.0d);

        // 2. Portrait 1080x1920 on Desktop -> nativeAspectCompatible=false, autoPreparable=false (no silent crop!)
        HomepageVideoProbeMetadata portrait = new HomepageVideoProbeMetadata(
                "mov,mp4", "h264", 1, 0, 1080, 1920, 5.0d, 2_000_000L
        );
        when(probe.probe(any())).thenReturn(portrait);
        assertThatThrownBy(() -> fastPath.execute(
                new ByteArrayInputStream(bytes), bytes.length, "video/mp4", "portrait.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(HomepageVideoValidationException.class)
                .satisfies(ex -> {
                    var diag = ((HomepageVideoValidationException) ex).diagnostics();
                    assertThat(diag.preparable()).isTrue();
                    assertThat(diag.nativeAspectCompatible()).isFalse();
                    assertThat(diag.autoPreparable()).isFalse();
                });
    }

    private static String resolveBinary(String prop, String defaultBin) {
        String configured = System.getProperty(prop);
        return (configured != null && !configured.isBlank()) ? configured.trim() : defaultBin;
    }

    private static boolean isExecutableAvailable(String bin) {
        try {
            Process p = new ProcessBuilder(bin, "-version").redirectErrorStream(true).start();
            boolean finished = p.waitFor(10, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void runFfmpeg(String ffmpegBin, List<String> args) throws Exception {
        java.util.ArrayList<String> cmd = new java.util.ArrayList<>();
        cmd.add(ffmpegBin);
        cmd.addAll(args);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        byte[] output = p.getInputStream().readAllBytes();
        boolean done = p.waitFor(30, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            throw new IllegalStateException("FFmpeg fixture generation timed out");
        }
        if (p.exitValue() != 0) {
            throw new IllegalStateException("FFmpeg fixture generation failed: " + new String(output));
        }
    }
}
