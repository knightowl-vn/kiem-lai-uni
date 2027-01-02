package com.universe.media.application.hls;

import com.universe.media.application.exceptions.HlsStorageAuthorizationException;
import com.universe.shared.time.ClockPort;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Bounded in-memory R2 storage-health circuit breaker preventing a shared R2 authorization error
 * (401/403) or sustained infrastructure outage from cascading across and failing every queued
 * episode in {@code media_video_packaging_jobs} (F-06).
 *
 * <p>Uses the existing persistent MySQL queue — introduces zero secondary queues or background
 * threads. When OPEN, {@link RunOneHlsPackagingJobUseCase#runOnce()} returns
 * {@link HlsWorkerRuntimeStatus#OPERATIONAL_BLOCKED} before claiming new jobs, leaving queued
 * episodes untouched in {@code PENDING}. Once the bounded cooldown expires (HALF-OPEN), an
 * optional {@link StorageReadinessProbe} verifies storage readiness BEFORE claiming another
 * queued episode so persistent R2 401/403 or outages never consume unrelated pending jobs across
 * cooldown cycles.
 */
public final class HlsStorageHealthGate {

    /**
     * Bounded, non-transactional storage readiness probe executed strictly when transitioning out
     * of an expired OPEN cooldown before claiming the next queued episode.
     */
    @FunctionalInterface
    public interface StorageReadinessProbe {
        void verifyStorageReady();
    }

    public static final int DEFAULT_TRANSIENT_FAILURE_THRESHOLD = 3;
    public static final Duration DEFAULT_AUTH_COOLDOWN = Duration.ofMinutes(5);
    public static final Duration DEFAULT_MAX_AUTH_COOLDOWN = Duration.ofMinutes(15);
    public static final Duration DEFAULT_TRANSIENT_COOLDOWN = Duration.ofMinutes(2);
    public static final Duration DEFAULT_MAX_TRANSIENT_COOLDOWN = Duration.ofMinutes(10);

    private final ClockPort clockPort;
    private final int transientFailureThreshold;
    private final Duration baseAuthCooldown;
    private final Duration maxAuthCooldown;
    private final Duration baseTransientCooldown;
    private final Duration maxTransientCooldown;

    private int consecutiveAuthFailures = 0;
    private int consecutiveTransientFailures = 0;
    private Instant blockedUntil = null;
    private Instant lastVerifiedHealthyAt = null;
    private String lastReason = null;
    private boolean recoveryProbeInProgress = false;

    public HlsStorageHealthGate(ClockPort clockPort) {
        this(
                clockPort,
                DEFAULT_TRANSIENT_FAILURE_THRESHOLD,
                DEFAULT_AUTH_COOLDOWN,
                DEFAULT_MAX_AUTH_COOLDOWN,
                DEFAULT_TRANSIENT_COOLDOWN,
                DEFAULT_MAX_TRANSIENT_COOLDOWN
        );
    }

    public HlsStorageHealthGate(
            ClockPort clockPort,
            int transientFailureThreshold,
            Duration baseAuthCooldown,
            Duration maxAuthCooldown,
            Duration baseTransientCooldown,
            Duration maxTransientCooldown
    ) {
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        if (transientFailureThreshold < 1) {
            throw new IllegalArgumentException("transientFailureThreshold must be >= 1.");
        }
        this.transientFailureThreshold = transientFailureThreshold;
        this.baseAuthCooldown = requirePositive(baseAuthCooldown, "baseAuthCooldown");
        this.maxAuthCooldown = requirePositive(maxAuthCooldown, "maxAuthCooldown");
        this.baseTransientCooldown = requirePositive(baseTransientCooldown, "baseTransientCooldown");
        this.maxTransientCooldown = requirePositive(maxTransientCooldown, "maxTransientCooldown");
    }

    /**
     * Checks whether storage health gating is currently blocking new job claims without running a
     * probe. Prefer {@link #checkGateOrProbeRecovery(StorageReadinessProbe)} on worker loops so
     * expired cooldowns verify R2 readiness before claiming another queued episode.
     */
    public synchronized Optional<String> blockedReason() {
        Instant now = clockPort.now();
        if (blockedUntil != null && now.isBefore(blockedUntil)) {
            long remainingSeconds = Math.max(1L, Duration.between(now, blockedUntil).toSeconds());
            return Optional.of(
                    "R2 storage health gate OPEN (" + remainingSeconds + "s remaining): "
                            + (lastReason != null ? lastReason : "Recent R2 storage outage or authorization failure.")
            );
        }
        return Optional.empty();
    }

    /**
     * Evaluates gate state before claiming a queued episode:
     * <ul>
     *   <li>CLOSED ({@code blockedUntil == null}): returns {@link Optional#empty()} with zero probe overhead.</li>
     *   <li>OPEN ({@code now < blockedUntil}): returns blocked reason immediately.</li>
     *   <li>HALF-OPEN ({@code now >= blockedUntil}): if {@code recoveryProbeOrNull} is supplied, executes a
     *       single bounded readiness probe strictly outside the monitor lock. Only on probe success does the
     *       gate close and permit claiming a queued job; on persistent 401/403 or outage, re-opens the gate
     *       with bounded backoff without claiming or failing any queued episode.</li>
     * </ul>
     */
    public Optional<String> checkGateOrProbeRecovery(StorageReadinessProbe recoveryProbeOrNull) {
        synchronized (this) {
            if (blockedUntil == null) {
                return Optional.empty();
            }
            Instant now = clockPort.now();
            if (now.isBefore(blockedUntil)) {
                long remainingSeconds = Math.max(1L, Duration.between(now, blockedUntil).toSeconds());
                return Optional.of(
                        "R2 storage health gate OPEN (" + remainingSeconds + "s remaining): "
                                + (lastReason != null ? lastReason : "Recent R2 storage outage or authorization failure.")
                );
            }
            if (recoveryProbeOrNull == null) {
                return Optional.empty();
            }
            if (recoveryProbeInProgress) {
                return Optional.of("R2 storage health gate HALF-OPEN: bounded storage recovery probe already in progress.");
            }
            recoveryProbeInProgress = true;
        }

        try {
            recoveryProbeOrNull.verifyStorageReady();
            recordSuccess();
            return Optional.empty();
        } catch (HlsStorageAuthorizationException authEx) {
            recordAuthorizationFailure(authEx.getMessage());
            return Optional.of(
                    "R2 storage health gate RE-OPENED (readiness probe authorization failure): "
                            + sanitize(authEx.getMessage(), "R2 authorization/configuration failure")
            );
        } catch (RuntimeException ex) {
            recordRecoveryProbeTransientFailure(ex.getMessage());
            return Optional.of(
                    "R2 storage health gate RE-OPENED (readiness probe failure): "
                            + sanitize(ex.getMessage(), "R2 storage readiness probe failed")
            );
        } finally {
            synchronized (this) {
                recoveryProbeInProgress = false;
            }
        }
    }

    public synchronized boolean isOpen() {
        return blockedReason().isPresent();
    }

    public record StorageHealthSnapshot(
            boolean open,
            String reason,
            Instant blockedUntil,
            Instant lastVerifiedHealthyAt
    ) {
        public StorageHealthSnapshot(boolean open, String reason, Instant blockedUntil) {
            this(open, reason, blockedUntil, null);
        }
    }

    public synchronized StorageHealthSnapshot snapshot() {
        Instant now = clockPort.now();
        if (blockedUntil != null && now.isBefore(blockedUntil)) {
            return new StorageHealthSnapshot(
                    true,
                    lastReason != null ? lastReason : "R2 storage health gate OPEN.",
                    blockedUntil,
                    lastVerifiedHealthyAt
            );
        }
        return new StorageHealthSnapshot(false, null, null, lastVerifiedHealthyAt);
    }

    public synchronized void recordSuccess() {
        consecutiveAuthFailures = 0;
        consecutiveTransientFailures = 0;
        blockedUntil = null;
        lastReason = null;
        lastVerifiedHealthyAt = clockPort.now();
    }

    /**
     * Immediately opens the gate after an R2 authorization/configuration failure (401/403/NoSuchBucket)
     * so remaining queued episodes are preserved in {@code PENDING} instead of being failed one by one.
     */
    public synchronized void recordAuthorizationFailure(String reason) {
        consecutiveAuthFailures = Math.min(consecutiveAuthFailures + 1, 10);
        consecutiveTransientFailures = 0;
        Duration cooldown = boundedBackoff(baseAuthCooldown, maxAuthCooldown, consecutiveAuthFailures - 1);
        blockedUntil = clockPort.now().plus(cooldown);
        lastReason = sanitize(reason, "R2 authorization/configuration failure");
    }

    /**
     * Records a transient R2 outage (connection error, timeout, 5xx). Opens the gate once
     * {@code transientFailureThreshold} consecutive storage outages occur.
     */
    public synchronized void recordTransientOutage(String reason) {
        consecutiveTransientFailures++;
        if (consecutiveTransientFailures >= transientFailureThreshold) {
            int exponent = Math.min(consecutiveTransientFailures - transientFailureThreshold, 6);
            Duration cooldown = boundedBackoff(baseTransientCooldown, maxTransientCooldown, exponent);
            blockedUntil = clockPort.now().plus(cooldown);
            lastReason = sanitize(reason, "Repeated R2 storage outage");
        }
    }

    private synchronized void recordRecoveryProbeTransientFailure(String reason) {
        consecutiveTransientFailures = Math.max(transientFailureThreshold, consecutiveTransientFailures + 1);
        int exponent = Math.min(consecutiveTransientFailures - transientFailureThreshold, 6);
        Duration cooldown = boundedBackoff(baseTransientCooldown, maxTransientCooldown, exponent);
        blockedUntil = clockPort.now().plus(cooldown);
        lastReason = sanitize(reason, "R2 storage readiness probe failed");
    }

    public synchronized void reset() {
        consecutiveAuthFailures = 0;
        consecutiveTransientFailures = 0;
        blockedUntil = null;
        lastReason = null;
        lastVerifiedHealthyAt = null;
    }

    private static Duration boundedBackoff(Duration base, Duration max, int exponent) {
        long multiplier = 1L << Math.max(0, Math.min(exponent, 6));
        long millis;
        try {
            millis = Math.multiplyExact(base.toMillis(), multiplier);
        } catch (ArithmeticException overflow) {
            millis = max.toMillis();
        }
        return Duration.ofMillis(Math.min(millis, max.toMillis()));
    }

    private static Duration requirePositive(Duration value, String name) {
        Objects.requireNonNull(value, name + " cannot be null.");
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + " must be strictly positive.");
        }
        return value;
    }

    private static String sanitize(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String trimmed = raw.trim();
        return trimmed.length() > 240 ? trimmed.substring(0, 240) : trimmed;
    }
}
