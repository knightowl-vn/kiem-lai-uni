package com.universe.media.application.hls;

import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.shared.time.ClockPort;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Live thread-safe {@link HlsPackagingLeaseGuard} backed by confirmed database heartbeat renewals,
 * safe lease-deadline margin checks, overall attempt deadline, explicit shutdown, and target worker
 * thread interruption (MS-08 HLS-2B3B2).
 *
 * <p><strong>Fencing Guarantees:</strong>
 * <ul>
 *   <li>Only confirmed heartbeat renewals for the exact {@code leaseGeneration} advance
 *       {@code confirmedLeaseExpiresAt} forward.</li>
 *   <li>Once cancelled or terminal, stale generations or subsequent calls never reactivate the guard.</li>
 *   <li>Failed or ambiguous heartbeat calls never advance {@code confirmedLeaseExpiresAt}.</li>
 * </ul>
 */
public final class SupervisedHlsPackagingLeaseGuard implements HlsPackagingLeaseGuard {

    public enum CancellationCause {
        HEARTBEAT_REJECTED,
        LEASE_DEADLINE_EXCEEDED,
        ATTEMPT_TIMEOUT,
        SHUTDOWN_REQUESTED,
        PROCESSING_THREAD_INTERRUPTED
    }

    private final UUID jobId;
    private final String workerId;
    private final long leaseGeneration;
    private final Duration leaseSafetyMargin;
    private final Duration offlineComputationGrace;
    private final ClockPort clockPort;
    private final AtomicReference<Instant> confirmedLeaseExpiresAt;
    private final AtomicBoolean transientDbUnavailable = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean terminalOutcomeReached = new AtomicBoolean(false);
    private final AtomicReference<CancellationCause> cancellationCause = new AtomicReference<>();
    private final AtomicReference<String> cancellationReason = new AtomicReference<>();
    private final AtomicReference<Thread> executionThread = new AtomicReference<>();
    private final AtomicReference<HlsPackagingProgressSnapshot> latestProgress = new AtomicReference<>();
    private final Object threadLifecycleLock = new Object();
    private final Runnable cancellationListener;
    private final Function<String, PhysicalWorkToken> physicalWorkRegistrar;

    public SupervisedHlsPackagingLeaseGuard(
            UUID jobId,
            String workerId,
            long leaseGeneration,
            Instant initialLeaseExpiresAt,
            Duration leaseSafetyMargin,
            ClockPort clockPort
    ) {
        this(jobId, workerId, leaseGeneration, initialLeaseExpiresAt, leaseSafetyMargin, clockPort, null, null, Duration.ZERO);
    }

    public SupervisedHlsPackagingLeaseGuard(
            UUID jobId,
            String workerId,
            long leaseGeneration,
            Instant initialLeaseExpiresAt,
            Duration leaseSafetyMargin,
            ClockPort clockPort,
            Runnable cancellationListener,
            Function<String, PhysicalWorkToken> physicalWorkRegistrar
    ) {
        this(jobId, workerId, leaseGeneration, initialLeaseExpiresAt, leaseSafetyMargin, clockPort,
                cancellationListener, physicalWorkRegistrar, Duration.ZERO);
    }

    public SupervisedHlsPackagingLeaseGuard(
            UUID jobId,
            String workerId,
            long leaseGeneration,
            Instant initialLeaseExpiresAt,
            Duration leaseSafetyMargin,
            ClockPort clockPort,
            Runnable cancellationListener,
            Function<String, PhysicalWorkToken> physicalWorkRegistrar,
            Duration offlineComputationGrace
    ) {
        this.jobId = Objects.requireNonNull(jobId, "jobId cannot be null.");
        this.workerId = HlsWorkerIdentity.validate(workerId);
        if (leaseGeneration < 1L) {
            throw new IllegalArgumentException("leaseGeneration must be >= 1, got: " + leaseGeneration);
        }
        this.leaseGeneration = leaseGeneration;
        Objects.requireNonNull(initialLeaseExpiresAt, "initialLeaseExpiresAt cannot be null.");
        Objects.requireNonNull(leaseSafetyMargin, "leaseSafetyMargin cannot be null.");
        if (leaseSafetyMargin.isNegative()) {
            throw new IllegalArgumentException("leaseSafetyMargin cannot be negative.");
        }
        Duration effectiveOfflineGrace = offlineComputationGrace != null ? offlineComputationGrace : Duration.ZERO;
        if (effectiveOfflineGrace.isNegative()) {
            throw new IllegalArgumentException("offlineComputationGrace cannot be negative.");
        }
        this.leaseSafetyMargin = leaseSafetyMargin;
        this.offlineComputationGrace = effectiveOfflineGrace;
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        this.confirmedLeaseExpiresAt = new AtomicReference<>(initialLeaseExpiresAt);
        this.cancellationListener = cancellationListener;
        this.physicalWorkRegistrar = physicalWorkRegistrar;
    }

    public void bindExecutionThread(Thread thread) {
        Objects.requireNonNull(thread, "execution thread cannot be null.");
        synchronized (threadLifecycleLock) {
            if (terminalOutcomeReached.get()) {
                return;
            }
            executionThread.compareAndSet(null, thread);
            if (cancelled.get() && !terminalOutcomeReached.get()) {
                thread.interrupt();
            }
        }
    }

    /**
     * Advances local confirmed lease expiry strictly forward on an authoritative DB renewal
     * matching this guard's exact lease generation.
     */
    public boolean recordConfirmedRenewal(long generation, Instant candidateLeaseExpiresAt) {
        Objects.requireNonNull(candidateLeaseExpiresAt, "candidateLeaseExpiresAt cannot be null.");
        synchronized (threadLifecycleLock) {
            if (generation != this.leaseGeneration || cancelled.get() || terminalOutcomeReached.get()) {
                return false;
            }
            transientDbUnavailable.set(false);
            confirmedLeaseExpiresAt.accumulateAndGet(
                    candidateLeaseExpiresAt,
                    (current, incoming) -> incoming.isAfter(current) ? incoming : current
            );
            return true;
        }
    }

    /**
     * Records a transient database/heartbeat connectivity failure WITHOUT advancing
     * {@code confirmedLeaseExpiresAt}. Enables strictly bounded local-only computation grace
     * (when configured) while keeping {@link #isLeaseConsideredLive()} anchored strictly to the
     * last authoritatively confirmed DB lease expiration.
     */
    public void recordTransientHeartbeatFailure(String reason) {
        synchronized (threadLifecycleLock) {
            if (!cancelled.get() && !terminalOutcomeReached.get()) {
                transientDbUnavailable.set(true);
            }
        }
    }

    public boolean isTransientDbUnavailable() {
        return transientDbUnavailable.get();
    }

    public Duration offlineComputationGrace() {
        return offlineComputationGrace;
    }

    public boolean cancelAndInterrupt(CancellationCause cause, String reason) {
        Objects.requireNonNull(cause, "cause cannot be null.");
        String boundedReason = formatReason(cause, reason);
        boolean firstTransition = false;
        synchronized (threadLifecycleLock) {
            if (cancelled.compareAndSet(false, true)) {
                firstTransition = true;
                cancellationCause.compareAndSet(null, cause);
                cancellationReason.compareAndSet(null, boundedReason);
            }
            Thread exec = executionThread.get();
            if (exec != null && !terminalOutcomeReached.get()) {
                exec.interrupt();
            }
        }
        // Invoke external listener outside threadLifecycleLock to prevent lock-order inversion with ActiveAttempt.stateMonitor.
        if (firstTransition && cancellationListener != null) {
            try {
                cancellationListener.run();
            } catch (Exception ignored) {
            }
        }
        return firstTransition;
    }

    @Override
    public PhysicalWorkToken acquirePhysicalWorkToken(String activityLabel) {
        if (physicalWorkRegistrar == null) {
            return () -> {};
        }
        PhysicalWorkToken token = physicalWorkRegistrar.apply(activityLabel);
        return token != null ? token : () -> {};
    }

    public void markTerminalOutcomeReached() {
        synchronized (threadLifecycleLock) {
            terminalOutcomeReached.set(true);
            executionThread.set(null);
        }
    }

    @Override
    public boolean isCancelled() {
        if (cancelled.get()) {
            return true;
        }
        String interruptedThreadName = null;
        synchronized (threadLifecycleLock) {
            if (cancelled.get()) {
                return true;
            }
            Thread exec = executionThread.get();
            if (!terminalOutcomeReached.get() && exec != null && exec.isInterrupted()) {
                interruptedThreadName = exec.getName();
            }
        }
        if (interruptedThreadName != null) {
            cancelAndInterrupt(
                    CancellationCause.PROCESSING_THREAD_INTERRUPTED,
                    "Execution thread [" + interruptedThreadName + "] interrupted."
            );
            return true;
        }
        return false;
    }

    @Override
    public boolean isLeaseConsideredLive() {
        if (isCancelled()) {
            return false;
        }
        Instant now = clockPort.now();
        Instant expiresAt = confirmedLeaseExpiresAt.get();
        Instant safeDeadline;
        try {
            safeDeadline = expiresAt.minus(leaseSafetyMargin);
        } catch (ArithmeticException | DateTimeException overflow) {
            safeDeadline = expiresAt;
        }
        return now.isBefore(safeDeadline);
    }

    @Override
    public boolean isLocalComputationAllowed() {
        if (isCancelled()) {
            return false;
        }
        if (isLeaseConsideredLive()) {
            return true;
        }
        if (offlineComputationGrace.isZero() || !transientDbUnavailable.get()) {
            return false;
        }
        Instant now = clockPort.now();
        Instant expiresAt = confirmedLeaseExpiresAt.get();
        Instant offlineDeadline;
        try {
            offlineDeadline = expiresAt.plus(offlineComputationGrace);
        } catch (ArithmeticException | DateTimeException overflow) {
            return false;
        }
        return now.isBefore(offlineDeadline);
    }

    @Override
    public Optional<String> cancellationReason() {
        return Optional.ofNullable(cancellationReason.get());
    }

    @Override
    public void updateProgress(HlsPackagingProgressSnapshot snapshot) {
        if (snapshot != null && !cancelled.get() && !terminalOutcomeReached.get()) {
            latestProgress.set(snapshot);
        }
    }

    @Override
    public Optional<HlsPackagingProgressSnapshot> latestProgress() {
        return Optional.ofNullable(latestProgress.get());
    }

    public Optional<CancellationCause> cancellationCause() {
        return Optional.ofNullable(cancellationCause.get());
    }

    public Instant confirmedLeaseExpiresAt() {
        return confirmedLeaseExpiresAt.get();
    }

    public UUID jobId() {
        return jobId;
    }

    public String workerId() {
        return workerId;
    }

    public long leaseGeneration() {
        return leaseGeneration;
    }

    private static String formatReason(CancellationCause cause, String reason) {
        String raw = (reason == null || reason.isBlank()) ? cause.name() : reason.trim();
        return raw.length() > HlsWorkerRunOutcome.MAX_REASON_LENGTH
                ? raw.substring(0, HlsWorkerRunOutcome.MAX_REASON_LENGTH)
                : raw;
    }
}
