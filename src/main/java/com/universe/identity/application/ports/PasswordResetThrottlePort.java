package com.universe.identity.application.ports;

import java.time.Instant;

/**
 * Bounded, thread-safe anti-abuse throttle port for Forgot Password requests.
 * Both client-IP and per-email checks execute strictly before user lookup.
 */
public interface PasswordResetThrottlePort {

    PasswordResetThrottleDecision checkClientIp(String trustedClientIp, Instant now);

    PasswordResetThrottleDecision checkAndRecordEmail(String normalizedEmail, Instant now);
}
