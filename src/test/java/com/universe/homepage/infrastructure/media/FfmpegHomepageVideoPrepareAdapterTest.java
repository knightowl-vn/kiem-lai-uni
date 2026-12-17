package com.universe.homepage.infrastructure.media;

import com.universe.homepage.application.ports.HomepageVideoPreparePort;
import com.universe.homepage.application.ports.HomepageVideoPreparePort.VideoPrepareSpec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * UIUX-HOME06C.2C-CLOSE03 regression suite for bounded FFmpeg subprocess lifecycle:
 * feature toggle, concurrency cap, wall-clock timeout, partial output cleanup,
 * safe non-sensitive error handling, interruption, and safe argv construction.
 */
class FfmpegHomepageVideoPrepareAdapterTest {

    private static final VideoPrepareSpec SAMPLE_SPEC = new VideoPrepareSpec(
            0, 656, 1080, 608, 1080, 608, 0.5d, 5.0d, 2500
    );

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("CLOSE03-FFMPEG-1: Feature toggle disabled fails closed with HomepageVideoPrepareUnavailableException")
    void disabledToggleFailsClosed() throws Exception {
        Path in = Files.write(tempDir.resolve("in.mp4"), new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p'});
        Path out = tempDir.resolve("out.mp4");
        FfmpegHomepageVideoPrepareAdapter adapter = new FfmpegHomepageVideoPrepareAdapter(false, "ffmpeg", 60, 2, 1);

        assertThat(adapter.isEnabled()).isFalse();
        assertThatThrownBy(() -> adapter.prepare(in, out, SAMPLE_SPEC))
                .isInstanceOf(HomepageVideoPreparePort.HomepageVideoPrepareUnavailableException.class)
                .hasMessageContaining("hiện đang tắt");
    }

    @Test
    @DisplayName("CLOSE03-FFMPEG-2: Safe command builder constructs explicit argv with -nostdin, -an, libx264, crop/scale, +faststart, bounded threads")
    void buildsSafeExplicitArgvWithoutShell() {
        FfmpegHomepageVideoPrepareAdapter adapter = new FfmpegHomepageVideoPrepareAdapter(true, "ffmpeg", 60, 2, 1);
        Path in = tempDir.resolve("video with spaces & (unicode) 剑来.mp4");
        Path out = tempDir.resolve("prepared.mp4");

        List<String> cmd = adapter.buildCommand(in, out, SAMPLE_SPEC);
        assertThat(cmd).contains("-nostdin", "-an", "-sn", "-dn", "libx264", "yuv420p", "+faststart", "-threads", "2");
        assertThat(cmd).contains("crop=1080:608:0:656,scale=1080:608:flags=lanczos");
        assertThat(cmd).contains(in.toAbsolutePath().toString());
        assertThat(cmd).contains(out.toAbsolutePath().toString());
    }

    @Test
    @DisplayName("CLOSE03-FFMPEG-3: Hung subprocess times out within deadline, terminates, and deletes partial output file")
    void hungSubprocessTimesOutAndDeletesPartialOutput() throws Exception {
        Path in = Files.write(tempDir.resolve("hang-in.mp4"), new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p'});
        Path out = tempDir.resolve("hang-out.mp4");
        FfmpegHomepageVideoPrepareAdapter adapter = newStubAdapter("WRITE_PARTIAL_AND_HANG", Duration.ofMillis(700), 1);

        long startNanos = System.nanoTime();
        assertThatThrownBy(() -> adapter.prepare(in, out, SAMPLE_SPEC))
                .isInstanceOf(HomepageVideoPreparePort.HomepageVideoPrepareTimeoutException.class)
                .hasMessageContaining("Quá thời gian chuẩn hóa");
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertThat(elapsedMs).isLessThan(5_000L);
        assertThat(Files.exists(out)).isFalse();
    }

    @Test
    @DisplayName("CLOSE03-FFMPEG-4: Concurrency semaphore rejects simultaneous second prepare with HomepageVideoPrepareBusyException and releases cleanly")
    void concurrencyCapRejectsSecondJobAndReleasesCleanly() throws Exception {
        Path in1 = Files.write(tempDir.resolve("in1.mp4"), new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p'});
        Path out1 = tempDir.resolve("out1.mp4");
        Path in2 = Files.write(tempDir.resolve("in2.mp4"), new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p'});
        Path out2 = tempDir.resolve("out2.mp4");

        FfmpegHomepageVideoPrepareAdapter adapter = newStubAdapter("SLOW_SUCCESS", Duration.ofSeconds(8), 1);
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> firstError = new AtomicReference<>();

        Thread first = new Thread(() -> {
            started.countDown();
            try {
                adapter.prepare(in1, out1, SAMPLE_SPEC);
            } catch (Throwable t) {
                firstError.set(t);
            }
        });
        first.start();
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200L);

        // Concurrent second request must fail immediately with 429-mapped busy exception
        assertThatThrownBy(() -> adapter.prepare(in2, out2, SAMPLE_SPEC))
                .isInstanceOf(HomepageVideoPreparePort.HomepageVideoPrepareBusyException.class)
                .hasMessageContaining("đang xử lý");

        first.join(8_000L);
        assertThat(firstError.get()).isNull();
        assertThat(Files.exists(out1)).isTrue();

        // After completion, semaphore permit is released -> subsequent request succeeds
        adapter.prepare(in2, out2, SAMPLE_SPEC);
        assertThat(Files.exists(out2)).isTrue();
    }

    @Test
    @DisplayName("CLOSE03-FFMPEG-5: Non-zero exit throws localized non-sensitive error without leaking raw stderr and deletes partial output")
    void nonZeroExitThrowsSafeErrorAndDeletesOutput() throws Exception {
        Path in = Files.write(tempDir.resolve("bad-in.mp4"), new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p'});
        Path out = tempDir.resolve("bad-out.mp4");
        FfmpegHomepageVideoPrepareAdapter adapter = newStubAdapter("NON_ZERO_EXIT", Duration.ofSeconds(5), 1);

        assertThatThrownBy(() -> adapter.prepare(in, out, SAMPLE_SPEC))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Không thể chuẩn hóa")
                .hasMessageNotContaining("SECRET_FFMPEG_STDERR")
                .hasMessageNotContaining("/internal/secret");
        assertThat(Files.exists(out)).isFalse();
    }

    @Test
    @DisplayName("CLOSE03-FFMPEG-6: Thread interruption terminates subprocess, preserves interrupt status, and cleans output")
    void interruptionTerminatesAndPreservesFlag() throws Exception {
        Path in = Files.write(tempDir.resolve("int-in.mp4"), new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p'});
        Path out = tempDir.resolve("int-out.mp4");
        FfmpegHomepageVideoPrepareAdapter adapter = newStubAdapter("WRITE_PARTIAL_AND_HANG", Duration.ofSeconds(10), 1);

        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean(false);

        Thread worker = new Thread(() -> {
            started.countDown();
            try {
                adapter.prepare(in, out, SAMPLE_SPEC);
            } catch (Throwable t) {
                thrown.set(t);
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        worker.start();
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(250L);
        worker.interrupt();
        worker.join(5_000L);

        assertThat(worker.isAlive()).isFalse();
        assertThat(thrown.get()).isInstanceOf(HomepageVideoPreparePort.HomepageVideoPrepareUnavailableException.class);
        assertThat(interrupted.get()).isTrue();
        assertThat(Files.exists(out)).isFalse();
    }

    private static FfmpegHomepageVideoPrepareAdapter newStubAdapter(String mode, Duration timeout, int maxConcurrent) {
        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toAbsolutePath().toString();
        String classpath = System.getProperty("java.class.path");
        return new FfmpegHomepageVideoPrepareAdapter(
                true,
                List.of(javaBin, "-cp", classpath, SyntheticFfmpegStub.class.getName(), mode),
                timeout,
                2,
                maxConcurrent
        );
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    public static final class SyntheticFfmpegStub {
        public static void main(String[] args) throws Exception {
            String mode = args.length > 0 ? args[0] : "SLOW_SUCCESS";
            Path outputPath = Path.of(args[args.length - 1]);
            switch (mode) {
                case "SLOW_SUCCESS" -> {
                    Thread.sleep(900L);
                    Files.write(outputPath, new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'});
                }
                case "WRITE_PARTIAL_AND_HANG" -> {
                    Files.write(outputPath, new byte[]{0, 0, 0, 8, 'p', 'a', 'r', 't'});
                    System.err.println("ffmpeg running...");
                    System.err.flush();
                    Thread.sleep(10_000L);
                }
                case "NON_ZERO_EXIT" -> {
                    Files.write(outputPath, new byte[]{1, 2, 3});
                    System.err.println("SECRET_FFMPEG_STDERR /internal/secret/file.mp4 invalid stream");
                    System.err.flush();
                    System.exit(1);
                }
                default -> System.exit(2);
            }
        }
    }
}
