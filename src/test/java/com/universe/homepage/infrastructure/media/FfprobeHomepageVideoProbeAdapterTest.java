package com.universe.homepage.infrastructure.media;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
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

class FfprobeHomepageVideoProbeAdapterTest {

    private static final String VALID_JSON = """
            {
              "format": { "format_name": "mov,mp4,m4a,3gp,3g2,mj2", "duration": "5.25", "bit_rate": "1500000" },
              "streams": [
                { "codec_type": "video", "codec_name": "h264", "width": 1280, "height": 720 }
              ]
            }
            """;

    @TempDir
    Path tempDir;

    @Test
    @DisplayName("F01-1: Successful subprocess completion parses FFprobe JSON cleanly")
    void successfulSubprocessCompletionParsesJson() throws Exception {
        Path dummyInput = Files.write(tempDir.resolve("ok.mp4"), new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'});
        FfprobeHomepageVideoProbeAdapter adapter = newAdapter("VALID_JSON", Duration.ofSeconds(5));

        HomepageVideoProbePort.HomepageVideoProbeMetadata metadata = adapter.probe(dummyInput);

        assertThat(metadata.formatName()).contains("mp4");
        assertThat(metadata.videoCodec()).isEqualTo("h264");
        assertThat(metadata.videoStreamCount()).isEqualTo(1);
        assertThat(metadata.audioStreamCount()).isZero();
        assertThat(metadata.width()).isEqualTo(1280);
        assertThat(metadata.height()).isEqualTo(720);
        assertThat(metadata.durationSeconds()).isEqualTo(5.25d);
        assertThat(metadata.bitRateBps()).isEqualTo(1_500_000L);
    }

    @Test
    @DisplayName("F01-2: Subprocess keeping stdout open past deadline times out promptly and terminates")
    void hangingStdoutSubprocessTimesOutWithinDeadline() throws Exception {
        Path dummyInput = Files.write(tempDir.resolve("hang.mp4"), new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'});
        FfprobeHomepageVideoProbeAdapter adapter = newAdapter("HANG_OPEN_STDOUT", Duration.ofMillis(700));

        long startNanos = System.nanoTime();
        assertThatThrownBy(() -> adapter.probe(dummyInput))
                .isInstanceOf(HomepageVideoProbePort.HomepageVideoProbeTimeoutException.class)
                .hasMessageContaining("Quá thời gian phân tích tệp video trên máy chủ")
                .hasMessageNotContaining("ngắn và nhẹ hơn")
                .satisfies(ex -> {
                    HomepageVideoProbePort.HomepageVideoProbeTimeoutException timeoutEx =
                            (HomepageVideoProbePort.HomepageVideoProbeTimeoutException) ex;
                    assertThat(timeoutEx.phase()).isEqualTo(HomepageVideoProbePort.TimeoutPhase.SUBPROCESS_EXECUTION);
                    assertThat(timeoutEx.timeoutMillis()).isEqualTo(700L);
                    assertThat(timeoutEx.elapsedMillis()).isGreaterThanOrEqualTo(500L);
                });
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertThat(elapsedMs).isLessThan(4_000L);
    }

    @Test
    @DisplayName("F01-3: Heavy stderr output is actively drained without pipe-buffer deadlock")
    void heavyStderrIsDrainedWithoutDeadlock() throws Exception {
        Path dummyInput = Files.write(tempDir.resolve("stderr.mp4"), new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'});
        FfprobeHomepageVideoProbeAdapter adapter = newAdapter("FLOOD_STDERR_AND_VALID_JSON", Duration.ofSeconds(5));

        HomepageVideoProbePort.HomepageVideoProbeMetadata metadata = adapter.probe(dummyInput);

        assertThat(metadata.videoCodec()).isEqualTo("h264");
        assertThat(metadata.width()).isEqualTo(1280);
        assertThat(metadata.height()).isEqualTo(720);
    }

    @Test
    @DisplayName("F01-4: Oversized stdout beyond 256 KiB bound is rejected cleanly and terminates subprocess")
    void oversizedStdoutIsRejectedWithinBound() throws Exception {
        Path dummyInput = Files.write(tempDir.resolve("big.mp4"), new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'});
        FfprobeHomepageVideoProbeAdapter adapter = newAdapter("OVERSIZED_STDOUT", Duration.ofSeconds(5));

        assertThatThrownBy(() -> adapter.probe(dummyInput))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("vượt quá giới hạn an toàn");
    }

    @Test
    @DisplayName("F01-5: Non-zero exit returns localized non-sensitive error without leaking raw stderr")
    void nonZeroExitReturnsLocalizedNonSensitiveError() throws Exception {
        Path dummyInput = Files.write(tempDir.resolve("bad.mp4"), new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'});
        FfprobeHomepageVideoProbeAdapter adapter = newAdapter("NON_ZERO_EXIT", Duration.ofSeconds(5));

        assertThatThrownBy(() -> adapter.probe(dummyInput))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Không thể đọc luồng video MP4 hợp lệ")
                .hasMessageNotContaining("SENSITIVE_INTERNAL_FFPROBE_ERROR")
                .hasMessageNotContaining("/secret/path");
    }

    @Test
    @DisplayName("F01-6: Interrupting caller thread terminates subprocess and restores interrupt status")
    void interruptionTerminatesSubprocessAndPreservesInterruptFlag() throws Exception {
        Path dummyInput = Files.write(tempDir.resolve("interrupt.mp4"), new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'});
        FfprobeHomepageVideoProbeAdapter adapter = newAdapter("SLEEP_LONG", Duration.ofSeconds(10));

        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        AtomicBoolean interruptPreserved = new AtomicBoolean(false);

        Thread worker = new Thread(() -> {
            started.countDown();
            try {
                adapter.probe(dummyInput);
            } catch (Throwable t) {
                thrown.set(t);
                interruptPreserved.set(Thread.currentThread().isInterrupted());
            }
        }, "test-ffprobe-interrupt");

        long startNanos = System.nanoTime();
        worker.start();
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(250L);
        worker.interrupt();
        worker.join(5_000L);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

        assertThat(worker.isAlive()).isFalse();
        assertThat(elapsedMs).isLessThan(5_000L);
        assertThat(thrown.get())
                .isInstanceOf(HomepageVideoProbePort.HomepageVideoProbeUnavailableException.class)
                .hasMessageContaining("gián đoạn");
        assertThat(interruptPreserved.get()).isTrue();
    }

    @Test
    @DisplayName("CLOSE02-F01-7: Unavailable ffprobe binary throws HomepageVideoProbeUnavailableException without leaking sensitive path")
    void unavailableBinaryThrowsProbeUnavailableWithoutLeakingPath() throws Exception {
        Path dummyInput = Files.write(tempDir.resolve("missing-bin.mp4"), new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p'});
        FfprobeHomepageVideoProbeAdapter adapter = new FfprobeHomepageVideoProbeAdapter(
                "/nonexistent/secret-dir/missing-ffprobe-bin",
                30,
                new ObjectMapper()
        );

        assertThatThrownBy(() -> adapter.probe(dummyInput))
                .isInstanceOf(HomepageVideoProbePort.HomepageVideoProbeUnavailableException.class)
                .hasMessageContaining("FFprobe")
                .hasMessageNotContaining("secret-dir");
    }

    private static FfprobeHomepageVideoProbeAdapter newAdapter(String mode, Duration timeout) {
        String javaBin = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toAbsolutePath().toString();
        String classpath = System.getProperty("java.class.path");
        return new FfprobeHomepageVideoProbeAdapter(
                List.of(javaBin, "-cp", classpath, SyntheticFfprobeStub.class.getName(), mode),
                timeout,
                new ObjectMapper()
        );
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    public static final class SyntheticFfprobeStub {
        public static void main(String[] args) throws Exception {
            String mode = args.length > 0 ? args[0] : "VALID_JSON";
            switch (mode) {
                case "VALID_JSON" -> {
                    System.out.print(VALID_JSON);
                    System.out.flush();
                }
                case "HANG_OPEN_STDOUT" -> {
                    System.out.print("{\"format\":");
                    System.out.flush();
                    Thread.sleep(6_000L);
                    System.out.print("{\"format_name\":\"mp4\",\"duration\":\"5.0\",\"bit_rate\":\"1000000\"},\"streams\":[{\"codec_type\":\"video\",\"codec_name\":\"h264\",\"width\":1280,\"height\":720}]}");
                    System.out.flush();
                }
                case "FLOOD_STDERR_AND_VALID_JSON" -> {
                    byte[] noise = new byte[4096];
                    java.util.Arrays.fill(noise, (byte) 'E');
                    for (int i = 0; i < 64; i++) { // 256 KiB stderr > OS pipe buffer
                        System.err.write(noise);
                    }
                    System.err.flush();
                    System.out.print(VALID_JSON);
                    System.out.flush();
                }
                case "OVERSIZED_STDOUT" -> {
                    byte[] chunk = new byte[8192];
                    java.util.Arrays.fill(chunk, (byte) 'A');
                    for (int i = 0; i < 64; i++) { // 512 KiB > 256 KiB limit
                        System.out.write(chunk);
                    }
                    System.out.flush();
                }
                case "NON_ZERO_EXIT" -> {
                    System.err.println("SENSITIVE_INTERNAL_FFPROBE_ERROR: /secret/path/file.mp4 corrupted");
                    System.err.flush();
                    System.exit(1);
                }
                case "SLEEP_LONG" -> Thread.sleep(15_000L);
                default -> System.exit(2);
            }
        }
    }
}
