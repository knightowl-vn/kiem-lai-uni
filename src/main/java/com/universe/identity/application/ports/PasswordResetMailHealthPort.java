package com.universe.identity.application.ports;

import java.time.Instant;

/**
 * Account-agnostic provider-wide SMTP availability gate (circuit breaker).
 * Evaluated strictly before user lookup so provider outages never create an enumeration oracle.
 */
public interface PasswordResetMailHealthPort {

    enum State {
        HEALTHY,
        UNAVAILABLE,
        PROBING
    }

    record Snapshot(
            State state,
            int consecutiveFailures,
            PasswordResetEmailFailureCategory lastFailureCategory,
            Instant openUntil
    ) {
    }

    record AvailabilityPermit(
            boolean available,
            boolean probeClaimed
    ) {
        public static AvailabilityPermit allowed() {
            return new AvailabilityPermit(true, false);
        }

        public static AvailabilityPermit probeAllowed() {
            return new AvailabilityPermit(true, true);
        }

        public static AvailabilityPermit unavailable() {
            return new AvailabilityPermit(false, false);
        }
    }

    /**
     * Checks whether recovery mail delivery is currently permitted to accept a request.
     * May atomically transition an expired UNAVAILABLE window to single-flight PROBING.
     */
    AvailabilityPermit tryAcquireAvailability(Instant now);

    /**
     * Releases an unused single-flight probe permit when a request does not reach SMTP
     * (e.g., nonexistent email, per-email cooldown suppression, or stale task drop).
     */
    void releaseUnusedProbe(Instant now);

    void recordSuccess(Instant now);

    void recordProviderFailure(PasswordResetEmailFailureCategory category, Instant now);

    Snapshot getSnapshot();
}
