package com.universe.homepage.infrastructure.media;

import com.universe.homepage.application.ports.HomepageVideoPosterPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
 * Bounded FFmpeg single-frame poster extractor for Homepage decorative MP4 videos
 * (UIUX-HOME06C.2C-CLOSE05-MASTER).
 *
 * <p>Extracts a single JPEG still frame via fast input seek ({@code -ss} before {@code -i}, {@code -frames:v 1})
 * without transcoding the full video, preserving aspect ratio without upscaling, and avoiding blank/black
 * intro frames via small bounded deterministic candidate sampling when no explicit timestamp is specified.
 */
@Component
public class FfmpegHomepageVideoPosterAdapter implements HomepageVideoPosterPort {

    private static final Logger log = LoggerFactory.getLogger(FfmpegHomepageVideoPosterAdapter.class);
    private static final int DEFAULT_TIMEOUT_SECONDS = 20;
    private static final int MIN_TIMEOUT_SECONDS = 5;
    private static final int MAX_TIMEOUT_SECONDS = 60;
    private static final int MAX_STDERR_BYTES = 64 * 1024;
    private static final long MAX_POSTER_BYTES = 10L * 1024L * 1024L;
    private static final int MAX_POSTER_DIMENSION = 1920;
    private static final long STREAM_DRAIN_MIN_MS = 2_000L;
    private static final double BLANK_LUMA_THRESHOLD = 14.0d;
    private static final double BLANK_STDDEV_THRESHOLD = 6.0d;

    private static final AtomicInteger DRAIN_THREAD_SEQ = new AtomicInteger(1);

    private final boolean enabled;
    private final List<String> commandPrefix;
    private final Duration timeout;
    private final int threads;
    private final Semaphore concurrencyLimiter;

    @Autowired
    public FfmpegHomepageVideoPosterAdapter(
            @Value("${homepage.video.poster.enabled:true}") boolean enabled,
            @Value("${homepage.video.ffmpeg-path:${media.hls.packaging.ffmpeg-path:ffmpeg}}") String ffmpegPath,
            @Value("${homepage.video.poster.timeout-seconds:20}") int timeoutSeconds,
            @Value("${homepage.video.ffmpeg-threads:2}") int threads,
            @Value("${homepage.video.poster.max-concurrent:1}") int maxConcurrent
    ) {
        this(
                enabled,
                List.of((ffmpegPath == null || ffmpegPath.isBlank()) ? "ffmpeg" : ffmpegPath.trim()),
                Duration.ofSeconds(Math.max(MIN_TIMEOUT_SECONDS, Math.min(timeoutSeconds <= 0 ? DEFAULT_TIMEOUT_SECONDS : timeoutSeconds, MAX_TIMEOUT_SECONDS))),
                threads,
                maxConcurrent
        );
    }

    FfmpegHomepageVideoPosterAdapter(
            boolean enabled,
            List<String> commandPrefix,
            Duration timeout,
            int threads,
            int maxConcurrent
    ) {
        this.enabled = enabled;
        this.commandPrefix = List.copyOf(Objects.requireNonNull(commandPrefix, "commandPrefix must not be null"));
        this.timeout = Objects.requireNonNull(timeout, "timeout must not be null");
        this.threads = Math.max(1, Math.min(threads <= 0 ? 2 : threads, 4));
        int boundedConcurrent = Math.max(1, Math.min(maxConcurrent <= 0 ? 1 : maxConcurrent, 2));
        this.concurrencyLimiter = new Semaphore(boundedConcurrent);
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    @Override
    public ExtractedPoster extractPoster(Path videoFile, double videoDurationSeconds, Integer explicitTimestampMs) {
        Objects.requireNonNull(videoFile, "videoFile must not be null");
        if (!enabled) {
            throw new HomepageVideoPosterUnavailableException(
                    "Tính năng tạo ảnh chờ tự động từ video hiện đang tắt trên máy chủ. Bạn có thể tải ảnh chờ thủ công.",
                    null
            );
        }
        if (!concurrencyLimiter.tryAcquire()) {
            throw new HomepageVideoPosterBusyException(
                    "Máy chủ đang trích xuất ảnh chờ cho một video khác. Vui lòng thử lại sau giây lát."
            );
        }

        long overallStartNanos = System.nanoTime();
        long overallDeadlineNanos = overallStartNanos + timeout.toNanos();
        try {
            List<Integer> candidates = computeCandidateTimestampsMs(videoDurationSeconds, explicitTimestampMs);
            CandidateFrame best = null;

            for (int candidateMs : candidates) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(overallDeadlineNanos - System.nanoTime());
                if (remainingMs <= 150L) {
                    if (best != null) {
                        break;
                    }
                    long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - overallStartNanos);
                    throw new HomepageVideoPosterTimeoutException(
                            "Quá thời gian trích xuất ảnh chờ từ video trên máy chủ. Bạn có thể thử tạo lại hoặc chọn ảnh thủ công.",
                            timeout.toMillis(),
                            elapsedMs
                    );
                }

                CandidateFrame frame = extractSingleFrame(videoFile, candidateMs, Duration.ofMillis(remainingMs), overallStartNanos);
                if (explicitTimestampMs != null) {
                    return frame.toExtractedPoster();
                }
                if (best == null || frame.detailScore > best.detailScore) {
                    best = frame;
                }
                if (!frame.looksBlank) {
                    return frame.toExtractedPoster();
                }
            }

            if (best == null) {
                throw new IllegalArgumentException("Không thể trích xuất khung hình hợp lệ từ video này.");
            }
            return best.toExtractedPoster();
        } finally {
            concurrencyLimiter.release();
        }
    }

    static List<Integer> computeCandidateTimestampsMs(double durationSeconds, Integer explicitTimestampMs) {
        double safeDur = (Double.isFinite(durationSeconds) && durationSeconds > 0.0d) ? durationSeconds : 3.0d;
        int maxSafeMs = Math.max(0, (int) Math.floor(Math.max(0.0d, safeDur - 0.1d) * 1000.0d));
        if (explicitTimestampMs != null) {
            int clamped = Math.max(0, Math.min(maxSafeMs, explicitTimestampMs));
            return List.of(clamped);
        }
        if (safeDur <= 1.5d) {
            int single = Math.min(maxSafeMs, Math.max(0, (int) Math.round(safeDur * 250.0d)));
            return List.of(single);
        }
        int c1 = Math.min(maxSafeMs, (int) Math.round(Math.min(1.0d, safeDur * 0.20d) * 1000.0d));
        int c2 = Math.min(maxSafeMs, (int) Math.round(Math.min(2.0d, safeDur * 0.35d) * 1000.0d));
        int c3 = Math.min(maxSafeMs, (int) Math.round(Math.min(0.5d, safeDur * 0.10d) * 1000.0d));
        List<Integer> ordered = new ArrayList<>(3);
        ordered.add(c1);
        if (!ordered.contains(c2)) ordered.add(c2);
        if (!ordered.contains(c3)) ordered.add(c3);
        return ordered;
    }

    List<String> buildCommand(Path videoFile, Path outputFile, int timestampMs) {
        List<String> cmd = new ArrayList<>(commandPrefix);
        cmd.add("-y");
        cmd.add("-nostdin");
        cmd.add("-hide_banner");
        cmd.add("-loglevel");
        cmd.add("error");
        cmd.add("-ss");
        cmd.add(String.format(Locale.ROOT, "%.3f", timestampMs / 1000.0d));
        cmd.add("-i");
        cmd.add(videoFile.toAbsolutePath().toString());
        cmd.add("-frames:v");
        cmd.add("1");
        cmd.add("-an");
        cmd.add("-sn");
        cmd.add("-dn");
        cmd.add("-vf");
        cmd.add("scale='min(" + MAX_POSTER_DIMENSION + ",iw)':'min(" + MAX_POSTER_DIMENSION + ",ih)':force_original_aspect_ratio=decrease");
        cmd.add("-q:v");
        cmd.add("3");
        cmd.add("-threads");
        cmd.add(String.valueOf(threads));
        cmd.add("-f");
        cmd.add("image2");
        cmd.add(outputFile.toAbsolutePath().toString());
        return cmd;
    }

    private CandidateFrame extractSingleFrame(Path videoFile, int timestampMs, Duration stepBudget, long overallStartNanos) {
        Path tempPoster = null;
        Process process = null;
        ExecutorService drainPool = null;
        try {
            tempPoster = Files.createTempFile("homepage-video-poster-", ".jpg");
            List<String> command = buildCommand(videoFile, tempPoster, timestampMs);
            ProcessBuilder pb = new ProcessBuilder(command);
            process = pb.start();
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
            }

            final Process started = process;
            drainPool = Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(r, "homepage-ffmpeg-poster-drain-" + DRAIN_THREAD_SEQ.getAndIncrement());
                t.setDaemon(true);
                return t;
            });
            Future<byte[]> stdoutFuture = drainPool.submit(() -> readBounded(started.getInputStream(), MAX_STDERR_BYTES));
            Future<byte[]> stderrFuture = drainPool.submit(() -> readBounded(started.getErrorStream(), MAX_STDERR_BYTES));

            long stepDeadlineNanos = System.nanoTime() + stepBudget.toNanos();
            boolean finished = process.waitFor(stepBudget.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                destroyTreeForcibly(process);
                cancelQuietly(stdoutFuture);
                cancelQuietly(stderrFuture);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - overallStartNanos);
                log.warn("Homepage video poster extraction timed out (timestampMs={}, timeoutMs={}, elapsedMs={})",
                        timestampMs, timeout.toMillis(), elapsedMs);
                throw new HomepageVideoPosterTimeoutException(
                        "Quá thời gian trích xuất ảnh chờ từ video trên máy chủ. Bạn có thể thử tạo lại hoặc chọn ảnh thủ công.",
                        timeout.toMillis(),
                        elapsedMs
                );
            }

            long drainMs = Math.max(STREAM_DRAIN_MIN_MS, TimeUnit.NANOSECONDS.toMillis(stepDeadlineNanos - System.nanoTime()));
            awaitStream(stdoutFuture, drainMs);
            awaitStream(stderrFuture, drainMs);

            int exitCode = process.exitValue();
            if (exitCode != 0 || !Files.exists(tempPoster) || Files.size(tempPoster) <= 0L) {
                log.warn("Homepage video poster extraction failed (exitCode={}, timestampMs={})", exitCode, timestampMs);
                throw new IllegalArgumentException("Không thể trích xuất khung hình ảnh chờ từ video này.");
            }
            long sizeBytes = Files.size(tempPoster);
            if (sizeBytes > MAX_POSTER_BYTES) {
                throw new IllegalArgumentException("Ảnh chờ trích xuất vượt quá giới hạn dung lượng 10 MB.");
            }

            byte[] bytes = Files.readAllBytes(tempPoster);
            return inspectAndValidateJpeg(bytes, timestampMs);
        } catch (HomepageVideoPosterTimeoutException | HomepageVideoPosterUnavailableException
                 | HomepageVideoPosterBusyException | IllegalArgumentException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            destroyTreeForcibly(process);
            Thread.currentThread().interrupt();
            throw new HomepageVideoPosterUnavailableException("Quá trình trích xuất ảnh chờ bị gián đoạn.", ex);
        } catch (IOException ex) {
            throw new HomepageVideoPosterUnavailableException(
                    "Dịch vụ trích xuất ảnh chờ (FFmpeg) hiện không khả dụng trên máy chủ.",
                    ex
            );
        } finally {
            if (drainPool != null) {
                drainPool.shutdownNow();
            }
            if (process != null && process.isAlive()) {
                destroyTreeForcibly(process);
            }
            if (tempPoster != null) {
                try {
                    Files.deleteIfExists(tempPoster);
                } catch (IOException ignored) {
                }
            }
        }
    }

    static CandidateFrame inspectAndValidateJpeg(byte[] bytes, int timestampMs) throws IOException {
        if (bytes == null || bytes.length < 4
                || (bytes[0] & 0xFF) != 0xFF || (bytes[1] & 0xFF) != 0xD8 || (bytes[2] & 0xFF) != 0xFF) {
            throw new IllegalArgumentException("Khung hình trích xuất không phải ảnh JPEG hợp lệ.");
        }
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
        if (img == null || img.getWidth() <= 0 || img.getHeight() <= 0) {
            throw new IllegalArgumentException("Không thể xác minh kích thước khung hình ảnh chờ trích xuất.");
        }
        int w = img.getWidth();
        int h = img.getHeight();
        // Fast subsampled luminance & variance check (<= 16x16 grid) to avoid near-black/flat intro frames
        int stepX = Math.max(1, w / 16);
        int stepY = Math.max(1, h / 16);
        double sum = 0.0d;
        double sumSq = 0.0d;
        int count = 0;
        for (int y = 0; y < h; y += stepY) {
            for (int x = 0; x < w; x += stepX) {
                int rgb = img.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                double luma = 0.299d * r + 0.587d * g + 0.114d * b;
                sum += luma;
                sumSq += luma * luma;
                count++;
            }
        }
        double mean = count > 0 ? sum / count : 0.0d;
        double variance = count > 0 ? Math.max(0.0d, (sumSq / count) - (mean * mean)) : 0.0d;
        double stdDev = Math.sqrt(variance);
        boolean looksBlank = mean < BLANK_LUMA_THRESHOLD || stdDev < BLANK_STDDEV_THRESHOLD;
        double detailScore = mean * 0.25d + stdDev * 1.5d;
        return new CandidateFrame(bytes, timestampMs, w, h, looksBlank, detailScore);
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = stream.read(buf)) != -1) {
                int toWrite = Math.min(read, Math.max(0, maxBytes - total));
                if (toWrite > 0) {
                    out.write(buf, 0, toWrite);
                    total += toWrite;
                }
            }
            return out.toByteArray();
        }
    }

    private static void awaitStream(Future<byte[]> future, long waitMs) throws InterruptedException {
        try {
            future.get(Math.max(100L, waitMs), TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException ignored) {
            future.cancel(true);
        }
    }

    private static void cancelQuietly(Future<?> future) {
        if (future != null) {
            future.cancel(true);
        }
    }

    private static void destroyTreeForcibly(Process process) {
        if (process == null) return;
        try {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
        } catch (Exception ignored) {
        }
        try {
            process.destroyForcibly();
        } catch (Exception ignored) {
        }
    }

    record CandidateFrame(
            byte[] bytes,
            int timestampMs,
            int width,
            int height,
            boolean looksBlank,
            double detailScore
    ) {
        ExtractedPoster toExtractedPoster() {
            return new ExtractedPoster(bytes, "image/jpeg", "jpg", timestampMs, width, height);
        }
    }
}
