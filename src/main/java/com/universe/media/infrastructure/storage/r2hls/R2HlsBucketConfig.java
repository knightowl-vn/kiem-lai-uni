package com.universe.media.infrastructure.storage.r2hls;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;

/**
 * Validated immutable configuration value object for a single Cloudflare R2 HLS bucket
 * ({@code PUBLIC_HLS} or {@code PRIVATE_HLS}) used by {@link R2HlsBucketClient} and
 * {@link HybridR2HlsStorageProperties}.
 */
public final class R2HlsBucketConfig {

    public static final long DEFAULT_MAX_ARTIFACT_SIZE_BYTES = 64L * 1024L * 1024L; // 64 MiB
    public static final int DEFAULT_MAX_CONCURRENT_UPLOADS = 4;
    public static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 30;
    public static final int DEFAULT_TOTAL_ATTEMPT_TIMEOUT_SECONDS = 120;
    public static final int DEFAULT_UPLOAD_STAGE_TIMEOUT_SECONDS = 900; // 15 minutes per multi-artifact stage
    public static final int MAX_REQUEST_TIMEOUT_SECONDS = 600;
    public static final int MAX_TOTAL_ATTEMPT_TIMEOUT_SECONDS = 3600;
    public static final int MAX_UPLOAD_STAGE_TIMEOUT_SECONDS = 14400; // 4 hours upper safety bound
    public static final int DEFAULT_MAX_RETRIES = 3;
    public static final int DEFAULT_MAX_VERIFICATION_COUNT = 5000;

    private final String bucket;
    private final String endpoint;
    private final String accessKeyId;
    private final String secretAccessKey;
    private final String region;
    private final int maxConcurrentUploads;
    private final Duration requestTimeout;
    private final Duration totalAttemptTimeout;
    private final Duration uploadStageTimeout;
    private final int maxRetries;
    private final long maxArtifactSizeBytes;
    private final int maxVerificationCount;
    private final boolean requireFullSegmentIntegrityVerification;

    public R2HlsBucketConfig(
            String bucket,
            String endpoint,
            String accessKeyId,
            String secretAccessKey,
            String region,
            int maxConcurrentUploads,
            int requestTimeoutSeconds,
            int totalAttemptTimeoutSeconds,
            int uploadStageTimeoutSeconds,
            int maxRetries,
            long maxArtifactSizeBytes,
            int maxVerificationCount,
            boolean requireFullSegmentIntegrityVerification
    ) {
        this.bucket = HlsPackageKeyValidator.validateBucketName(requireNonBlank(bucket, "bucket"));
        this.endpoint = validateEndpoint(endpoint);
        this.accessKeyId = requireNonBlank(accessKeyId, "access-key-id");
        this.secretAccessKey = requireNonBlank(secretAccessKey, "secret-access-key");
        this.region = (region == null || region.isBlank()) ? "auto" : region.trim();
        this.requireFullSegmentIntegrityVerification = requireFullSegmentIntegrityVerification;

        if (maxConcurrentUploads < 1 || maxConcurrentUploads > 16) {
            throw new IllegalStateException("maxConcurrentUploads must be between 1 and 16, got: " + maxConcurrentUploads);
        }
        this.maxConcurrentUploads = maxConcurrentUploads;

        if (requestTimeoutSeconds < 1 || requestTimeoutSeconds > MAX_REQUEST_TIMEOUT_SECONDS) {
            throw new IllegalStateException("requestTimeoutSeconds must be between 1 and " + MAX_REQUEST_TIMEOUT_SECONDS + ", got: " + requestTimeoutSeconds);
        }
        this.requestTimeout = Duration.ofSeconds(requestTimeoutSeconds);

        if (totalAttemptTimeoutSeconds < requestTimeoutSeconds || totalAttemptTimeoutSeconds > MAX_TOTAL_ATTEMPT_TIMEOUT_SECONDS) {
            throw new IllegalStateException("totalAttemptTimeoutSeconds must be >= requestTimeoutSeconds and <= " + MAX_TOTAL_ATTEMPT_TIMEOUT_SECONDS + ", got: " + totalAttemptTimeoutSeconds);
        }
        this.totalAttemptTimeout = Duration.ofSeconds(totalAttemptTimeoutSeconds);

        if (uploadStageTimeoutSeconds < totalAttemptTimeoutSeconds || uploadStageTimeoutSeconds > MAX_UPLOAD_STAGE_TIMEOUT_SECONDS) {
            throw new IllegalStateException(
                    "uploadStageTimeoutSeconds must be >= totalAttemptTimeoutSeconds and <= "
                            + MAX_UPLOAD_STAGE_TIMEOUT_SECONDS + ", got: " + uploadStageTimeoutSeconds
            );
        }
        this.uploadStageTimeout = Duration.ofSeconds(uploadStageTimeoutSeconds);

        if (maxRetries < 0 || maxRetries > 10) {
            throw new IllegalStateException("maxRetries must be between 0 and 10, got: " + maxRetries);
        }
        this.maxRetries = maxRetries;

        if (maxArtifactSizeBytes < 1024L || maxArtifactSizeBytes > 256L * 1024L * 1024L) {
            throw new IllegalStateException("maxArtifactSizeBytes must be between 1KB and 256MB, got: " + maxArtifactSizeBytes);
        }
        this.maxArtifactSizeBytes = maxArtifactSizeBytes;

        if (maxVerificationCount < 4 || maxVerificationCount > 50000) {
            throw new IllegalStateException("maxVerificationCount must be between 4 and 50000, got: " + maxVerificationCount);
        }
        this.maxVerificationCount = maxVerificationCount;
    }

    private static String requireNonBlank(String value, String propertyName) {
        if (value == null || value.trim().isBlank()) {
            throw new IllegalStateException("Cloudflare R2 HLS configuration [" + propertyName
                    + "] must not be blank when R2 HLS storage provider is active.");
        }
        return value.trim();
    }

    private static String validateEndpoint(String endpoint) {
        String trimmed = requireNonBlank(endpoint, "endpoint");
        try {
            URI uri = URI.create(trimmed);
            if (!uri.isAbsolute() || uri.getScheme() == null) {
                throw new IllegalStateException("Cloudflare R2 HLS endpoint must be an absolute URI: " + trimmed);
            }
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"https".equals(scheme)) {
                throw new IllegalStateException("Cloudflare R2 HLS endpoint must use HTTPS scheme, got: " + scheme);
            }
            if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
                throw new IllegalStateException("Cloudflare R2 HLS endpoint must not contain user-info credentials");
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                throw new IllegalStateException("Cloudflare R2 HLS endpoint must contain a valid host: " + trimmed);
            }
            if (uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalStateException("Cloudflare R2 HLS endpoint must not contain query or fragment parameters");
            }
            return trimmed;
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Cloudflare R2 HLS endpoint is not a valid URI: " + trimmed, e);
        }
    }

    public String bucket() {
        return bucket;
    }

    public String endpoint() {
        return endpoint;
    }

    public String accessKeyId() {
        return accessKeyId;
    }

    public String secretAccessKey() {
        return secretAccessKey;
    }

    public String region() {
        return region;
    }

    public int maxConcurrentUploads() {
        return maxConcurrentUploads;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    public Duration totalAttemptTimeout() {
        return totalAttemptTimeout;
    }

    public Duration uploadStageTimeout() {
        return uploadStageTimeout;
    }

    public int maxRetries() {
        return maxRetries;
    }

    public long maxArtifactSizeBytes() {
        return maxArtifactSizeBytes;
    }

    public int maxVerificationCount() {
        return maxVerificationCount;
    }

    public boolean requireFullSegmentIntegrityVerification() {
        return requireFullSegmentIntegrityVerification;
    }

    @Override
    public String toString() {
        return "R2HlsBucketConfig{"
                + "bucket='" + bucket + '\''
                + ", endpoint='" + endpoint + '\''
                + ", accessKeyId='[REDACTED]'"
                + ", secretAccessKey='[REDACTED]'"
                + ", region='" + region + '\''
                + ", maxConcurrentUploads=" + maxConcurrentUploads
                + ", requestTimeout=" + requestTimeout
                + ", totalAttemptTimeout=" + totalAttemptTimeout
                + ", uploadStageTimeout=" + uploadStageTimeout
                + ", maxRetries=" + maxRetries
                + ", maxArtifactSizeBytes=" + maxArtifactSizeBytes
                + ", maxVerificationCount=" + maxVerificationCount
                + ", requireFullSegmentIntegrityVerification=" + requireFullSegmentIntegrityVerification
                + '}';
    }
}
