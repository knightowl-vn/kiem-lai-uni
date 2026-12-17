package com.universe.homepage.infrastructure.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.usecase.UploadHomepageVideoUseCase;
import com.universe.homepage.domain.HomepageMediaSlotKey;
import com.universe.homepage.domain.HomepageSceneKey;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Deterministic integration tests exercising the REAL {@code ffmpeg} fixture generator and REAL
 * {@code ffprobe} executable via {@link FfprobeHomepageVideoProbeAdapter} and
 * {@link UploadHomepageVideoUseCase} (UIUX-HOME06C.2C-CLOSE02 Phase D).
 *
 * <p>Mandatory on CI whenever {@code -Dscreen.ffmpeg.ci.required=true} or {@code CI=true}: fails
 * explicitly instead of skipping if real {@code ffmpeg}/{@code ffprobe} binaries are absent.
 */
class HomepageVideoUploadRealFfprobeIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(HomepageVideoUploadRealFfprobeIntegrationTest.class);
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @TempDir
    static Path fixturesDir;

    private static Path validDesktopMp4;
    private static Path validMobileMp4;
    private static Path audioBearingMp4;
    private static Path unsupportedCodecMp4;
    private static Path tooShortMp4;
    private static Path tooLongDesktopMp4;
    private static Path invalidDesktopResMp4;
    private static Path invalidMobileResMp4;
    private static Path corruptedMp4;

    private static boolean ffmpegAvailable;

    @BeforeAll
    static void verifyBinariesAndGenerateFixtures() throws Exception {
        boolean required = isFfmpegRequired();
        ffmpegAvailable = isExecutableAvailable("ffmpeg") && isExecutableAvailable("ffprobe");
        if (!ffmpegAvailable) {
            if (required) {
                throw new AssertionError(
                        "Real ffmpeg/ffprobe binaries are mandatory when screen.ffmpeg.ci.required=true or CI=true."
                );
            }
            Assumptions.assumeTrue(false, "Local ffmpeg/ffprobe unavailable and not CI-required.");
        }

        // 1. Valid silent H.264 Desktop MP4 (1280x720, 4s)
        validDesktopMp4 = fixturesDir.resolve("valid-desktop-1280x720.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=4",
                "-an", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-b:v", "1200k",
                "-movflags", "+faststart", validDesktopMp4.toString()
        );

        // 2. Valid silent H.264 Mobile MP4 (540x960, 4s)
        validMobileMp4 = fixturesDir.resolve("valid-mobile-540x960.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=540x960:rate=24:duration=4",
                "-an", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-b:v", "900k",
                "-movflags", "+faststart", validMobileMp4.toString()
        );

        // 3. Video containing an AAC audio stream (must be rejected before storage gateway)
        audioBearingMp4 = fixturesDir.resolve("with-audio.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=3",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=3",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest",
                "-movflags", "+faststart", audioBearingMp4.toString()
        );

        // 4. Unsupported codec (mpeg4 inside MP4 container)
        unsupportedCodecMp4 = fixturesDir.resolve("mpeg4-unsupported.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=3",
                "-an", "-c:v", "mpeg4", "-q:v", "5",
                "-movflags", "+faststart", unsupportedCodecMp4.toString()
        );

        // 5a. Invalid duration (< 1.0s)
        tooShortMp4 = fixturesDir.resolve("too-short-0p4s.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=24:duration=0.4",
                "-an", "-c:v", "libx264", "-pix_fmt", "yuv420p",
                "-movflags", "+faststart", tooShortMp4.toString()
        );

        // 5b. Invalid duration (> 15.0s Desktop)
        tooLongDesktopMp4 = fixturesDir.resolve("too-long-16s.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "color=c=black:size=640x360:rate=10:duration=16",
                "-an", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-crf", "35",
                "-movflags", "+faststart", tooLongDesktopMp4.toString()
        );

        // 6a. Invalid Desktop resolution (320x240 < 640x360)
        invalidDesktopResMp4 = fixturesDir.resolve("too-small-desktop-320x240.mp4");
        runFfmpeg(
                "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=24:duration=3",
                "-an", "-c:v", "libx264", "-pix_fmt", "yuv420p",
                "-movflags", "+faststart", invalidDesktopResMp4.toString()
        );

        // 6b. Invalid Mobile resolution (1280x720 landscape > 1080 width)
        invalidMobileResMp4 = validDesktopMp4;

        // 7. Corrupted MP4 (valid ftypisom signature followed by truncated garbage)
        corruptedMp4 = fixturesDir.resolve("corrupted.mp4");
        byte[] badBytes = new byte[2048];
        badBytes[3] = 20;
        badBytes[4] = 'f'; badBytes[5] = 't'; badBytes[6] = 'y'; badBytes[7] = 'p';
        badBytes[8] = 'i'; badBytes[9] = 's'; badBytes[10] = 'o'; badBytes[11] = 'm';
        for (int i = 12; i < badBytes.length; i++) {
            badBytes[i] = (byte) ((i * 31) & 0xFF);
        }
        Files.write(corruptedMp4, badBytes);
    }

    @Test
    @DisplayName("CLOSE02-D1: Valid silent H.264 Desktop MP4 passes real FFprobe and invokes storage gateway")
    void validSilentH264DesktopMp4PassesRealFfprobe() throws Exception {
        HomepageMediaGatewayPort gateway = mockGatewayReturning("hero-desktop.mp4");
        UploadHomepageVideoUseCase useCase = new UploadHomepageVideoUseCase(gateway, realAdapter());

        long startNanos = System.nanoTime();
        AdminHomepageMediaCandidateDTO result = executeFile(
                useCase, validDesktopMp4, "hero-desktop.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        );
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        log.info("Real FFprobe Desktop MP4 validation completed in {} ms (bytes={})", elapsedMs, Files.size(validDesktopMp4));

        assertThat(result.mediaType()).isEqualTo("VIDEO");
        assertThat(result.publishEligible()).isTrue();
        verify(gateway, times(1)).uploadHomepageVideo(any(), eq(Files.size(validDesktopMp4)), eq("video/mp4"), eq("hero-desktop.mp4"));
    }

    @Test
    @DisplayName("CLOSE02-D2: Valid silent H.264 Mobile MP4 passes real FFprobe for NOVEL Mobile slot")
    void validSilentH264MobileMp4PassesRealFfprobe() throws Exception {
        HomepageMediaGatewayPort gateway = mockGatewayReturning("novel-mobile.mp4");
        UploadHomepageVideoUseCase useCase = new UploadHomepageVideoUseCase(gateway, realAdapter());

        long startNanos = System.nanoTime();
        AdminHomepageMediaCandidateDTO result = executeFile(
                useCase, validMobileMp4, "novel-mobile.mp4",
                HomepageSceneKey.NOVEL, HomepageMediaSlotKey.MOBILE_VIDEO
        );
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        log.info("Real FFprobe Mobile MP4 validation completed in {} ms (bytes={})", elapsedMs, Files.size(validMobileMp4));

        assertThat(result.mediaType()).isEqualTo("VIDEO");
        assertThat(result.publishEligible()).isTrue();
        verify(gateway, times(1)).uploadHomepageVideo(any(), eq(Files.size(validMobileMp4)), eq("video/mp4"), eq("novel-mobile.mp4"));
    }

    @Test
    @DisplayName("CLOSE02-D3..D7: Invalid MP4s (audio, unsupported codec, duration, resolution, corrupted) are rejected by real FFprobe BEFORE storage gateway")
    void invalidMp4FixturesAreRejectedBeforeStorageGateway() {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        UploadHomepageVideoUseCase useCase = new UploadHomepageVideoUseCase(gateway, realAdapter());

        assertThatThrownBy(() -> executeFile(
                useCase, audioBearingMp4, "with-audio.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("âm thanh");

        assertThatThrownBy(() -> executeFile(
                useCase, unsupportedCodecMp4, "mpeg4.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("H.264");

        assertThatThrownBy(() -> executeFile(
                useCase, tooShortMp4, "short.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Thời lượng");

        assertThatThrownBy(() -> executeFile(
                useCase, tooLongDesktopMp4, "long.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Thời lượng");

        assertThatThrownBy(() -> executeFile(
                useCase, invalidDesktopResMp4, "small-desktop.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Kích thước video Desktop");

        assertThatThrownBy(() -> executeFile(
                useCase, invalidMobileResMp4, "landscape-mobile.mp4",
                HomepageSceneKey.NOVEL, HomepageMediaSlotKey.MOBILE_VIDEO
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Kích thước video Mobile");

        assertThatThrownBy(() -> executeFile(
                useCase, corruptedMp4, "corrupted.mp4",
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        )).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Không thể đọc luồng video MP4 hợp lệ");

        verify(gateway, never()).uploadHomepageVideo(any(), anyLong(), any(), any());
    }

    @Test
    @DisplayName("CLOSE02-D8: Filename containing spaces and CJK Unicode characters (from rednote web.mp4) validates and preserves filename")
    void unicodeAndSpacesFilenameValidatesAndPreservesOriginalName() throws Exception {
        String unicodeFilename = "剑来 英雄背景 from rednote web.mp4";
        HomepageMediaGatewayPort gateway = mockGatewayReturning(unicodeFilename);
        UploadHomepageVideoUseCase useCase = new UploadHomepageVideoUseCase(gateway, realAdapter());

        AdminHomepageMediaCandidateDTO result = executeFile(
                useCase, validDesktopMp4, unicodeFilename,
                HomepageSceneKey.HERO, HomepageMediaSlotKey.DESKTOP_VIDEO
        );

        assertThat(result.originalFilename()).isEqualTo(unicodeFilename);
        verify(gateway, times(1)).uploadHomepageVideo(any(), eq(Files.size(validDesktopMp4)), eq("video/mp4"), eq(unicodeFilename));
    }

    @Test
    @DisplayName("CLOSE02-D9: Repeated sequential uploads complete cleanly without leaking temp files")
    void repeatedSequentialUploadsLeaveNoLeakedTempFiles() throws Exception {
        Path tmpDir = Path.of(System.getProperty("java.io.tmpdir"));
        Set<Path> beforeTempFiles = listHomepageUploadTempFiles(tmpDir);

        HomepageMediaGatewayPort gateway = mockGatewayReturning("sequential.mp4");
        UploadHomepageVideoUseCase useCase = new UploadHomepageVideoUseCase(gateway, realAdapter());
        byte[] mp4Bytes = Files.readAllBytes(validDesktopMp4);

        List<Long> timingsMs = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long start = System.nanoTime();
            AdminHomepageMediaCandidateDTO dto = useCase.execute(
                    new ByteArrayInputStream(mp4Bytes),
                    mp4Bytes.length,
                    "video/mp4",
                    "sequential-" + i + ".mp4",
                    HomepageSceneKey.HERO,
                    HomepageMediaSlotKey.DESKTOP_VIDEO
            );
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            timingsMs.add(elapsed);
            assertThat(dto.mediaType()).isEqualTo("VIDEO");
        }

        Set<Path> afterTempFiles = listHomepageUploadTempFiles(tmpDir);
        afterTempFiles.removeAll(beforeTempFiles);
        log.info("Sequential 5x real FFprobe timings (ms): {}", timingsMs);

        assertThat(afterTempFiles).as("No leaked homepage-video-upload-*.mp4 temp files").isEmpty();
        verify(gateway, times(5)).uploadHomepageVideo(any(), eq((long) mp4Bytes.length), eq("video/mp4"), any());
    }

    private static FfprobeHomepageVideoProbeAdapter realAdapter() {
        return new FfprobeHomepageVideoProbeAdapter("ffprobe", 30, OBJECT_MAPPER);
    }

    private static HomepageMediaGatewayPort mockGatewayReturning(String filename) {
        HomepageMediaGatewayPort gateway = mock(HomepageMediaGatewayPort.class);
        when(gateway.uploadHomepageVideo(any(), anyLong(), eq("video/mp4"), any())).thenAnswer(inv -> {
            long size = inv.getArgument(1);
            String name = inv.getArgument(3);
            UUID assetId = UUID.randomUUID();
            UUID verId = UUID.randomUUID();
            return new HomepageMediaAssetInfo(
                    assetId, verId, 1, true, "VIDEO", "PUBLIC", "ACTIVE",
                    name != null ? name : filename, "video/mp4", size,
                    "https://home-media.kiemlaiuni.com/homepage/videos/" + assetId + "/v1",
                    null, false
            );
        });
        return gateway;
    }

    private static AdminHomepageMediaCandidateDTO executeFile(
            UploadHomepageVideoUseCase useCase,
            Path file,
            String filename,
            HomepageSceneKey sceneKey,
            HomepageMediaSlotKey slotKey
    ) throws IOException {
        long size = Files.size(file);
        try (InputStream in = Files.newInputStream(file)) {
            return useCase.execute(in, size, "video/mp4", filename, sceneKey, slotKey);
        }
    }

    private static Set<Path> listHomepageUploadTempFiles(Path dir) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith("homepage-video-upload-") && n.endsWith(".mp4");
                    })
                    .collect(Collectors.toSet());
        }
    }

    private static boolean isFfmpegRequired() {
        return Boolean.parseBoolean(System.getProperty("screen.ffmpeg.ci.required", "false"))
                || "true".equalsIgnoreCase(System.getenv("CI"));
    }

    private static boolean isExecutableAvailable(String binary) {
        try {
            Process p = new ProcessBuilder(binary, "-version").redirectErrorStream(true).start();
            p.getOutputStream().close();
            p.getInputStream().readAllBytes();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    private static void runFfmpeg(String... args) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add("ffmpeg");
        cmd.add("-y");
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        p.getOutputStream().close();
        byte[] output = p.getInputStream().readAllBytes();
        boolean finished = p.waitFor(60, TimeUnit.SECONDS);
        if (!finished || p.exitValue() != 0) {
            p.destroyForcibly();
            throw new IllegalStateException("ffmpeg fixture generation failed (finished=" + finished
                    + ", exit=" + (finished ? p.exitValue() : -1) + "): " + new String(output));
        }
    }
}
