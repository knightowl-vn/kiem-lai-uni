package com.universe.media.application.hls;

import java.time.Duration;
import java.util.Objects;

/**
 * Validated backoff and scheduling policy for {@link HlsPackagingWorkerScheduler} (MS-08 HLS-2B3C1).
 *
 * <p>Enforces bounded positive delays, overflow-safe exponential idle backoff, and bounded jitter
 * so empty queues do not generate fixed high-frequency DB polling storms.
 */
public record HlsWorkerSchedulingPolicy(
        Duration idleBaseInterval,
        Duration idleMaxInterval,
        Duration workFollowUpDelay,
        Duration errorBackoffInterval,
        double idleJitterFraction
) {

    public static final Duration MIN_IDLE_BASE_INTERVAL = Duration.ofSeconds(5);
    public static final Duration MAX_IDLE_INTERVAL = Duration.ofHours(1);
    public static final Duration MAX_WORK_FOLLOW_UP_DELAY = Duration.ofMinutes(5);
    public static final Duration MAX_ERROR_BACKOFF_INTERVAL = Duration.ofHours(1);

    public static final Duration DEFAULT_IDLE_BASE_INTERVAL = Duration.ofSeconds(10);
    public static final Duration DEFAULT_IDLE_MAX_INTERVAL = Duration.ofSeconds(60);
    public static final Duration DEFAULT_WORK_FOLLOW_UP_DELAY = Duration.ofMillis(500);
    public static final Duration DEFAULT_ERROR_BACKOFF_INTERVAL = Duration.ofSeconds(30);
    public static final double DEFAULT_IDLE_JITTER_FRACTION = 0.15d;
    public static final double MAX_IDLE_JITTER_FRACTION = 0.50d;

    public HlsWorkerSchedulingPolicy {
        idleBaseInterval = requirePositive("idleBaseInterval", idleBaseInterval);
        idleMaxInterval = requirePositive("idleMaxInterval", idleMaxInterval);
        workFollowUpDelay = requirePositive("workFollowUpDelay", workFollowUpDelay);
        errorBackoffInterval = requirePositive("errorBackoffInterval", errorBackoffInterval);

        if (idleBaseInterval.compareTo(MIN_IDLE_BASE_INTERVAL) < 0) {
            throw new IllegalArgumentException(
                    "idleBaseInterval (" + idleBaseInterval + ") must be >= " + MIN_IDLE_BASE_INTERVAL + "."
            );
        }
        if (idleBaseInterval.compareTo(MAX_IDLE_INTERVAL) > 0) {
            throw new IllegalArgumentException(
                    "idleBaseInterval (" + idleBaseInterval + ") must be <= " + MAX_IDLE_INTERVAL + "."
            );
        }
        if (idleMaxInterval.compareTo(idleBaseInterval) < 0) {
            throw new IllegalArgumentException(
                    "idleMaxInterval (" + idleMaxInterval + ") must be >= idleBaseInterval (" + idleBaseInterval + ")."
            );
        }
        if (idleMaxInterval.compareTo(MAX_IDLE_INTERVAL) > 0) {
            throw new IllegalArgumentException(
                    "idleMaxInterval (" + idleMaxInterval + ") must be <= " + MAX_IDLE_INTERVAL + "."
            );
        }
        if (workFollowUpDelay.compareTo(MAX_WORK_FOLLOW_UP_DELAY) > 0) {
            throw new IllegalArgumentException(
                    "workFollowUpDelay (" + workFollowUpDelay + ") must be <= " + MAX_WORK_FOLLOW_UP_DELAY + "."
            );
        }
        if (errorBackoffInterval.compareTo(MAX_ERROR_BACKOFF_INTERVAL) > 0) {
            throw new IllegalArgumentException(
                    "errorBackoffInterval (" + errorBackoffInterval + ") must be <= " + MAX_ERROR_BACKOFF_INTERVAL + "."
            );
        }
        if (Double.isNaN(idleJitterFraction)
                || Double.isInfinite(idleJitterFraction)
                || idleJitterFraction < 0.0d
                || idleJitterFraction > MAX_IDLE_JITTER_FRACTION) {
            throw new IllegalArgumentException(
                    "idleJitterFraction must be between 0.0 and " + MAX_IDLE_JITTER_FRACTION + ", got: " + idleJitterFraction
            );
        }
    }

    public HlsWorkerSchedulingPolicy(
            Duration idleBaseInterval,
            Duration idleMaxInterval,
            Duration workFollowUpDelay,
            Duration errorBackoffInterval
    ) {
        this(
                idleBaseInterval,
                idleMaxInterval,
                workFollowUpDelay,
                errorBackoffInterval,
                DEFAULT_IDLE_JITTER_FRACTION
        );
    }

    public static HlsWorkerSchedulingPolicy defaults() {
        return new HlsWorkerSchedulingPolicy(
                DEFAULT_IDLE_BASE_INTERVAL,
                DEFAULT_IDLE_MAX_INTERVAL,
                DEFAULT_WORK_FOLLOW_UP_DELAY,
                DEFAULT_ERROR_BACKOFF_INTERVAL,
                DEFAULT_IDLE_JITTER_FRACTION
        );
    }

    /**
     * Computes the overflow-safe exponential idle backoff capped cleanly in
     * {@code [idleBaseInterval, idleMaxInterval]} with bounded jitter.
     *
     * @param consecutiveIdleCount 1-based consecutive idle tick count
     * @param jitterSample01 uniform sample clamped defensively into {@code [0.0, 1.0]} (0.5 yields zero delta)
     */
    public Duration computeIdleDelay(int consecutiveIdleCount, double jitterSample01) {
        int step = Math.max(1, consecutiveIdleCount);
        int shift = Math.min(step - 1, 30);
        long baseNanos = idleBaseInterval.toNanos();
        long maxNanos = idleMaxInterval.toNanos();

        long expNanos;
        try {
            long multiplier = 1L << shift;
            expNanos = Math.min(maxNanos, Math.multiplyExact(baseNanos, multiplier));
        } catch (ArithmeticException overflow) {
            expNanos = maxNanos;
        }
        expNanos = Math.max(baseNanos, Math.min(maxNanos, expNanos));

        if (idleJitterFraction == 0.0d || baseNanos >= maxNanos) {
            return Duration.ofNanos(expNanos);
        }

        double safeSample = Double.isNaN(jitterSample01) ? 0.5d : Math.max(0.0d, Math.min(1.0d, jitterSample01));
        double centered = (safeSample * 2.0d) - 1.0d; // [-1.0, +1.0]
        double maxDeltaDouble = Math.floor(expNanos * idleJitterFraction);
        long maxDeltaNanos = maxDeltaDouble >= Long.MAX_VALUE ? (expNanos / 2L) : (long) maxDeltaDouble;
        long signedDelta = Math.round(centered * maxDeltaNanos);

        return Duration.ofNanos(addClamped(expNanos, signedDelta, baseNanos, maxNanos));
    }

    public Duration admissionBackoffDelay() {
        return idleBaseInterval;
    }

    public Duration staleRetryDelay() {
        return idleBaseInterval.compareTo(errorBackoffInterval) <= 0 ? idleBaseInterval : errorBackoffInterval;
    }

    private static long addClamped(long base, long delta, long minBound, long maxBound) {
        long candidate;
        if (delta > 0L && base > Long.MAX_VALUE - delta) {
            candidate = maxBound;
        } else if (delta < 0L && base < Long.MIN_VALUE - delta) {
            candidate = minBound;
        } else {
            candidate = base + delta;
        }
        if (candidate < minBound) {
            return minBound;
        }
        return Math.min(candidate, maxBound);
    }

    private static Duration requirePositive(String name, Duration d) {
        Objects.requireNonNull(d, name + " cannot be null.");
        if (d.isNegative() || d.isZero()) {
            throw new IllegalArgumentException(name + " must be strictly positive, got: " + d);
        }
        return d;
    }
}
