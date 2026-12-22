package com.universe.identity.application.password;

/**
 * Thrown strictly BEFORE user lookup when an account-agnostic client-IP burst limit is exceeded.
 */
public class PasswordResetRateLimitedException extends RuntimeException {

    private final long retryAfterSeconds;

    public PasswordResetRateLimitedException(String message, long retryAfterSeconds) {
        super(message);
        this.retryAfterSeconds = Math.max(1L, retryAfterSeconds);
    }

    public long getRetryAfterSeconds() {
        return retryAfterSeconds;
    }
}
