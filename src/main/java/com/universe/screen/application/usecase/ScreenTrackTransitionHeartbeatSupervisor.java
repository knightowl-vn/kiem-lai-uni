package com.universe.screen.application.usecase;

import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Bounded per-transition lease heartbeat supervisor and independent monotonic watchdog
 * for {@code STAGED_COPY} visibility transitions ({@code HB-01}).
 *
 * <p>Uses a dedicated 2-thread daemon {@link ScheduledThreadPoolExecutor} per active transition
 * (bounded globally by {@link ManageScreenTrackVisibilityTransitionUseCase#MAX_CONCURRENT_SUPERVISED_TRANSITIONS}):
 * <ul>
 *     <li>One thread executes non-overlapping {@code scheduleWithFixedDelay} lease renewals so
 *     long-running remote R2 calls keep the transition lease alive independently.</li>
 *     <li>A second independent thread runs the monotonic attempt-deadline and confirmed-lease
 *     safety-margin watchdog so a stalled database heartbeat cannot starve timeout cancellation.</li>
 *     <li>Confirmed lease expiry advances strictly forward only on authoritative {@code true}
 *     database renewal responses for the exact {@code (ownerInstanceId, claimGeneration)}.</li>
 *     <li>Distinguishes logical cancellation from physical executor termination via
 *     {@link #isPhysicallyTerminated()} and invokes {@code onPhysicalTermination} strictly once
 *     after physical threads terminate.</li>
 * </ul>
 */
public final class ScreenTrackTransitionHeartbeatSupervisor {

    private static final Logger log = LoggerFactory.getLogger(ScreenTrackTransitionHeartbeatSupervisor.class);
    private static final long STOP_WAIT_CAP_MILLIS = 5_000L;

    public enum CancellationCause {
        HEARTBEAT_REJECTED,
        LEASE_DEADLINE_EXCEEDED,
        ATTEMPT_TIMEOUT,
        SHUTDOWN_REQUESTED,
        EXECUTION_THREAD_INTERRUPTED
    }

    public record TransitionHeartbeatPolicy(
            Duration leaseDuration,
            Duration heartbeatInterval,
            Duration leaseSafetyMargin,
            Duration watchdogInterval,
            Duration maxAttemptDuration,
            Duration shutdownGrace,
            int maxConsecutiveFailures
    ) {
        public static final Duration DEFAULT_LEASE_DURATION = Duration.ofMinutes(2);
        public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(30);
        public static final Duration DEFAULT_LEASE_SAFETY_MARGIN = Duration.ofSeconds(15);
        public static final Duration DEFAULT_WATCHDOG_INTERVAL = Duration.ofSeconds(5);
        public static final Duration DEFAULT_MAX_ATTEMPT_DURATION = Duration.ofMinutes(15);
        public static final Duration DEFAULT_SHUTDOWN_GRACE = Duration.ofSeconds(2);
        public static final int DEFAULT_MAX_CONSECUTIVE_FAILURES = 4;

        public TransitionHeartbeatPolicy {
            leaseDuration = requirePositive("leaseDuration", leaseDuration);
            heartbeatInterval = requirePositive("heartbeatInterval", heartbeatInterval);
            if (heartbeatInterval.compareTo(leaseDuration) >= 0) {
                throw new IllegalArgumentException(
                        "heartbeatInterval (" + heartbeatInterval + ") must be strictly shorter than leaseDuration (" + leaseDuration + ")."
                );
            }
            Objects.requireNonNull(leaseSafetyMargin, "leaseSafetyMargin cannot be null.");
            if (leaseSafetyMargin.isNegative() || leaseSafetyMargin.compareTo(leaseDuration) >= 0) {
                throw new IllegalArgumentException(
                        "leaseSafetyMargin (" + leaseSafetyMargin + ") must be >= 0 and < leaseDuration (" + leaseDuration + ")."
                );
            }
            watchdogInterval = requirePositive("watchdogInterval", watchdogInterval);
            maxAttemptDuration = requirePositive("maxAttemptDuration", maxAttemptDuration);
            shutdownGrace = requirePositive("shutdownGrace", shutdownGrace);
            if (maxConsecutiveFailures < 1) {
                throw new IllegalArgumentException("maxConsecutiveFailures must be >= 1, got: " + maxConsecutiveFailures);
            }
        }

        public static TransitionHeartbeatPolicy defaultPolicy() {
            return new TransitionHeartbeatPolicy(
                    DEFAULT_LEASE_DURATION,
                    DEFAULT_HEARTBEAT_INTERVAL,
                    DEFAULT_LEASE_SAFETY_MARGIN,
                    DEFAULT_WATCHDOG_INTERVAL,
                    DEFAULT_MAX_ATTEMPT_DURATION,
                    DEFAULT_SHUTDOWN_GRACE,
                    DEFAULT_MAX_CONSECUTIVE_FAILURES
            );
        }

        private static Duration requirePositive(String name, Duration duration) {
            Objects.requireNonNull(duration, name + " cannot be null.");
            if (duration.isNegative() || duration.isZero()) {
                throw new IllegalArgumentException(name + " must be strictly positive, got: " + duration);
            }
            return duration;
        }
    }

    @FunctionalInterface
    interface SchedulerFactory {
        ScheduledExecutorService create(String threadNamePrefix, Runnable onTerminated);
    }

    private final UUID transitionId;
    private final String ownerInstanceId;
    private final long claimGeneration;
    private final ScreenTrackTransitionJournalPort transitionJournalPort;
    private final TransitionHeartbeatPolicy policy;
    private final Clock clock;
    private final LongSupplier nanoTimeSupplier;
    private final SchedulerFactory schedulerFactory;
    private final Runnable onPhysicalTermination;

    private final AtomicReference<Instant> confirmedLeaseExpiresAt;
    private final AtomicReference<Instant> lastConfirmedBeatAt;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicBoolean remoteWorkCompleted = new AtomicBoolean(false);
    private final AtomicBoolean physicalTerminationNotified = new AtomicBoolean(false);
    private final AtomicBoolean inFlightBeat = new AtomicBoolean(false);
    private final AtomicReference<CancellationCause> cancellationCause = new AtomicReference<>();
    private final AtomicReference<String> cancellationReason = new AtomicReference<>();
    private final AtomicReference<Thread> executionThread = new AtomicReference<>();
    private final AtomicInteger heartbeatSuccessCount = new AtomicInteger(0);
    private final AtomicInteger heartbeatFailureCount = new AtomicInteger(0);
    private final AtomicInteger consecutiveFailureCount = new AtomicInteger(0);
    private final Object lifecycleLock = new Object();
    private final Object threadLock = new Object();

    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> heartbeatFuture;
    private ScheduledFuture<?> watchdogFuture;
    private ScheduledFuture<?> attemptDeadlineFuture;
    private volatile long attemptDeadlineNanos;

    public ScreenTrackTransitionHeartbeatSupervisor(
            UUID transitionId,
            String ownerInstanceId,
            long claimGeneration,
            Instant initialLeaseExpiresAt,
            ScreenTrackTransitionJournalPort transitionJournalPort,
            TransitionHeartbeatPolicy policy,
            Clock clock,
            LongSupplier nanoTimeSupplier,
            Runnable onPhysicalTermination
    ) {
        this(
                transitionId,
                ownerInstanceId,
                claimGeneration,
                initialLeaseExpiresAt,
                transitionJournalPort,
                policy,
                clock,
                nanoTimeSupplier,
                onPhysicalTermination,
                ScreenTrackTransitionHeartbeatSupervisor::createDefaultScheduler
        );
    }

    ScreenTrackTransitionHeartbeatSupervisor(
            UUID transitionId,
            String ownerInstanceId,
            long claimGeneration,
            Instant initialLeaseExpiresAt,
            ScreenTrackTransitionJournalPort transitionJournalPort,
            TransitionHeartbeatPolicy policy,
            Clock clock,
            LongSupplier nanoTimeSupplier,
            Runnable onPhysicalTermination,
            SchedulerFactory schedulerFactory
    ) {
        this.transitionId = Objects.requireNonNull(transitionId, "transitionId cannot be null.");
        this.ownerInstanceId = Objects.requireNonNull(ownerInstanceId, "ownerInstanceId cannot be null.");
        if (claimGeneration < 1L) {
            throw new IllegalArgumentException("claimGeneration must be >= 1, got: " + claimGeneration);
        }
        this.claimGeneration = claimGeneration;
        Objects.requireNonNull(initialLeaseExpiresAt, "initialLeaseExpiresAt cannot be null.");
        this.transitionJournalPort = Objects.requireNonNull(transitionJournalPort, "transitionJournalPort cannot be null.");
        this.policy = Objects.requireNonNull(policy, "policy cannot be null.");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null.");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier cannot be null.");
        this.onPhysicalTermination = onPhysicalTermination;
        this.schedulerFactory = Objects.requireNonNull(schedulerFactory, "schedulerFactory cannot be null.");
        this.confirmedLeaseExpiresAt = new AtomicReference<>(toDbMicros(initialLeaseExpiresAt));
        this.lastConfirmedBeatAt = new AtomicReference<>(nowMicros());
    }

    public void bindExecutionThread(Thread thread) {
        Objects.requireNonNull(thread, "execution thread cannot be null.");
        synchronized (threadLock) {
            if (remoteWorkCompleted.get()) {
                return;
            }
            executionThread.compareAndSet(null, thread);
            if (cancelled.get() && !remoteWorkCompleted.get()) {
                thread.interrupt();
            }
        }
    }

    public void markRemoteWorkCompleted() {
        synchronized (threadLock) {
            remoteWorkCompleted.set(true);
            executionThread.set(null);
        }
    }

    public void start() {
        synchronized (lifecycleLock) {
            if (stopped.get() || !started.compareAndSet(false, true)) {
                return;
            }
            long startNanos = nanoTimeSupplier.getAsLong();
            long maxAttemptNanos = policy.maxAttemptDuration().toNanos();
            this.attemptDeadlineNanos = addNanosSaturating(startNanos, maxAttemptNanos);

            String prefix = "screen-tr-hb-" + transitionId.toString().substring(0, 8) + "-g" + claimGeneration;
            try {
                ScheduledExecutorService created = schedulerFactory.create(prefix, this::notifyPhysicalTerminationOnce);
                this.scheduler = Objects.requireNonNull(created, "schedulerFactory returned null scheduler.");

                long hbNanos = Math.max(1L, policy.heartbeatInterval().toNanos());
                long wdNanos = Math.max(1L, policy.watchdogInterval().toNanos());
                this.heartbeatFuture = created.scheduleWithFixedDelay(
                        this::runBeatSafely,
                        hbNanos,
                        hbNanos,
                        TimeUnit.NANOSECONDS
                );
                this.watchdogFuture = created.scheduleWithFixedDelay(
                        this::runWatchdogSafely,
                        wdNanos,
                        wdNanos,
                        TimeUnit.NANOSECONDS
                );
                this.attemptDeadlineFuture = created.schedule(
                        this::onAttemptDeadlineReached,
                        Math.max(1L, maxAttemptNanos),
                        TimeUnit.NANOSECONDS
                );
            } catch (Throwable startupFailure) {
                stopped.set(true);
                cancelScheduledTasksLocked();
                ScheduledExecutorService failedExec = this.scheduler;
                if (failedExec != null) {
                    try {
                        failedExec.shutdownNow();
                    } catch (Throwable ignored) {
                    }
                    if (failedExec.isTerminated()) {
                        notifyPhysicalTerminationOnce();
                    }
                } else {
                    notifyPhysicalTerminationOnce();
                }
                throw startupFailure;
            }
        }
    }

    /**
     * Evaluates whether the transition claim is still live and permitted to continue remote work
     * or progress to post-copy persistence. Performs an O(1) in-memory check under normal scheduled
     * supervision, and triggers an opportunistic non-overlapping renewal only when clock time has
     * advanced by at least {@code heartbeatInterval} since the last confirmed beat.
     */
    public boolean isLeaseActiveForContinuation() {
        if (isCancelled()) {
            return false;
        }
        if (isAttemptDeadlineElapsed()) {
            onAttemptDeadlineReached();
            return false;
        }
        if (!isConfirmedLeaseWithinSafetyMargin()) {
            cancel(
                    CancellationCause.LEASE_DEADLINE_EXCEEDED,
                    "Confirmed lease safety deadline reached for transition [" + transitionId + "]."
            );
            cancelScheduledTasks();
            return false;
        }
        Instant now = nowMicros();
        Instant lastBeat = lastConfirmedBeatAt.get();
        if (lastBeat != null && !Duration.between(lastBeat, now).minus(policy.heartbeatInterval()).isNegative()) {
            beatOnce();
            if (isCancelled() || !isConfirmedLeaseWithinSafetyMargin()) {
                return false;
            }
        }
        return !isCancelled();
    }

    /**
     * Executes a single non-overlapping durable heartbeat renewal cycle.
     */
    public void beatOnce() {
        if (stopped.get() || isCancelled()) {
            cancelScheduledTasks();
            return;
        }
        if (isAttemptDeadlineElapsed()) {
            onAttemptDeadlineReached();
            return;
        }
        if (!isConfirmedLeaseWithinSafetyMargin()) {
            cancel(
                    CancellationCause.LEASE_DEADLINE_EXCEEDED,
                    "Confirmed lease safety deadline reached before heartbeat for transition [" + transitionId + "]."
            );
            cancelScheduledTasks();
            return;
        }
        if (!inFlightBeat.compareAndSet(false, true)) {
            return;
        }
        try {
            Instant beatStart = nowMicros();
            Instant conservativeCandidateExpiry;
            try {
                conservativeCandidateExpiry = toDbMicros(beatStart.plus(policy.leaseDuration()));
            } catch (ArithmeticException | DateTimeException overflow) {
                cancel(
                        CancellationCause.LEASE_DEADLINE_EXCEEDED,
                        "Heartbeat lease extension overflowed Instant bounds."
                );
                cancelScheduledTasks();
                return;
            }

            boolean renewed = transitionJournalPort.renewStagedCopyLease(
                    transitionId,
                    ownerInstanceId,
                    claimGeneration,
                    conservativeCandidateExpiry,
                    beatStart
            );
            if (renewed) {
                heartbeatSuccessCount.incrementAndGet();
                consecutiveFailureCount.set(0);
                if (!stopped.get() && !cancelled.get()) {
                    confirmedLeaseExpiresAt.accumulateAndGet(
                            conservativeCandidateExpiry,
                            (current, incoming) -> incoming.isAfter(current) ? incoming : current
                    );
                    lastConfirmedBeatAt.set(beatStart);
                }
            } else {
                heartbeatFailureCount.incrementAndGet();
                cancel(
                        CancellationCause.HEARTBEAT_REJECTED,
                        "Transition lease renewal rejected for transition [" + transitionId
                                + "], owner=" + ownerInstanceId + ", claimGeneration=" + claimGeneration + "."
                );
                cancelScheduledTasks();
            }
        } catch (Throwable ex) {
            heartbeatFailureCount.incrementAndGet();
            int consecutive = consecutiveFailureCount.incrementAndGet();
            if (!isConfirmedLeaseWithinSafetyMargin() || consecutive >= policy.maxConsecutiveFailures()) {
                cancel(
                        CancellationCause.LEASE_DEADLINE_EXCEEDED,
                        "Unable to confirm transition lease renewal after " + consecutive
                                + " consecutive failure(s): " + sanitizeError(ex)
                );
                cancelScheduledTasks();
            } else {
                log.warn(
                        "Transient transition heartbeat failure #{} for transition [{}], gen={} (confirmed expiry preserved): {}",
                        consecutive, transitionId, claimGeneration, sanitizeError(ex)
                );
            }
        } finally {
            inFlightBeat.set(false);
        }
    }

    /**
     * Independent watchdog check executable even while a DB heartbeat renewal call is stalled.
     */
    public void checkWatchdogOnce() {
        if (stopped.get() || cancelled.get()) {
            cancelScheduledTasks();
            return;
        }
        if (isAttemptDeadlineElapsed()) {
            onAttemptDeadlineReached();
            return;
        }
        if (!isConfirmedLeaseWithinSafetyMargin()) {
            cancel(
                    CancellationCause.LEASE_DEADLINE_EXCEEDED,
                    "Watchdog detected confirmed lease safety deadline expiry for transition [" + transitionId + "]."
            );
            cancelScheduledTasks();
        }
    }

    public boolean cancel(CancellationCause cause, String reason) {
        Objects.requireNonNull(cause, "cause cannot be null.");
        String boundedReason = formatReason(cause, reason);
        boolean firstTransition = false;
        synchronized (threadLock) {
            if (cancelled.compareAndSet(false, true)) {
                firstTransition = true;
                cancellationCause.compareAndSet(null, cause);
                cancellationReason.compareAndSet(null, boundedReason);
            }
            Thread exec = executionThread.get();
            if (exec != null && !remoteWorkCompleted.get()) {
                exec.interrupt();
            }
        }
        return firstTransition;
    }

    /**
     * Stops scheduled heartbeats and watchdog tasks cleanly and awaits bounded physical termination.
     *
     * @return {@code true} only when the underlying executor is confirmed physically terminated;
     *         {@code false} if a stalled heartbeat/watchdog thread has not yet exited (physical work remains tracked).
     */
    public boolean stop() {
        ScheduledExecutorService exec;
        if (!stopped.compareAndSet(false, true)) {
            synchronized (lifecycleLock) {
                cancelScheduledTasksLocked();
                exec = this.scheduler;
            }
            if (exec == null || exec.isTerminated()) {
                notifyPhysicalTerminationOnce();
                return true;
            }
            return false;
        }
        synchronized (lifecycleLock) {
            cancelScheduledTasksLocked();
            exec = this.scheduler;
        }
        if (exec == null) {
            notifyPhysicalTerminationOnce();
            return true;
        }
        boolean interrupted = false;
        try {
            exec.shutdown();
            long waitMillis = Math.min(STOP_WAIT_CAP_MILLIS, Math.max(50L, policy.shutdownGrace().toMillis()));
            if (!exec.awaitTermination(waitMillis, TimeUnit.MILLISECONDS)) {
                exec.shutdownNow();
                long forceWaitMillis = Math.min(500L, waitMillis);
                if (!exec.awaitTermination(forceWaitMillis, TimeUnit.MILLISECONDS)) {
                    return false;
                }
            }
            notifyPhysicalTerminationOnce();
            return true;
        } catch (InterruptedException ie) {
            interrupted = true;
            exec.shutdownNow();
            if (exec.isTerminated()) {
                notifyPhysicalTerminationOnce();
                return true;
            }
            return false;
        } catch (Throwable cleanupEx) {
            try {
                exec.shutdownNow();
            } catch (Throwable ignored) {
            }
            if (exec.isTerminated()) {
                notifyPhysicalTerminationOnce();
            }
            throw cleanupEx;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isCancelled() {
        if (cancelled.get()) {
            return true;
        }
        String interruptedThreadName = null;
        synchronized (threadLock) {
            if (cancelled.get()) {
                return true;
            }
            Thread exec = executionThread.get();
            if (!remoteWorkCompleted.get() && exec != null && exec.isInterrupted()) {
                interruptedThreadName = exec.getName();
            }
        }
        if (interruptedThreadName != null) {
            cancel(
                    CancellationCause.EXECUTION_THREAD_INTERRUPTED,
                    "Transition execution thread [" + interruptedThreadName + "] interrupted."
            );
            return true;
        }
        return false;
    }

    public Optional<CancellationCause> cancellationCause() {
        return Optional.ofNullable(cancellationCause.get());
    }

    public Optional<String> cancellationReason() {
        return Optional.ofNullable(cancellationReason.get());
    }

    public Instant confirmedLeaseExpiresAt() {
        return confirmedLeaseExpiresAt.get();
    }

    public int heartbeatSuccessCount() {
        return heartbeatSuccessCount.get();
    }

    public int heartbeatFailureCount() {
        return heartbeatFailureCount.get();
    }

    public int consecutiveFailureCount() {
        return consecutiveFailureCount.get();
    }

    public boolean isStopped() {
        return stopped.get();
    }

    public boolean isPhysicallyTerminated() {
        ScheduledExecutorService exec;
        synchronized (lifecycleLock) {
            exec = this.scheduler;
        }
        return exec == null || exec.isTerminated();
    }

    private boolean isConfirmedLeaseWithinSafetyMargin() {
        Instant now = nowMicros();
        Instant expiresAt = confirmedLeaseExpiresAt.get();
        Instant safeDeadline;
        try {
            safeDeadline = expiresAt.minus(policy.leaseSafetyMargin());
        } catch (ArithmeticException | DateTimeException overflow) {
            safeDeadline = expiresAt;
        }
        return now.isBefore(safeDeadline);
    }

    private boolean isAttemptDeadlineElapsed() {
        return started.get() && (nanoTimeSupplier.getAsLong() - attemptDeadlineNanos) >= 0L;
    }

    private void onAttemptDeadlineReached() {
        if (stopped.get()) {
            return;
        }
        cancel(
                CancellationCause.ATTEMPT_TIMEOUT,
                "Visibility transition wall-clock budget (" + policy.maxAttemptDuration() + ") exceeded for transition [" + transitionId + "]."
        );
        cancelScheduledTasks();
    }

    private void runBeatSafely() {
        try {
            beatOnce();
        } catch (Throwable uncaught) {
            log.warn("Unexpected error inside transition heartbeat loop for [{}]: {}",
                    transitionId, sanitizeError(uncaught));
        }
    }

    private void runWatchdogSafely() {
        try {
            checkWatchdogOnce();
        } catch (Throwable uncaught) {
            log.warn("Unexpected error inside transition watchdog loop for [{}]: {}",
                    transitionId, sanitizeError(uncaught));
        }
    }

    private void cancelScheduledTasks() {
        synchronized (lifecycleLock) {
            cancelScheduledTasksLocked();
        }
    }

    private void cancelScheduledTasksLocked() {
        if (heartbeatFuture != null) {
            heartbeatFuture.cancel(false);
        }
        if (watchdogFuture != null) {
            watchdogFuture.cancel(false);
        }
        if (attemptDeadlineFuture != null) {
            attemptDeadlineFuture.cancel(false);
        }
    }

    private void notifyPhysicalTerminationOnce() {
        if (physicalTerminationNotified.compareAndSet(false, true) && onPhysicalTermination != null) {
            try {
                onPhysicalTermination.run();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private Instant nowMicros() {
        return toDbMicros(clock.instant());
    }

    private static Instant toDbMicros(Instant ts) {
        return ts.truncatedTo(ChronoUnit.MICROS);
    }

    private static ScheduledExecutorService createDefaultScheduler(String threadNamePrefix, Runnable onTerminated) {
        AtomicInteger threadSeq = new AtomicInteger(1);
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(2, r -> {
            Thread t = new Thread(r, threadNamePrefix + "-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        }) {
            @Override
            protected void terminated() {
                if (onTerminated != null) {
                    onTerminated.run();
                }
            }
        };
        executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
        executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    private static long addNanosSaturating(long base, long delta) {
        if (delta <= 0L) {
            return base;
        }
        long sum = base + delta;
        if (((base ^ sum) & (delta ^ sum)) < 0L) {
            return Long.MAX_VALUE;
        }
        return sum;
    }

    private static String formatReason(CancellationCause cause, String detail) {
        String prefix = "[" + cause.name() + "] ";
        if (detail == null || detail.isBlank()) {
            return prefix + "Transition lease supervision cancelled.";
        }
        String trimmed = detail.trim();
        String combined = prefix + trimmed;
        return combined.length() > 400 ? combined.substring(0, 400) : combined;
    }

    private static String sanitizeError(Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.isBlank()) {
            return t.getClass().getSimpleName();
        }
        String trimmed = msg.trim();
        return trimmed.length() > 300 ? trimmed.substring(0, 300) : trimmed;
    }
}
