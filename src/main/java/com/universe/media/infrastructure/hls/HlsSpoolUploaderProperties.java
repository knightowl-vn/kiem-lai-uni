package com.universe.media.infrastructure.hls;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Validated dormant rollout properties for bounded concurrent HLS spool uploading (CP06-D / Corrective01).
 *
 * <p>Disabled by default ({@code media.hls.packaging.streaming-spool.enabled=false}) so existing
 * batch encode-then-upload behavior remains unchanged until explicitly opted in.
 *
 * <p><strong>Honest Scratch Accounting (R5):</strong> {@code hardSpoolCapBytes} is an
 * <em>overload-abort threshold</em>, not a guaranteed hard physical disk upper bound. Because FFmpeg
 * writes open {@code .tmp} segments asynchronously between scanner ticks, momentary on-disk scratch
 * usage may overshoot {@code hardSpoolCapBytes} by in-flight segment bytes plus pending files until
 * FFmpeg terminates cleanly.
 *
 * <p><strong>Early Public Visibility Policy (R6):</strong> Streaming spool uploads Stage 1 binary
 * fMP4 chunks to {@code PUBLIC_HLS} during encoding (before the post-encode LF-02 source stability
 * barrier runs). Withholding {@code playlist.m3u8} / {@code master.m3u8} prevents ordinary
 * manifest-based playback, but does <em>not</em> establish access control over objects already
 * stored in a public bucket (random or compact UUID paths are not authentication). For Local-First
 * sources requiring LF-02 stability verification, streaming spool stays fail-closed to batch
 * encode-then-upload unless the owner explicitly sets
 * {@code media.hls.packaging.streaming-spool.allow-pre-lf02-public-binary-upload=true}.
 *
 * <p><strong>Bounded Verification Windows (R3):</strong> Every finalized media segment is verified
 * in bounded per-tier {@code ffprobe} windows ({@code verificationWindowSegments} /
 * {@code verificationWindowMaxBytes}) anchored to the tier's original {@code init*.mp4} before
 * upload and eviction, providing full-package media verification equivalence without retaining a
 * complete generated HLS package on local disk.
 */
@Component
public class HlsSpoolUploaderProperties {

    public static final int DEFAULT_MAX_PENDING_SEGMENTS = 32;
    public static final long DEFAULT_MAX_SPOOL_BYTES = 512L * 1024L * 1024L;
    public static final long DEFAULT_HARD_SPOOL_CAP_BYTES = 1024L * 1024L * 1024L;
    public static final int DEFAULT_MAX_IN_FLIGHT_UPLOADS = 4;
    public static final long DEFAULT_POLL_INTERVAL_MS = 250L;
    public static final int DEFAULT_MAX_UPLOAD_RETRIES = 3;
    public static final int DEFAULT_VERIFICATION_WINDOW_SEGMENTS = 8;
    public static final long DEFAULT_VERIFICATION_WINDOW_MAX_BYTES = 64L * 1024L * 1024L;

    private final boolean enabled;
    private final int maxPendingSegments;
    private final long maxSpoolBytes;
    private final long hardSpoolCapBytes;
    private final int maxInFlightUploads;
    private final long pollIntervalMs;
    private final int maxUploadRetries;
    private final boolean allowPreLf02PublicBinaryUpload;
    private final int verificationWindowSegments;
    private final long verificationWindowMaxBytes;

    public HlsSpoolUploaderProperties(
            boolean enabled,
            int maxPendingSegments,
            long maxSpoolBytes,
            long hardSpoolCapBytes,
            int maxInFlightUploads,
            long pollIntervalMs,
            int maxUploadRetries
    ) {
        this(
                enabled,
                maxPendingSegments,
                maxSpoolBytes,
                hardSpoolCapBytes,
                maxInFlightUploads,
                pollIntervalMs,
                maxUploadRetries,
                false,
                DEFAULT_VERIFICATION_WINDOW_SEGMENTS,
                Math.min(DEFAULT_VERIFICATION_WINDOW_MAX_BYTES, maxSpoolBytes)
        );
    }

    public HlsSpoolUploaderProperties(
            boolean enabled,
            int maxPendingSegments,
            long maxSpoolBytes,
            long hardSpoolCapBytes,
            int maxInFlightUploads,
            long pollIntervalMs,
            int maxUploadRetries,
            boolean allowPreLf02PublicBinaryUpload
    ) {
        this(
                enabled,
                maxPendingSegments,
                maxSpoolBytes,
                hardSpoolCapBytes,
                maxInFlightUploads,
                pollIntervalMs,
                maxUploadRetries,
                allowPreLf02PublicBinaryUpload,
                DEFAULT_VERIFICATION_WINDOW_SEGMENTS,
                Math.min(DEFAULT_VERIFICATION_WINDOW_MAX_BYTES, maxSpoolBytes)
        );
    }

    @Autowired
    public HlsSpoolUploaderProperties(
            @Value("${media.hls.packaging.streaming-spool.enabled:false}") boolean enabled,
            @Value("${media.hls.packaging.streaming-spool.max-pending-segments:32}") int maxPendingSegments,
            @Value("${media.hls.packaging.streaming-spool.max-spool-bytes:536870912}") long maxSpoolBytes,
            @Value("${media.hls.packaging.streaming-spool.hard-spool-cap-bytes:1073741824}") long hardSpoolCapBytes,
            @Value("${media.hls.packaging.streaming-spool.max-in-flight-uploads:4}") int maxInFlightUploads,
            @Value("${media.hls.packaging.streaming-spool.poll-interval-ms:250}") long pollIntervalMs,
            @Value("${media.hls.packaging.streaming-spool.max-upload-retries:3}") int maxUploadRetries,
            @Value("${media.hls.packaging.streaming-spool.allow-pre-lf02-public-binary-upload:false}") boolean allowPreLf02PublicBinaryUpload,
            @Value("${media.hls.packaging.streaming-spool.verification-window-segments:8}") int verificationWindowSegments,
            @Value("${media.hls.packaging.streaming-spool.verification-window-max-bytes:67108864}") long verificationWindowMaxBytes
    ) {
        if (maxPendingSegments < 2 || maxPendingSegments > 1024) {
            throw new IllegalArgumentException("maxPendingSegments must be in 2..1024, got: " + maxPendingSegments);
        }
        if (maxSpoolBytes < 1024L * 1024L) {
            throw new IllegalArgumentException("maxSpoolBytes must be >= 1 MiB, got: " + maxSpoolBytes);
        }
        if (hardSpoolCapBytes < maxSpoolBytes) {
            throw new IllegalArgumentException(
                    "hardSpoolCapBytes (" + hardSpoolCapBytes + ") must be >= maxSpoolBytes (" + maxSpoolBytes + ")."
            );
        }
        if (maxInFlightUploads < 1 || maxInFlightUploads > 16) {
            throw new IllegalArgumentException("maxInFlightUploads must be in 1..16, got: " + maxInFlightUploads);
        }
        if (pollIntervalMs < 20L || pollIntervalMs > 5_000L) {
            throw new IllegalArgumentException("pollIntervalMs must be in 20..5000, got: " + pollIntervalMs);
        }
        if (maxUploadRetries < 0 || maxUploadRetries > 10) {
            throw new IllegalArgumentException("maxUploadRetries must be in 0..10, got: " + maxUploadRetries);
        }
        if (verificationWindowSegments < 1 || verificationWindowSegments > 64) {
            throw new IllegalArgumentException(
                    "verificationWindowSegments must be in 1..64, got: " + verificationWindowSegments
            );
        }
        if (verificationWindowMaxBytes < 256L * 1024L || verificationWindowMaxBytes > maxSpoolBytes) {
            throw new IllegalArgumentException(
                    "verificationWindowMaxBytes (" + verificationWindowMaxBytes
                            + ") must be in [256 KiB, maxSpoolBytes=" + maxSpoolBytes + "]."
            );
        }
        this.enabled = enabled;
        this.maxPendingSegments = maxPendingSegments;
        this.maxSpoolBytes = maxSpoolBytes;
        this.hardSpoolCapBytes = hardSpoolCapBytes;
        this.maxInFlightUploads = maxInFlightUploads;
        this.pollIntervalMs = pollIntervalMs;
        this.maxUploadRetries = maxUploadRetries;
        this.allowPreLf02PublicBinaryUpload = allowPreLf02PublicBinaryUpload;
        this.verificationWindowSegments = verificationWindowSegments;
        this.verificationWindowMaxBytes = verificationWindowMaxBytes;
    }

    public static HlsSpoolUploaderProperties disabledDefaults() {
        return new HlsSpoolUploaderProperties(
                false,
                DEFAULT_MAX_PENDING_SEGMENTS,
                DEFAULT_MAX_SPOOL_BYTES,
                DEFAULT_HARD_SPOOL_CAP_BYTES,
                DEFAULT_MAX_IN_FLIGHT_UPLOADS,
                DEFAULT_POLL_INTERVAL_MS,
                DEFAULT_MAX_UPLOAD_RETRIES,
                false,
                DEFAULT_VERIFICATION_WINDOW_SEGMENTS,
                DEFAULT_VERIFICATION_WINDOW_MAX_BYTES
        );
    }

    public boolean enabled() {
        return enabled;
    }

    public int maxPendingSegments() {
        return maxPendingSegments;
    }

    public long maxSpoolBytes() {
        return maxSpoolBytes;
    }

    public long hardSpoolCapBytes() {
        return hardSpoolCapBytes;
    }

    public int maxInFlightUploads() {
        return maxInFlightUploads;
    }

    public long pollIntervalMs() {
        return pollIntervalMs;
    }

    public int maxUploadRetries() {
        return maxUploadRetries;
    }

    public boolean allowPreLf02PublicBinaryUpload() {
        return allowPreLf02PublicBinaryUpload;
    }

    public int verificationWindowSegments() {
        return verificationWindowSegments;
    }

    public long verificationWindowMaxBytes() {
        return verificationWindowMaxBytes;
    }
}
