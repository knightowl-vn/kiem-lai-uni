package com.universe.media.application.hls;

import java.time.Duration;
import java.util.Objects;

/**
 * Bounded shutdown outcome reporting whether all active physical tasks terminated cleanly within grace (MS-08 HLS-2B3B2).
 */
public record HlsWorkerShutdownResult(
        boolean safelyDrained,
        int remainingActiveTaskCount,
        Duration elapsedDuration
) {

    public HlsWorkerShutdownResult {
        if (remainingActiveTaskCount < 0) {
            throw new IllegalArgumentException("remainingActiveTaskCount cannot be negative.");
        }
        Objects.requireNonNull(elapsedDuration, "elapsedDuration cannot be null.");
        if (elapsedDuration.isNegative()) {
            elapsedDuration = Duration.ZERO;
        }
    }
}
