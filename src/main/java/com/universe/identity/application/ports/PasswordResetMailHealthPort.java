package com.universe.identity.application.ports;

import java.time.Instant;

/**
 * Account-agnostic provider-wide SMTP availability gate (circuit breaker).
 * Evaluated strictly before user lookup so provider outages never create an enumeration oracle.
 *
 * <p>Single-flight recovery probes carry a monotonic positive {@code probeGeneration} ownership token.
 * Only the current active probe generation can complete, fail, or release a {@link State#PROBING} window,
 * preventing stale or unrelated worker callbacks from clobbering newer health state.
 */
public interface PasswordResetMailHealthPort {

    long NO_PROBE_GENERATION = 0L;

    enum State {
        HEALTHY,
        UNAVAILABLE,
        PROBING
    }

    record Snapshot(
            State state,
            int consecutiveFailures,
            PasswordResetEmailFailureCategory lastFailureCategory,
            Instant openUntil,
            long activeProbeGeneration
    ) {
        public Snapshot(
                State state,
                int consecutiveFailures,
                PasswordResetEmailFailureCategory lastFailureCategory,
                Instant openUntil
        ) {
            this(state, consecutiveFailures, lastFailureCategory, openUntil, NO_PROBE_GENERATION);
        }
    }

    record AvailabilityPermit(
            boolean available,
            boolean probeClaimed,
            long probeGeneration
    ) {
        public static AvailabilityPermit allowed() {
            return new AvailabilityPermit(true, false, NO_PROBE_GENERATION);
        }

        public static AvailabilityPermit probeAllowed(long probeGeneration) {
            if (probeGeneration <= NO_PROBE_GENERATION) {
                throw new IllegalArgumentException("probeGeneration must be positive");
            }
            return new AvailabilityPermit(true, true, probeGeneration);
        }

        public static AvailabilityPermit unavailable() {
            return new AvailabilityPermit(false, false, NO_PROBE_GENERATION);
        }
    }

    /**
     * Checks whether recovery mail delivery is currently permitted to accept a request.
     * May atomically transition an expired UNAVAILABLE window to single-flight PROBING
     * with a fresh monotonic {@code probeGeneration}.
     */
    AvailabilityPermit tryAcquireAvailability(Instant now);

    /**
     * Releases an unused single-flight probe permit ONLY if {@code probeGeneration} matches
     * the currently active probe generation. Non-probe ({@code 0}) and stale generations are no-ops.
     */
    void releaseUnusedProbe(long probeGeneration, Instant now);

    /**
     * Records a successful SMTP handoff. When {@code probeGeneration > 0}, transitions
     * {@code PROBING -> HEALTHY} strictly if {@code probeGeneration} matches the active probe.
     */
    void recordSuccess(long probeGeneration, Instant now);

    default void recordSuccess(Instant now) {
        recordSuccess(NO_PROBE_GENERATION, now);
    }

    /**
     * Records a provider-wide SMTP failure. When {@code probeGeneration > 0}, re-opens
     * {@code PROBING -> UNAVAILABLE} strictly if {@code probeGeneration} matches the active probe.
     */
    void recordProviderFailure(long probeGeneration, PasswordResetEmailFailureCategory category, Instant now);

    default void recordProviderFailure(PasswordResetEmailFailureCategory category, Instant now) {
        recordProviderFailure(NO_PROBE_GENERATION, category, now);
    }

    Snapshot getSnapshot();
}
