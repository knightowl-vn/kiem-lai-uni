package com.universe.identity.application.ports;

/**
 * Outcome of one bounded password-reset token cleanup batch execution.
 */
public record PasswordResetTokenCleanupBatchResult(
        int selectedCount,
        int deletedCount
) {

    public PasswordResetTokenCleanupBatchResult {
        if (selectedCount < 0) {
            throw new IllegalArgumentException("selectedCount must not be negative");
        }
        if (deletedCount < 0) {
            throw new IllegalArgumentException("deletedCount must not be negative");
        }
    }
}
