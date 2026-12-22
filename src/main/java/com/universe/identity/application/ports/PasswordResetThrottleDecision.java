package com.universe.identity.application.ports;

import java.util.Objects;

/**
 * Decision returned by {@link PasswordResetThrottlePort}.
 */
public record PasswordResetThrottleDecision(
        boolean allowed,
        long retryAfterSeconds,
        Reason reason
) {

    public enum Reason {
        ALLOWED,
        IP_BURST_LIMITED,
        EMAIL_COOLDOWN,
        EMAIL_WINDOW_LIMITED
    }

    public PasswordResetThrottleDecision {
        Objects.requireNonNull(reason, "reason must not be null");
        if (retryAfterSeconds < 0L) {
            throw new IllegalArgumentException("retryAfterSeconds must not be negative");
        }
    }

    public static PasswordResetThrottleDecision allow() {
        return new PasswordResetThrottleDecision(true, 0L, Reason.ALLOWED);
    }

    public static PasswordResetThrottleDecision deny(Reason reason, long retryAfterSeconds) {
        if (reason == Reason.ALLOWED) {
            throw new IllegalArgumentException("Denied decision must use a non-ALLOWED reason");
        }
        return new PasswordResetThrottleDecision(false, Math.max(1L, retryAfterSeconds), reason);
    }
}
