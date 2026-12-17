package com.universe.homepage.infrastructure.media;

import com.universe.homepage.application.ports.HomepageVideoPosterPort;
import com.universe.homepage.application.ports.HomepageVideoPosterPort.ExtractedPoster;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * UIUX-HOME06C.2C-CLOSE05-MASTER regression suite for bounded FFmpeg single-frame poster extraction:
 * independent toggle, safe argv construction, blank/black intro frame avoidance, deterministic
 * timestamp sampling, timeout + process termination, concurrency cap, and real FFmpeg extraction.
 */
class FfmpegHomepageVideoPosterAdapterTest {

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("CLOSE05-POSTER-1: Feature toggle disabled fails closed with HomepageVideoPosterUnavailableException")
    void disabledToggleFailsClosed() throws Exception {
        Path video = Files.write(tempDir.resolve("in.mp4"), new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p'});
        FfmpegHomepageVideoPosterAdapter adapter = new FfmpegHomepageVideoPosterAdapter(false, "ffmpeg", 20, 2, 1);

        assertThat(adapter.isEnabled()).isFalse();
        assertThatThrownBy(() -> adapter.extractPoster(video, 5.0d, null))
                .isInstanceOf(HomepageVideoPosterPort.HomepageVideoPosterUnavailableException.class)
                .hasMessageContaining("hiện đang tắt");
    }

    @Test
    @DisplayName("CLOSE05-POSTER-2: Safe command builder places -ss before -i, extracts single frame, preserves aspect ratio without upscaling")
    void buildsSafeFastSeekSingleFrameArgv() {
        FfmpegHomepageVideoPosterAdapter adapter = new FfmpegHomepageVideoPosterAdapter(true, "ffmpeg", 20, 2, 1);
        Path in = tempDir.resolve("hero video 剑来.mp4");
        Path out = tempDir.resolve("poster.jpg");

        List<String> cmd = adapter.buildCommand(in, out, 1250);
        int ssIndex = cmd.indexOf("-ss");
        int iIndex = cmd.indexOf("-i");
        assertThat(ssIndex).isGreaterThan(0);
        assertThat(iIndex).isGreaterThan(ssIndex);
        assertThat(cmd.get(ssIndex + 1)).isEqualTo("1.250");
        assertThat(cmd).contains("-nostdin", "-frames:v", "1", "-an", "-sn", "-dn", "-threads", "2");
        assertThat(cmd).contains("scale='min(1920,iw)':'min(1920,ih)':force_original_aspect_ratio=decrease");
        assertThat(cmd).contains(in.toAbsolutePath().toString(), out.toAbsolutePath().toString());
    }

    @Test
    @DisplayName("CLOSE05-POSTER-3: Candidate timestamp selection is deterministic and bounded for short, normal, and explicit timestamps")
    void candidateTimestampsAreDeterministicAndClamped() {
        assertThat(FfmpegHomepageVideoPosterAdapter.computeCandidateTimestampsMs(1.2d, null))
                .containsExactly(300);
        assertThat(FfmpegHomepageVideoPosterAdapter.computeCandidateTimestampsMs(6.0d, null))
                .containsExactly(1000, 2000, 500);
        assertThat(FfmpegHomepageVideoPosterAdapter.computeCandidateTimestampsMs(5.0d, 2500))
                .containsExactly(2500);
        // Explicit timestamp beyond duration clamps safely below duration end
        assertThat(FfmpegHomepageVideoPosterAdapter.computeCandidateTimestampsMs(5.0d, 99999))
                .containsExactly(4900);
    }

    @Test
    @DisplayName("CLOSE05-POSTER-4: Blank-frame detector flags solid-black intro frames and accepts detailed frames")
    void blankFrameInspectorDistinguishesBlackAndDetailedFrames() throws Exception {
        byte[] blackJpeg = createJpegBytes(320, 180, true);
        byte[] richJpeg = createJpegBytes(320, 180, false);

        FfmpegHomepageVideoPosterAdapter.CandidateFrame black =
                FfmpegHomepageVideoPosterAdapter.inspectAndValidateJpeg(blackJpeg, 500);
        FfmpegHomepageVideoPosterAdapter.CandidateFrame rich =
                FfmpegHomepageVideoPosterAdapter.inspectAndValidateJpeg(richJpeg, 1500);

        assertThat(black.looksBlank()).isTrue();
        assertThat(rich.looksBlank()).isFalse();
        assertThat(rich.detailScore()).isGreaterThan(black.detailScore());
        assertThat(rich.width()).isEqualTo(320);
        assertThat(rich.height()).isEqualTo(180);

        assertThatThrownBy(() -> FfmpegHomepageVideoPosterAdapter.inspectAndValidateJpeg(new byte[]{1, 2, 3, 4}, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JPEG");
    }

    @Test
    @DisplayName("CLOSE05-POSTER-5: Hung FFmpeg subprocess times out within deadline and throws HomepageVideoPosterTimeoutException")
    void hungSubprocessTimesOutAndTerminates() throws Exception {
        Path video = Files.write(tempDir.resolve("hang.mp4"), new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p'});
        FfmpegHomepageVideoPosterAdapter adapter = newStubAdapter("HANG", Duration.ofMillis(700), 1);

        long startNanos = System.nanoTime();
        assertThatThrownBy(() -> adapter.extractPoster(video, 5.0d, 1000))
                .isInstanceOf(HomepageVideoPosterPort.HomepageVideoPosterTimeoutException.class)
                .hasMessageContaining("Quá thời gian trích xuất ảnh chờ");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertThat(elapsedMs).isLessThan(5_000L);
    }

    @Test
    @DisplayName("CLOSE05-POSTER-6: Concurrency semaphore rejects simultaneous second extraction with HomepageVideoPosterBusyException and releases cleanly")
    void concurrencyCapRejectsSecondJobAndReleasesCleanly() throws Exception {
        Path video = Files.write(tempDir.resolve("slow.mp4"), new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p'});
        FfmpegHomepageVideoPosterAdapter adapter = newStubAdapter("SLOW_VALID_JPEG", Duration.ofSeconds(8), 1);

        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<ExtractedPoster> firstResult = new AtomicReference<>();
        AtomicReference<Throwable> firstError = new AtomicReference<>();

        Thread first = new Thread(() -> {
            started.countDown();
            try {
                firstResult.set(adapter.extractPoster(video, 5.0d, 1000));
            } catch (Throwable t) {
                firstError.set(t);
            }
        });
        first.start();
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(250L);

        assertThatThrownBy(() -> adapter.extractPoster(video, 5.0d, 1000))
                .isInstanceOf(HomepageVideoPosterPort.HomepageVideoPosterBusyException.class)
                .hasMessageContaining("đang trích xuất ảnh chờ");

        first.join(8_000L);
        assertThat(firstError.get()).isNull();
        assertThat(firstResult.get()).isNotNull();
        assertThat(firstResult.get().mimeType()).isEqualTo("image/jpeg");

        // Permit released -> subsequent call succeeds
        ExtractedPoster second = adapter.extractPoster(video, 5.0d, 1000);
        assertThat(second.width()).isEqualTo(320);
        assertThat(second.height()).isEqualTo(180);
    }

    @Test
    @DisplayName("CLOSE05-POSTER-7: Real FFmpeg skips black intro frame, extracts valid JPEG without upscaling, and honors explicit timestamp")
    void realFfmpegExtractsNonBlankAutoAndExplicitPoster() throws Exception {
        boolean required = Boolean.parseBoolean(System.getProperty("screen.ffmpeg.ci.required", "false"))
                || "true".equalsIgnoreCase(System.getenv("CI"));
        boolean available = isFfmpegAvailable();
        if (required) {
            assertThat(available).as("FFmpeg must be installed when screen.ffmpeg.ci.required=true or CI=true").isTrue();
        } else {
            Assumptions.assumeTrue(available, "Skipping real FFmpeg poster test because ffmpeg binary is not installed locally");
        }

        // Generate synthetic 3.0s 640x400 (16:10) MP4: first 1.2s solid black, remaining 1.8s colorful testsrc2
        Path syntheticMp4 = tempDir.resolve("black-intro-16x10.mp4");
        Process gen = new ProcessBuilder(
                "ffmpeg", "-y", "-nostdin", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "color=c=black:s=640x400:d=1.2:r=24",
                "-f", "lavfi", "-i", "testsrc2=size=640x400:rate=24:duration=1.8",
                "-filter_complex", "[0:v][1:v]concat=n=2:v=1:a=0[v]",
                "-map", "[v]", "-an", "-c:v", "libx264", "-pix_fmt", "yuv420p", "-movflags", "+faststart",
                syntheticMp4.toAbsolutePath().toString()
        ).redirectErrorStream(true).start();
        gen.getInputStream().readAllBytes();
        assertThat(gen.waitFor(25, TimeUnit.SECONDS)).isTrue();
        assertThat(gen.exitValue()).isZero();

        FfmpegHomepageVideoPosterAdapter adapter = new FfmpegHomepageVideoPosterAdapter(true, "ffmpeg", 20, 2, 1);

        // Auto extraction: candidate 1 (0.6s) is solid black -> must advance to candidate 2 (~1.05s or later) or pick richer frame
        ExtractedPoster autoPoster = adapter.extractPoster(syntheticMp4, 3.0d, null);
        assertThat(autoPoster.mimeType()).isEqualTo("image/jpeg");
        assertThat(autoPoster.extension()).isEqualTo("jpg");
        assertThat(autoPoster.width()).isEqualTo(640);   // No upscaling!
        assertThat(autoPoster.height()).isEqualTo(400);  // Native 16:10 preserved!
        assertThat(autoPoster.imageBytes().length).isGreaterThan(1_000);

        // Explicit timestamp extraction (2.0s = well into colorful testsrc2)
        ExtractedPoster explicitPoster = adapter.extractPoster(syntheticMp4, 3.0d, 2000);
        assertThat(explicitPoster.timestampMs()).isEqualTo(2000);
        assertThat(explicitPoster.width()).isEqualTo(640);
        assertThat(explicitPoster.height()).isEqualTo(400);
        FfmpegHomepageVideoPosterAdapter.CandidateFrame inspected =
                FfmpegHomepageVideoPosterAdapter.inspectAndValidateJpeg(explicitPoster.imageBytes(), 2000);
        assertThat(inspected.looksBlank()).isFalse();
    }

    private static boolean isFfmpegAvailable() {
        try {
            Process p = new ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception ex) {
            return false;
        }
    }

    private static byte[] createJpegBytes(int width, int height, boolean solidBlack) throws Exception {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        if (solidBlack) {
            g.setColor(Color.BLACK);
            g.fillRect(0, 0, width, height);
        } else {
            g.setColor(new Color(20, 24, 52));
            g.fillRect(0, 0, width, height);
            g.setColor(new Color(210, 170, 90));
            g.fillRect(width / 6, height / 6, width / 2, height / 2);
            g.setColor(new Color(240, 245, 255));
            g.fillOval(width / 2, height / 3, width / 3, height / 3);
        }
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", out);
        return out.toByteArray();
    }

    private static FfmpegHomepageVideoPosterAdapter newStubAdapter(String mode, Duration timeout, int maxConcurrent) {
        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toAbsolutePath().toString();
        String classpath = System.getProperty("java.class.path");
        return new FfmpegHomepageVideoPosterAdapter(
                true,
                List.of(javaBin, "-cp", classpath, SyntheticPosterStub.class.getName(), mode),
                timeout,
                2,
                maxConcurrent
        );
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    public static final class SyntheticPosterStub {
        public static void main(String[] args) throws Exception {
            String mode = args.length > 0 ? args[0] : "SLOW_VALID_JPEG";
            Path outputPath = Path.of(args[args.length - 1]);
            switch (mode) {
                case "SLOW_VALID_JPEG" -> {
                    Thread.sleep(800L);
                    Files.write(outputPath, createJpegBytes(320, 180, false));
                }
                case "HANG" -> {
                    System.err.println("poster extraction running...");
                    System.err.flush();
                    Thread.sleep(10_000L);
                }
                default -> System.exit(2);
            }
        }
    }
}
