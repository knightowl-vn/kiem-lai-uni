package com.universe.media.infrastructure.hls;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Validated eligibility and resource-budget policy for bounded {@code hls-src-*.mp4.part}
 * local recovery (MS-08 HLS-2B3C3B1).
 *
 * <p>Operational limits are strictly conservative guardrails and never authorize deletion
 * without verified cross-process ownership release, identity stability, and atomic directory support.
 */
public record HlsSourcePartCleanupPolicy(
        Duration minOrphanAge,
        int maxCandidatesPerRun,
        int maxDeletionsPerRun,
        Duration maxExecutionDuration
) {

    public static final Duration DEFAULT_MIN_ORPHAN_AGE = Duration.ofHours(24);
    public static final Duration MAX_MIN_ORPHAN_AGE = Duration.ofDays(365);
    public static final int DEFAULT_MAX_CANDIDATES_PER_RUN = 100;
    public static final int DEFAULT_MAX_DELETIONS_PER_RUN = 25;
    public static final int MAX_CONFIGURABLE_LIMIT = 1_000;
    public static final Duration DEFAULT_MAX_EXECUTION_DURATION = Duration.ofSeconds(10);
    public static final Duration MAX_CONFIGURABLE_EXECUTION_DURATION = Duration.ofSeconds(60);
    private static final Duration MAX_NEGATIVE_MTIME_SKEW = Duration.ofSeconds(5);

    public enum TimestampAssessment {
        ELIGIBLE,
        TOO_RECENT,
        FUTURE_OR_MISSING_TIMESTAMP,
        INCONSISTENT_TIMESTAMPS
    }

    public HlsSourcePartCleanupPolicy {
        if (minOrphanAge == null || minOrphanAge.isNegative() || minOrphanAge.isZero()
                || minOrphanAge.compareTo(MAX_MIN_ORPHAN_AGE) > 0) {
            throw new IllegalArgumentException(
                    "minOrphanAge must be strictly positive and at most " + MAX_MIN_ORPHAN_AGE
                            + ", got: " + minOrphanAge
            );
        }
        if (maxCandidatesPerRun < 1 || maxCandidatesPerRun > MAX_CONFIGURABLE_LIMIT) {
            throw new IllegalArgumentException(
                    "maxCandidatesPerRun must be between 1 and " + MAX_CONFIGURABLE_LIMIT
                            + ", got: " + maxCandidatesPerRun
            );
        }
        if (maxDeletionsPerRun < 0 || maxDeletionsPerRun > maxCandidatesPerRun) {
            throw new IllegalArgumentException(
                    "maxDeletionsPerRun (" + maxDeletionsPerRun
                            + ") must be between 0 and maxCandidatesPerRun (" + maxCandidatesPerRun + ")."
            );
        }
        if (maxExecutionDuration == null || maxExecutionDuration.isNegative() || maxExecutionDuration.isZero()
                || maxExecutionDuration.compareTo(MAX_CONFIGURABLE_EXECUTION_DURATION) > 0) {
            throw new IllegalArgumentException(
                    "maxExecutionDuration must be strictly positive and at most "
                            + MAX_CONFIGURABLE_EXECUTION_DURATION + ", got: " + maxExecutionDuration
            );
        }
    }

    public static HlsSourcePartCleanupPolicy defaults() {
        return new HlsSourcePartCleanupPolicy(
                DEFAULT_MIN_ORPHAN_AGE,
                DEFAULT_MAX_CANDIDATES_PER_RUN,
                DEFAULT_MAX_DELETIONS_PER_RUN,
                DEFAULT_MAX_EXECUTION_DURATION
        );
    }

    /**
     * Overflow-safe cutoff instant {@code now - minOrphanAge}.
     */
    public Instant computeCutoff(Instant now) {
        Objects.requireNonNull(now, "now cannot be null.");
        long minSecondsBeforeEpoch = Instant.MIN.getEpochSecond();
        if (now.getEpochSecond() - minOrphanAge.getSeconds() <= minSecondsBeforeEpoch) {
            return Instant.MIN;
        }
        return now.minus(minOrphanAge);
    }

    /**
     * Evaluates both marker {@code acquiredAt} and target {@code targetLastModifiedAt} against
     * {@code now} and {@code computeCutoff(now)}, failing closed on missing, future, or inconsistent timestamps.
     */
    public TimestampAssessment evaluateTimestamps(
            Instant now,
            Instant markerAcquiredAt,
            Instant targetLastModifiedAt
    ) {
        Objects.requireNonNull(now, "now cannot be null.");
        if (markerAcquiredAt == null || targetLastModifiedAt == null) {
            return TimestampAssessment.FUTURE_OR_MISSING_TIMESTAMP;
        }
        if (markerAcquiredAt.isAfter(now) || targetLastModifiedAt.isAfter(now)) {
            return TimestampAssessment.FUTURE_OR_MISSING_TIMESTAMP;
        }
        Instant earliestConsistentMtime = safeMinus(markerAcquiredAt, MAX_NEGATIVE_MTIME_SKEW);
        if (targetLastModifiedAt.isBefore(earliestConsistentMtime)) {
            return TimestampAssessment.INCONSISTENT_TIMESTAMPS;
        }
        Instant cutoff = computeCutoff(now);
        if (markerAcquiredAt.isAfter(cutoff) || targetLastModifiedAt.isAfter(cutoff)) {
            return TimestampAssessment.TOO_RECENT;
        }
        return TimestampAssessment.ELIGIBLE;
    }

    private static Instant safeMinus(Instant instant, Duration delta) {
        if (instant.getEpochSecond() - delta.getSeconds() <= Instant.MIN.getEpochSecond()) {
            return Instant.MIN;
        }
        return instant.minus(delta);
    }
}
