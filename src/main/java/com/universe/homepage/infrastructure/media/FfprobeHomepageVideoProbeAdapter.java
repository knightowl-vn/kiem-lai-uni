package com.universe.homepage.infrastructure.media;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Bounded FFprobe adapter inspecting uploaded decorative Homepage MP4 files without shell interpolation
 * (UIUX-HOME06C.2B V2 / CLOSE01 F01).
 *
 * <p>Enforces the configured deadline across the complete subprocess lifecycle, concurrently draining
 * bounded stdout and stderr streams to prevent pipe-buffer deadlocks and blocking-read timeout bypasses.
 */
@Component
public class FfprobeHomepageVideoProbeAdapter implements HomepageVideoProbePort {

    private static final Logger log = LoggerFactory.getLogger(FfprobeHomepageVideoProbeAdapter.class);
    static final int MAX_STDOUT_BYTES = 256 * 1024;
    private static final int MAX_STDERR_BYTES = 8 * 1024;
    private static final int BUFFER_SIZE = 4096;
    private static final long TERMINATION_GRACE_MILLIS = 1500L;
    private static final long DRAIN_FLOOR_MILLIS = 1000L;
    private static final long PUMP_SHUTDOWN_WAIT_MILLIS = 250L;
    static final long DEFAULT_TIMEOUT_SECONDS = 30L;
    static final long MAX_TIMEOUT_SECONDS = 60L;
    private static final AtomicInteger THREAD_SEQ = new AtomicInteger();

    private final List<String> commandPrefix;
    private final Duration timeout;
    private final ObjectMapper objectMapper;

    @Autowired
    public FfprobeHomepageVideoProbeAdapter(
            @Value("${homepage.video.ffprobe-path:${media.hls.packaging.ffprobe-path:ffprobe}}") String ffprobePath,
            @Value("${homepage.video.ffprobe-timeout-seconds:30}") long timeoutSeconds,
            ObjectMapper objectMapper
    ) {
        this(
                List.of((ffprobePath == null || ffprobePath.isBlank()) ? "ffprobe" : ffprobePath.trim()),
                Duration.ofSeconds(Math.max(2L, Math.min(timeoutSeconds, MAX_TIMEOUT_SECONDS))),
                objectMapper
        );
    }

    FfprobeHomepageVideoProbeAdapter(
            List<String> commandPrefix,
            Duration timeout,
            ObjectMapper objectMapper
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
        this.commandPrefix = copy;
        this.timeout = timeout;
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    public HomepageVideoProbeMetadata probe(Path mp4File) {
        Objects.requireNonNull(mp4File, "mp4File must not be null");
        List<String> command = new ArrayList<>(commandPrefix.size() + 8);
        command.addAll(commandPrefix);
        command.add("-v");
        command.add("error");
        command.add("-hide_banner");
        command.add("-print_format");
        command.add("json");
        command.add("-show_format");
        command.add("-show_streams");
        command.add(mp4File.toAbsolutePath().toString());

        Process process = null;
        ExecutorService pumps = null;
        Future<?> stdoutFuture = null;
        Future<?> stderrFuture = null;
        String binaryName = safeBinaryDisplayName(commandPrefix.get(0));

        try {
            long startNanos = System.nanoTime();
            long deadlineNanos = startNanos + timeout.toNanos();

            ProcessBuilder pb = new ProcessBuilder(command);
            pb.redirectErrorStream(false);
            process = pb.start();
            long afterStartNanos = System.nanoTime();

            // Close stdin immediately so the child cannot stall awaiting interactive input.
            closeQuietly(process.getOutputStream());

            final Process runningProcess = process;
            ByteArrayOutputStream stdoutBuffer = new ByteArrayOutputStream();
            ByteArrayOutputStream stderrTail = new ByteArrayOutputStream();
            AtomicBoolean stdoutOverflow = new AtomicBoolean(false);
            AtomicReference<IOException> stdoutError = new AtomicReference<>();

            pumps = Executors.newFixedThreadPool(2, runnable -> {
                Thread t = new Thread(runnable, "homepage-ffprobe-pump-" + THREAD_SEQ.incrementAndGet());
                t.setDaemon(true);
                return t;
            });

            stdoutFuture = pumps.submit(() -> drainStdoutBounded(runningProcess, stdoutBuffer, stdoutOverflow, stdoutError));
            stderrFuture = pumps.submit(() -> drainStderrBounded(runningProcess, stderrTail));

            long remainingNanos = deadlineNanos - System.nanoTime();
            boolean finished = remainingNanos > 0L && process.waitFor(remainingNanos, TimeUnit.NANOSECONDS);
            long afterWaitNanos = System.nanoTime();
            if (!finished) {
                terminateProcessTree(process);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(afterWaitNanos - startNanos);
                long startMs = TimeUnit.NANOSECONDS.toMillis(afterStartNanos - startNanos);
                if (stdoutOverflow.get()) {
                    log.warn("Homepage ffprobe aborted due to stdout bound overflow (binary={}, elapsedMs={}, startMs={}, stderrBytes={})",
                            binaryName, elapsedMs, startMs, stderrTail.size());
                    throw new IllegalArgumentException("Thông tin siêu dữ liệu video vượt quá giới hạn an toàn.");
                }
                log.warn("Homepage ffprobe subprocess execution timeout (phase={}, binary={}, timeoutMs={}, elapsedMs={}, startMs={}, stdoutBytes={}, stderrBytes={})",
                        TimeoutPhase.SUBPROCESS_EXECUTION, binaryName, timeout.toMillis(), elapsedMs, startMs, stdoutBuffer.size(), stderrTail.size());
                throw new HomepageVideoProbeTimeoutException(
                        "Quá thời gian phân tích tệp video trên máy chủ. Vui lòng thử tải lên lại sau giây lát.",
                        TimeoutPhase.SUBPROCESS_EXECUTION,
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
                long stderrWaitNanos = Math.max(
                        TimeUnit.MILLISECONDS.toNanos(DRAIN_FLOOR_MILLIS),
                        deadlineNanos - System.nanoTime()
                );
                stderrFuture.get(stderrWaitNanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException ex) {
                terminateProcessTree(process);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
                long startMs = TimeUnit.NANOSECONDS.toMillis(afterStartNanos - startNanos);
                long waitMs = TimeUnit.NANOSECONDS.toMillis(afterWaitNanos - afterStartNanos);
                if (stdoutOverflow.get()) {
                    log.warn("Homepage ffprobe drain aborted due to stdout bound overflow (binary={}, elapsedMs={}, stderrBytes={})",
                            binaryName, elapsedMs, stderrTail.size());
                    throw new IllegalArgumentException("Thông tin siêu dữ liệu video vượt quá giới hạn an toàn.");
                }
                log.warn("Homepage ffprobe stream drain timeout (phase={}, binary={}, exitCode={}, timeoutMs={}, elapsedMs={}, startMs={}, waitMs={}, stdoutBytes={}, stderrBytes={})",
                        TimeoutPhase.STREAM_DRAIN, binaryName, process.exitValue(), timeout.toMillis(), elapsedMs, startMs, waitMs, stdoutBuffer.size(), stderrTail.size());
                throw new HomepageVideoProbeTimeoutException(
                        "Quá thời gian đọc kết quả phân tích tệp video trên máy chủ. Vui lòng thử tải lên lại sau giây lát.",
                        TimeoutPhase.STREAM_DRAIN,
                        timeout.toMillis(),
                        elapsedMs
                );
            } catch (ExecutionException ex) {
                throw new HomepageVideoProbeUnavailableException("Không thể hoàn tất quá trình kiểm tra tệp video trên máy chủ.", ex.getCause());
            }

            if (stdoutOverflow.get()) {
                throw new IllegalArgumentException("Thông tin siêu dữ liệu video vượt quá giới hạn an toàn.");
            }

            long totalElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            if (process.exitValue() != 0) {
                log.warn("Homepage ffprobe rejected video candidate (binary={}, exitCode={}, elapsedMs={}, stderrBytes={})",
                        binaryName, process.exitValue(), totalElapsedMs, stderrTail.size());
                throw new IllegalArgumentException("Không thể đọc luồng video MP4 hợp lệ. Vui lòng kiểm tra lại định dạng tệp.");
            }

            if (stdoutError.get() != null) {
                throw new HomepageVideoProbeUnavailableException("Không thể đọc dữ liệu kiểm tra tệp video trên máy chủ.", stdoutError.get());
            }

            if (log.isDebugEnabled()) {
                log.debug("Homepage ffprobe completed cleanly (binary={}, elapsedMs={}, stdoutBytes={}, stderrBytes={})",
                        binaryName, totalElapsedMs, stdoutBuffer.size(), stderrTail.size());
            }
            String json = stdoutBuffer.toString(StandardCharsets.UTF_8);
            return parseFfprobeJson(json);
        } catch (IllegalArgumentException | IllegalStateException
                 | HomepageVideoProbeTimeoutException | HomepageVideoProbeUnavailableException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            if (process != null) {
                terminateProcessTree(process);
            }
            Thread.currentThread().interrupt();
            log.warn("Homepage ffprobe interrupted (binary={})", binaryName);
            throw new HomepageVideoProbeUnavailableException("Quá trình kiểm tra video trên máy chủ bị gián đoạn. Vui lòng thử lại.", ex);
        } catch (IOException ex) {
            log.error("Failed to invoke ffprobe for Homepage decorative video validation (binary={}): {}",
                    binaryName, ex.getMessage());
            throw new HomepageVideoProbeUnavailableException("Dịch vụ kiểm tra định dạng video (FFprobe) hiện không khả dụng trên máy chủ.", ex);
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
        }
    }

    private static void drainStdoutBounded(
            Process process,
            ByteArrayOutputStream out,
            AtomicBoolean overflow,
            AtomicReference<IOException> errorRef
    ) {
        try (InputStream in = process.getInputStream()) {
            byte[] buf = new byte[BUFFER_SIZE];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > MAX_STDOUT_BYTES) {
                    overflow.set(true);
                    terminateProcessTree(process);
                    return;
                }
                out.write(buf, 0, n);
            }
        } catch (IOException ex) {
            if (!overflow.get()) {
                errorRef.set(ex);
            }
        }
    }

    private static void drainStderrBounded(Process process, ByteArrayOutputStream tail) {
        try (InputStream err = process.getErrorStream()) {
            byte[] buf = new byte[BUFFER_SIZE];
            int n;
            while ((n = err.read(buf)) != -1) {
                if (n > 0 && tail.size() < MAX_STDERR_BYTES) {
                    int writable = Math.min(n, MAX_STDERR_BYTES - tail.size());
                    tail.write(buf, 0, writable);
                }
                // Continue draining until EOF so stderr pipe buffers never deadlock the subprocess.
            }
        } catch (IOException ignored) {
            // Stream closed on termination/cleanup.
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
            return "ffprobe";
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

    public HomepageVideoProbeMetadata parseFfprobeJson(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("Không thể đọc thông tin luồng từ tệp video MP4.");
        }
        try {
            JsonNode root = objectMapper.readTree(json);
            JsonNode format = root.path("format");
            JsonNode streams = root.path("streams");

            String formatName = format.path("format_name").asText("");
            double duration = parseDouble(format.path("duration").asText(""), 0.0d);
            long bitRate = parseLong(format.path("bit_rate").asText(""), 0L);

            int videoCount = 0;
            int audioCount = 0;
            String videoCodec = "";
            int width = 0;
            int height = 0;

            if (streams.isArray()) {
                for (JsonNode s : streams) {
                    String codecType = s.path("codec_type").asText("");
                    if ("video".equalsIgnoreCase(codecType)) {
                        // Ignore attached picture thumbnails if any, count real video streams
                        if (s.path("disposition").path("attached_pic").asInt(0) == 1) {
                            continue;
                        }
                        videoCount++;
                        if (videoCount == 1) {
                            videoCodec = s.path("codec_name").asText("");
                            width = s.path("width").asInt(0);
                            height = s.path("height").asInt(0);
                            if (duration <= 0.0d) {
                                duration = parseDouble(s.path("duration").asText(""), 0.0d);
                            }
                            if (bitRate <= 0L) {
                                bitRate = parseLong(s.path("bit_rate").asText(""), 0L);
                            }
                        }
                    } else if ("audio".equalsIgnoreCase(codecType)) {
                        audioCount++;
                    }
                }
            }

            return new HomepageVideoProbeMetadata(
                    formatName,
                    videoCodec,
                    videoCount,
                    audioCount,
                    width,
                    height,
                    duration,
                    bitRate
            );
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Tệp video MP4 không hợp lệ hoặc bị hỏng cấu trúc.", ex);
        }
    }

    private static double parseDouble(String raw, double fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            double v = Double.parseDouble(raw.trim());
            return Double.isFinite(v) ? v : fallback;
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static long parseLong(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}
