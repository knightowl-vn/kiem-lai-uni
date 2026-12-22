package com.universe.identity.application.password;

import java.time.Instant;
import java.util.Objects;

/**
 * Aggregate non-sensitive summary of a bounded password-reset token cleanup run.
 */
public record PasswordResetTokenCleanupResult(
        Instant cutoff,
        int batchesExecuted,
        int totalSelected,
        int totalDeleted,
        boolean reachedBatchCap,
        boolean interrupted
) {

    public PasswordResetTokenCleanupResult {
        Objects.requireNonNull(cutoff, "cutoff must not be null");
        if (batchesExecuted < 0 || totalSelected < 0 || totalDeleted < 0) {
            throw new IllegalArgumentException("Cleanup counts must not be negative");
        }
    }
}
