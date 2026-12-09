package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.StorageProviderId;

import java.time.Duration;
import java.util.Objects;

/**
 * Validated runtime policy governing bounded concurrency, lease/heartbeat timing, wall-clock budgets,
 * and shutdown grace for {@link RunOneHlsPackagingJobUseCase} (MS-08 HLS-2B3B2).
 */
public record HlsWorkerRuntimePolicy(
        String workerId,
        int maxConcurrentJobs,
        Duration leaseDuration,
        Duration heartbeatInterval,
        Duration leaseSafetyMargin,
        Duration maxAttemptDuration,
        Duration shutdownGrace,
        StorageProviderId outputProviderId,
        String outputBucketName,
        int segmentDurationSeconds,
        MediaVideoPackagingMode packagingMode,
        HlsWorkerSourceLocalityFilter sourceLocalityFilter
) {

    public static final int MAX_CONCURRENT_JOBS = 4;

    public HlsWorkerRuntimePolicy {
        workerId = HlsWorkerIdentity.validate(workerId);
        if (maxConcurrentJobs < 1 || maxConcurrentJobs > MAX_CONCURRENT_JOBS) {
            throw new IllegalArgumentException(
                    "maxConcurrentJobs must be between 1 and " + MAX_CONCURRENT_JOBS + ", got: " + maxConcurrentJobs
            );
        }
        leaseDuration = requirePositive("leaseDuration", leaseDuration);
        heartbeatInterval = requirePositive("heartbeatInterval", heartbeatInterval);
        if (heartbeatInterval.compareTo(leaseDuration) >= 0) {
            throw new IllegalArgumentException(
                    "heartbeatInterval (" + heartbeatInterval + ") must be strictly shorter than leaseDuration (" + leaseDuration + ")."
            );
        }
        Objects.requireNonNull(leaseSafetyMargin, "leaseSafetyMargin cannot be null.");
        if (leaseSafetyMargin.isNegative() || leaseSafetyMargin.compareTo(leaseDuration) >= 0) {
            throw new IllegalArgumentException(
                    "leaseSafetyMargin (" + leaseSafetyMargin + ") must be >= 0 and < leaseDuration (" + leaseDuration + ")."
            );
        }
        maxAttemptDuration = requirePositive("maxAttemptDuration", maxAttemptDuration);
        shutdownGrace = requirePositive("shutdownGrace", shutdownGrace);
        Objects.requireNonNull(outputProviderId, "outputProviderId cannot be null.");
        HlsPackageKeyValidator.validateRequiredProvider(outputProviderId);
        outputBucketName = HlsPackageKeyValidator.validateBucketName(outputBucketName);
        if (segmentDurationSeconds < MediaVideoHlsPackage.MIN_SEGMENT_DURATION_SECONDS
                || segmentDurationSeconds > MediaVideoHlsPackage.MAX_SEGMENT_DURATION_SECONDS) {
            throw new IllegalArgumentException(
                    "segmentDurationSeconds must be between "
                            + MediaVideoHlsPackage.MIN_SEGMENT_DURATION_SECONDS + " and "
                            + MediaVideoHlsPackage.MAX_SEGMENT_DURATION_SECONDS + ", got: " + segmentDurationSeconds
            );
        }
        Objects.requireNonNull(packagingMode, "packagingMode cannot be null.");
        Objects.requireNonNull(sourceLocalityFilter, "sourceLocalityFilter cannot be null.");
    }

    /**
     * Backward-compatible constructor defaulting {@code packagingMode} to {@link MediaVideoPackagingMode#LEGACY}
     * and {@code sourceLocalityFilter} to {@link HlsWorkerSourceLocalityFilter#any()}.
     */
    public HlsWorkerRuntimePolicy(
            String workerId,
            int maxConcurrentJobs,
            Duration leaseDuration,
            Duration heartbeatInterval,
            Duration leaseSafetyMargin,
            Duration maxAttemptDuration,
            Duration shutdownGrace,
            StorageProviderId outputProviderId,
            String outputBucketName,
            int segmentDurationSeconds
    ) {
        this(
                workerId,
                maxConcurrentJobs,
                leaseDuration,
                heartbeatInterval,
                leaseSafetyMargin,
                maxAttemptDuration,
                shutdownGrace,
                outputProviderId,
                outputBucketName,
                segmentDurationSeconds,
                MediaVideoPackagingMode.LEGACY,
                HlsWorkerSourceLocalityFilter.any()
        );
    }

    /**
     * Backward-compatible constructor defaulting {@code sourceLocalityFilter} to
     * {@link HlsWorkerSourceLocalityFilter#any()}.
     */
    public HlsWorkerRuntimePolicy(
            String workerId,
            int maxConcurrentJobs,
            Duration leaseDuration,
            Duration heartbeatInterval,
            Duration leaseSafetyMargin,
            Duration maxAttemptDuration,
            Duration shutdownGrace,
            StorageProviderId outputProviderId,
            String outputBucketName,
            int segmentDurationSeconds,
            MediaVideoPackagingMode packagingMode
    ) {
        this(
                workerId,
                maxConcurrentJobs,
                leaseDuration,
                heartbeatInterval,
                leaseSafetyMargin,
                maxAttemptDuration,
                shutdownGrace,
                outputProviderId,
                outputBucketName,
                segmentDurationSeconds,
                packagingMode,
                HlsWorkerSourceLocalityFilter.any()
        );
    }

    public static Duration recommendedSafetyMargin(Duration leaseDuration, Duration heartbeatInterval) {
        Objects.requireNonNull(leaseDuration, "leaseDuration cannot be null.");
        Objects.requireNonNull(heartbeatInterval, "heartbeatInterval cannot be null.");
        long halfBeatMillis = Math.max(1L, heartbeatInterval.toMillis() / 2L);
        long oneSixthLeaseMillis = Math.max(1L, leaseDuration.toMillis() / 6L);
        return Duration.ofMillis(Math.min(halfBeatMillis, oneSixthLeaseMillis));
    }

    private static Duration requirePositive(String name, Duration d) {
        Objects.requireNonNull(d, name + " cannot be null.");
        if (d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException(name + " must be strictly positive, got: " + d);
        }
        return d;
    }
}
