package com.universe.homepage.infrastructure.media;

import com.universe.homepage.application.ports.HomepageVideoPreparePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded FFmpeg adapter for optional Homepage decorative video preparation (UIUX-HOME06C.2C-CLOSE03).
 *
 * <p>Enforces:
 * <ul>
 *     <li>Feature toggle ({@code homepage.video.preparation.enabled}) for constrained hosts (e.g. Railway).</li>
 *     <li>Non-blocking bounded concurrency ({@code Semaphore}, default 1).</li>
 *     <li>Explicit argument list without shell interpolation ({@code -nostdin}, {@code -an}, {@code libx264}, {@code yuv420p}, {@code +faststart}).</li>
 *     <li>Bounded wall-clock deadline across the full subprocess lifecycle with concurrent stdout/stderr draining.</li>
 *     <li>Descendant-inclusive forced termination, preserved interruption semantics, and reliable output cleanup on failure.</li>
 * </ul>
 */
@Component
public class FfmpegHomepageVideoPrepareAdapter implements HomepageVideoPreparePort {

    private static final Logger log = LoggerFactory.getLogger(FfmpegHomepageVideoPrepareAdapter.class);
    private static final int MAX_STREAM_CAPTURE_BYTES = 16 * 1024;
    private static final int BUFFER_SIZE = 4096;
    private static final long TERMINATION_GRACE_MILLIS = 1500L;
    private static final long DRAIN_FLOOR_MILLIS = 1000L;
    private static final long PUMP_SHUTDOWN_WAIT_MILLIS = 250L;
    private static final long MIN_TIMEOUT_SECONDS = 15L;
    private static final long MAX_TIMEOUT_SECONDS = 120L;
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger();

    private final boolean enabled;
    private final List<String> commandPrefix;
    private final Duration timeout;
    private final int ffmpegThreads;
    private final Semaphore concurrencyLimiter;

    @Autowired
    public FfmpegHomepageVideoPrepareAdapter(
            @Value("${homepage.video.preparation.enabled:true}") boolean enabled,
            @Value("${homepage.video.ffmpeg-path:${media.hls.packaging.ffmpeg-path:ffmpeg}}") String ffmpegPath,
            @Value("${homepage.video.ffmpeg-timeout-seconds:60}") long timeoutSeconds,
            @Value("${homepage.video.ffmpeg-threads:2}") int ffmpegThreads,
            @Value("${homepage.video.preparation.max-concurrent:1}") int maxConcurrent
    ) {
        this(
                enabled,
                List.of((ffmpegPath == null || ffmpegPath.isBlank()) ? "ffmpeg" : ffmpegPath.trim()),
                Duration.ofSeconds(Math.max(MIN_TIMEOUT_SECONDS, Math.min(timeoutSeconds, MAX_TIMEOUT_SECONDS))),
                Math.max(1, Math.min(ffmpegThreads, 4)),
                Math.max(1, Math.min(maxConcurrent, 2))
        );
    }

    FfmpegHomepageVideoPrepareAdapter(
            boolean enabled,
            List<String> commandPrefix,
            Duration timeout,
            int ffmpegThreads,
            int maxConcurrent
    ) {
        if (commandPrefix == null || commandPrefix.isEmpty()) {
            throw new IllegalArgumentException("commandPrefix must not be empty");
        }
        List<String> copy = List.copyOf(commandPrefix);
        for (String arg : copy) {
            if (arg == null || arg.isBlank()) {
                throw new IllegalArgumentException("commandPrefix entries must not be blank");
            }
        }
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be strictly positive");
        }
        this.enabled = enabled;
        this.commandPrefix = copy;
        this.timeout = timeout;
        this.ffmpegThreads = Math.max(1, Math.min(ffmpegThreads, 4));
        this.concurrencyLimiter = new Semaphore(Math.max(1, Math.min(maxConcurrent, 2)));
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public void prepare(Path inputFile, Path outputFile, VideoPrepareSpec spec) {
        Objects.requireNonNull(inputFile, "inputFile must not be null");
        Objects.requireNonNull(outputFile, "outputFile must not be null");
        Objects.requireNonNull(spec, "spec must not be null");

        if (!enabled) {
            throw new HomepageVideoPrepareUnavailableException(
                    "Tính năng chuẩn hóa video trực tiếp trên máy chủ hiện đang tắt. Vui lòng nén và cắt video MP4 (H.264, không âm thanh) trên thiết bị trước khi tải lên.",
                    null
            );
        }

        if (!concurrencyLimiter.tryAcquire()) {
            throw new HomepageVideoPrepareBusyException(
                    "Máy chủ đang xử lý một tệp video nền khác. Vui lòng đợi vài giây rồi thử lại."
            );
        }

        Process process = null;
        ExecutorService pumps = null;
        Future<?> stdoutFuture = null;
        Future<?> stderrFuture = null;
        String binaryName = safeBinaryDisplayName(commandPrefix.get(0));
        boolean succeeded = false;

        try {
            List<String> command = buildCommand(inputFile, outputFile, spec);
            long startNanos = System.nanoTime();
            long deadlineNanos = startNanos + timeout.toNanos();

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(false);
            process = pb.start();
            closeQuietly(process.getOutputStream());

            final Process runningProcess = process;
            ByteArrayOutputStream stdoutTail = new ByteArrayOutputStream();
            ByteArrayOutputStream stderrTail = new ByteArrayOutputStream();

            pumps = Executors.newFixedThreadPool(2, runnable -> {
                Thread t = new Thread(runnable, "homepage-ffmpeg-pump-" + THREAD_SEQ.incrementAndGet());
                t.setDaemon(true);
                return t;
            });

            stdoutFuture = pumps.submit(() -> drainBounded(runningProcess.getInputStream(), stdoutTail));
            stderrFuture = pumps.submit(() -> drainBounded(runningProcess.getErrorStream(), stderrTail));

            long remainingNanos = deadlineNanos - System.nanoTime();
            boolean finished = remainingNanos > 0L && process.waitFor(remainingNanos, TimeUnit.NANOSECONDS);
            if (!finished) {
                terminateProcessTree(process);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                log.warn("Homepage ffmpeg video preparation timed out (binary={}, timeoutMs={}, elapsedMs={}, stderrBytes={})",
                        binaryName, timeout.toMillis(), elapsedMs, stderrTail.size());
                throw new HomepageVideoPrepareTimeoutException(
                        "Quá thời gian chuẩn hóa video trên máy chủ. Hãy chọn đoạn video ngắn hơn hoặc nén sẵn tệp MP4 trên thiết bị.",
                        timeout.toMillis(),
                        elapsedMs
                );
            }

            long drainWaitNanos = Math.max(
                    TimeUnit.MILLISECONDS.toNanos(DRAIN_FLOOR_MILLIS),
                    deadlineNanos - System.nanoTime()
            );
            try {
                stdoutFuture.get(drainWaitNanos, TimeUnit.NANOSECONDS);
                stderrFuture.get(Math.max(TimeUnit.MILLISECONDS.toNanos(DRAIN_FLOOR_MILLIS), deadlineNanos - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException ex) {
                terminateProcessTree(process);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                log.warn("Homepage ffmpeg drain timed out (binary={}, timeoutMs={}, elapsedMs={})",
                        binaryName, timeout.toMillis(), elapsedMs);
                throw new HomepageVideoPrepareTimeoutException(
                        "Quá thời gian hoàn tất chuẩn hóa video trên máy chủ. Vui lòng thử lại với đoạn video ngắn hơn.",
                        timeout.toMillis(),
                        elapsedMs
                );
            } catch (ExecutionException ex) {
                throw new HomepageVideoPrepareUnavailableException(
                        "Không thể hoàn tất quá trình chuẩn hóa video trên máy chủ.",
                        ex.getCause()
                );
            }

            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            if (process.exitValue() != 0) {
                log.warn("Homepage ffmpeg video preparation failed (binary={}, exitCode={}, elapsedMs={}, stderrBytes={})",
                        binaryName, process.exitValue(), elapsedMs, stderrTail.size());
                throw new IllegalArgumentException(
                        "Không thể chuẩn hóa tệp video này. Vui lòng kiểm tra lại định dạng tệp nguồn hoặc chọn tệp MP4 khác."
                );
            }

            if (!Files.exists(outputFile) || Files.size(outputFile) <= 0L) {
                throw new IllegalArgumentException("Quá trình chuẩn hóa không tạo ra tệp video MP4 hợp lệ.");
            }

            log.info("Homepage decorative video preparation completed (binary={}, target={}x{}, duration={}s, elapsedMs={}, outBytes={})",
                    binaryName, spec.targetWidth(), spec.targetHeight(),
                    String.format(Locale.ROOT, "%.2f", spec.trimDurationSeconds()),
                    elapsedMs, Files.size(outputFile));
            succeeded = true;
        } catch (IllegalArgumentException
                 | HomepageVideoPrepareTimeoutException
                 | HomepageVideoPrepareBusyException
                 | HomepageVideoPrepareUnavailableException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            if (process != null) {
                terminateProcessTree(process);
            }
            Thread.currentThread().interrupt();
            log.warn("Homepage ffmpeg video preparation interrupted (binary={})", binaryName);
            throw new HomepageVideoPrepareUnavailableException(
                    "Quá trình chuẩn hóa video trên máy chủ bị gián đoạn. Vui lòng thử lại.",
                    ex
            );
        } catch (IOException ex) {
            log.error("Failed to invoke ffmpeg for Homepage decorative video preparation (binary={}): {}",
                    binaryName, ex.getMessage());
            throw new HomepageVideoPrepareUnavailableException(
                    "Dịch vụ chuẩn hóa video (FFmpeg) hiện không khả dụng trên máy chủ.",
                    ex
            );
        } finally {
            if (process != null) {
                if (process.isAlive()) {
                    terminateProcessTree(process);
                }
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
                closeQuietly(process.getOutputStream());
            }
            if (stdoutFuture != null) {
                stdoutFuture.cancel(true);
            }
            if (stderrFuture != null) {
                stderrFuture.cancel(true);
            }
            if (pumps != null) {
                pumps.shutdownNow();
                awaitShutdownPreservingInterrupt(pumps);
            }
            if (!succeeded) {
                deleteQuietly(outputFile);
            }
            concurrencyLimiter.release();
        }
    }

    List<String> buildCommand(Path inputFile, Path outputFile, VideoPrepareSpec spec) {
        String filter = String.format(
                Locale.ROOT,
                "crop=%d:%d:%d:%d,scale=%d:%d:flags=lanczos",
                spec.cropWidth(), spec.cropHeight(), spec.cropX(), spec.cropY(),
                spec.targetWidth(), spec.targetHeight()
        );
        long maxRateKbps = Math.min(8_000L, Math.round(spec.targetVideoBitrateKbps() * 1.2d));
        long bufSizeKbps = Math.min(16_000L, maxRateKbps * 2L);

        List<String> cmd = new ArrayList<>(commandPrefix.size() + 34);
        cmd.addAll(commandPrefix);
        cmd.add("-y");
        cmd.add("-nostdin");
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        if (spec.trimStartSeconds() > 0.0d) {
            cmd.add("-ss");
            cmd.add(String.format(Locale.ROOT, "%.3f", spec.trimStartSeconds()));
        }
        cmd.add("-i");
        cmd.add(inputFile.toAbsolutePath().toString());
        cmd.add("-t");
        cmd.add(String.format(Locale.ROOT, "%.3f", spec.trimDurationSeconds()));
        cmd.add("-map");
        cmd.add("0:v:0");
        cmd.add("-an");
        cmd.add("-sn");
        cmd.add("-dn");
        cmd.add("-vf");
        cmd.add(filter);
        cmd.add("-c:v");
        cmd.add("libx264");
        cmd.add("-preset");
        cmd.add("veryfast");
        cmd.add("-pix_fmt");
        cmd.add("yuv420p");
        cmd.add("-b:v");
        cmd.add(spec.targetVideoBitrateKbps() + "k");
        cmd.add("-maxrate");
        cmd.add(maxRateKbps + "k");
        cmd.add("-bufsize");
        cmd.add(bufSizeKbps + "k");
        cmd.add("-movflags");
        cmd.add("+faststart");
        cmd.add("-threads");
        cmd.add(String.valueOf(ffmpegThreads));
        cmd.add(outputFile.toAbsolutePath().toString());
        return cmd;
    }

    private static void drainBounded(InputStream stream, ByteArrayOutputStream out) {
        try (InputStream in = stream) {
            byte[] buf = new byte[BUFFER_SIZE];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0 && out.size() < MAX_STREAM_CAPTURE_BYTES) {
                    int writable = Math.min(n, MAX_STREAM_CAPTURE_BYTES - out.size());
                    out.write(buf, 0, writable);
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void terminateProcessTree(Process process) {
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
        }
        process.destroyForcibly();
        boolean wasInterrupted = Thread.interrupted();
        try {
            process.waitFor(TERMINATION_GRACE_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            wasInterrupted = true;
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static void awaitShutdownPreservingInterrupt(ExecutorService executor) {
        boolean wasInterrupted = Thread.interrupted();
        try {
            executor.awaitTermination(PUMP_SHUTDOWN_WAIT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            wasInterrupted = true;
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static String safeBinaryDisplayName(String rawBinary) {
        if (rawBinary == null || rawBinary.isBlank()) {
            return "ffmpeg";
        }
        String trimmed = rawBinary.trim();
        int slash = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
        return slash >= 0 && slash < trimmed.length() - 1 ? trimmed.substring(slash + 1) : trimmed;
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }

    private static void deleteQuietly(Path path) {
        if (path != null) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException ignored) {
            }
        }
    }
}
