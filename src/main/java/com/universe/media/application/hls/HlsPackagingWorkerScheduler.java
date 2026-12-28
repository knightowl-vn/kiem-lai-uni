package com.universe.media.application.hls;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * Dedicated, single-thread sequential HLS worker scheduler delegating one job execution per tick to
 * {@link RunOneHlsPackagingJobUseCase#runOnce()} with outcome-aware bounded backoff and fail-closed
 * halt on {@link HlsWorkerRuntimeStatus#NOT_SAFELY_DRAINED} (MS-08 HLS-2B3C1).
 *
 * <p><strong>Dormancy &amp; Ownership Guarantees:</strong>
 * <ul>
 *   <li>Constructing this scheduler performs zero work, creates zero threads, and issues zero SQL queries.</li>
 *   <li>Executes on its own dedicated single-thread daemon executor (never shares Spring's maintenance pool).</li>
 *   <li>Never overlaps ticks or grows recursive call stacks; schedules the next tick only after {@code runOnce()} returns.</li>
 *   <li>Halts automatically whenever B2 fails to safely drain physical resources.</li>
 *   <li>Executes zero remote R2 purge or delete operations.</li>
 * </ul>
 */
public final class HlsPackagingWorkerScheduler {

    private static final Logger log = LoggerFactory.getLogger(HlsPackagingWorkerScheduler.class);
    private static final long MIN_EXECUTOR_STOP_WAIT_MILLIS = 500L;
    private static final long MAX_EXECUTOR_STOP_WAIT_MILLIS = 5_000L;

    public enum ScheduleDirectiveKind {
        WORK_FOLLOW_UP,
        IDLE_BACKOFF,
        ADMISSION_BACKOFF,
        ERROR_BACKOFF,
        STALE_RETRY,
        HALT_UNSAFE_DRAIN,
        HALT_SHUTDOWN,
        HALT_UNKNOWN_OUTCOME
    }

    public record TickDecision(
            boolean continueScheduling,
            ScheduleDirectiveKind directiveKind,
            Duration nextDelay,
            String diagnosticReason
    ) {
        public TickDecision {
            Objects.requireNonNull(directiveKind, "directiveKind cannot be null.");
            if (continueScheduling) {
                Objects.requireNonNull(nextDelay, "nextDelay cannot be null when continueScheduling=true.");
                if (nextDelay.isNegative() || nextDelay.isZero()) {
                    throw new IllegalArgumentException("nextDelay must be strictly positive, got: " + nextDelay);
                }
            }
        }
    }

    public record SchedulerStopResult(
            boolean safelyDrained,
            boolean executorTerminated,
            HlsWorkerShutdownResult workerShutdown,
            String diagnosticReason
    ) {
        public SchedulerStopResult {
            Objects.requireNonNull(workerShutdown, "workerShutdown cannot be null.");
        }
    }

    @FunctionalInterface
    interface TickExecutorFactory {
        ScheduledThreadPoolExecutor create(ThreadFactory threadFactory);
    }

    private final RunOneHlsPackagingJobUseCase workerUseCase;
    private final HlsWorkerSchedulingPolicy policy;
    private final DoubleSupplier jitterRandomSupplier;
    private final LongSupplier nanoTimeSupplier;
    private final Duration initialDelay;
    private final TickExecutorFactory executorFactory;

    private final Object lifecycleLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private final AtomicBoolean haltedUnhealthy = new AtomicBoolean(false);
    private final AtomicBoolean inTick = new AtomicBoolean(false);
    private final AtomicInteger consecutiveIdleCount = new AtomicInteger(0);
    private final AtomicInteger consecutiveClaimOrRuntimeErrorCount = new AtomicInteger(0);
    private final AtomicLong completedTickCount = new AtomicLong(0L);
    private final AtomicReference<Thread> schedulerThread = new AtomicReference<>();
    private final AtomicReference<HlsWorkerRunOutcome> lastOutcome = new AtomicReference<>();
    private final AtomicReference<TickDecision> lastDecision = new AtomicReference<>();
    private final AtomicReference<String> haltReason = new AtomicReference<>();
    private final AtomicReference<Instant> lastTickCompletedAt = new AtomicReference<>();

    private ScheduledThreadPoolExecutor schedulerExecutor;
    private ScheduledFuture<?> pendingTickFuture;

    public HlsPackagingWorkerScheduler(
            RunOneHlsPackagingJobUseCase workerUseCase,
            HlsWorkerSchedulingPolicy policy
    ) {
        this(
                workerUseCase,
                policy,
                () -> ThreadLocalRandom.current().nextDouble(),
                System::nanoTime,
                Duration.ZERO,
                HlsPackagingWorkerScheduler::createDefaultSchedulerExecutor
        );
    }

    HlsPackagingWorkerScheduler(
            RunOneHlsPackagingJobUseCase workerUseCase,
            HlsWorkerSchedulingPolicy policy,
            DoubleSupplier jitterRandomSupplier,
            LongSupplier nanoTimeSupplier,
            Duration initialDelay
    ) {
        this(
                workerUseCase,
                policy,
                jitterRandomSupplier,
                nanoTimeSupplier,
                initialDelay,
                HlsPackagingWorkerScheduler::createDefaultSchedulerExecutor
        );
    }

    HlsPackagingWorkerScheduler(
            RunOneHlsPackagingJobUseCase workerUseCase,
            HlsWorkerSchedulingPolicy policy,
            DoubleSupplier jitterRandomSupplier,
            LongSupplier nanoTimeSupplier,
            Duration initialDelay,
            TickExecutorFactory executorFactory
    ) {
        this.workerUseCase = Objects.requireNonNull(workerUseCase, "RunOneHlsPackagingJobUseCase cannot be null.");
        this.policy = Objects.requireNonNull(policy, "HlsWorkerSchedulingPolicy cannot be null.");
        this.jitterRandomSupplier = Objects.requireNonNull(jitterRandomSupplier, "jitterRandomSupplier cannot be null.");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier cannot be null.");
        this.initialDelay = Objects.requireNonNull(initialDelay, "initialDelay cannot be null.");
        if (this.initialDelay.isNegative()) {
            throw new IllegalArgumentException("initialDelay cannot be negative, got: " + initialDelay);
        }
        this.executorFactory = Objects.requireNonNull(executorFactory, "executorFactory cannot be null.");
    }

    /**
     * Starts sequential scheduled execution on a single dedicated daemon thread.
     * Idempotent while running; refuses restart once stopped, halted unhealthy, or after worker shutdown.
     */
    public void start() {
        synchronized (lifecycleLock) {
            if (stopRequested.get() || haltedUnhealthy.get() || workerUseCase.isShutdownRequested()) {
                return;
            }
            if (!running.compareAndSet(false, true)) {
                return;
            }
            String threadName = "hls-worker-scheduler-" + workerUseCase.workerId();
            ThreadFactory threadFactory = r -> {
                Thread t = new Thread(r, threadName);
                t.setDaemon(true);
                return t;
            };
            ScheduledThreadPoolExecutor exec = executorFactory.create(threadFactory);
            this.schedulerExecutor = exec;
            this.pendingTickFuture = exec.schedule(
                    this::executeScheduledTick,
                    initialDelay.toNanos(),
                    TimeUnit.NANOSECONDS
            );
        }
    }

    /**
     * Gracefully stops scheduling future ticks, cancels any pending unstarted tick,
     * invokes {@link RunOneHlsPackagingJobUseCase#shutdown()}, and awaits bounded executor termination.
     * Idempotent across repeated calls.
     */
    public SchedulerStopResult stop() {
        return stop(Duration.ofMillis(MAX_EXECUTOR_STOP_WAIT_MILLIS));
    }

    SchedulerStopResult stop(Duration executorJoinBudget) {
        Objects.requireNonNull(executorJoinBudget, "executorJoinBudget cannot be null.");
        ScheduledThreadPoolExecutor exec;
        synchronized (lifecycleLock) {
            stopRequested.set(true);
            running.set(false);
            if (pendingTickFuture != null) {
                pendingTickFuture.cancel(false);
            }
            exec = this.schedulerExecutor;
            if (exec != null) {
                exec.shutdown();
            }
        }

        // Invoke B2 shutdown OUTSIDE lifecycleLock so the active scheduler thread running runOnce()
        // wakes immediately on B2 drainage and cannot deadlock trying to reacquire lifecycleLock.
        HlsWorkerShutdownResult workerShutdown = workerUseCase.shutdown();

        if (exec == null) {
            String reason = workerShutdown.safelyDrained()
                    ? "Scheduler stopped without active executor."
                    : "Scheduler stopped while B2 physical worker tasks remained undrained.";
            return new SchedulerStopResult(workerShutdown.safelyDrained(), true, workerShutdown, reason);
        }

        boolean interrupted = false;
        if (Thread.currentThread() != schedulerThread.get()) {
            long waitMillis = Math.max(
                    MIN_EXECUTOR_STOP_WAIT_MILLIS,
                    Math.min(MAX_EXECUTOR_STOP_WAIT_MILLIS, executorJoinBudget.toMillis())
            );
            long deadlineNanos = addNanosSaturating(nanoTimeSupplier.getAsLong(), TimeUnit.MILLISECONDS.toNanos(waitMillis));
            while (!exec.isTerminated()) {
                long remainingNanos = deadlineNanos - nanoTimeSupplier.getAsLong();
                if (remainingNanos <= 0L) {
                    break;
                }
                try {
                    exec.awaitTermination(remainingNanos, TimeUnit.NANOSECONDS);
                } catch (InterruptedException ie) {
                    interrupted = true;
                    break;
                }
            }
            if (!exec.isTerminated() && !interrupted) {
                exec.shutdownNow();
                try {
                    exec.awaitTermination(250L, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        boolean executorTerminated = exec.isTerminated();
        boolean safelyDrained = workerShutdown.safelyDrained() && executorTerminated;
        String diagnosticReason;
        if (!workerShutdown.safelyDrained()) {
            diagnosticReason = "Worker runtime did not safely drain active physical task(s): remaining="
                    + workerShutdown.remainingActiveTaskCount() + ".";
        } else if (!executorTerminated) {
            diagnosticReason = "Scheduler executor thread did not terminate cleanly within join budget.";
        } else {
            diagnosticReason = "Scheduler stopped and drained cleanly.";
        }
        return new SchedulerStopResult(safelyDrained, executorTerminated, workerShutdown, diagnosticReason);
    }

    /**
     * Pure outcome-to-backoff policy evaluation enforcing fail-closed behavior on
     * {@link HlsWorkerRuntimeStatus#NOT_SAFELY_DRAINED}, unsafe drain flags, shutdown, or null outcomes.
     */
    public TickDecision evaluateOutcome(HlsWorkerRunOutcome outcome) {
        if (outcome == null || outcome.status() == null) {
            consecutiveIdleCount.set(0);
            consecutiveClaimOrRuntimeErrorCount.set(0);
            return new TickDecision(
                    false,
                    ScheduleDirectiveKind.HALT_UNKNOWN_OUTCOME,
                    null,
                    "Halting HLS scheduler: null or unknown worker run outcome received (fail-closed)."
            );
        }

        if (!outcome.safelyDrained() || outcome.status() == HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED) {
            consecutiveIdleCount.set(0);
            consecutiveClaimOrRuntimeErrorCount.set(0);
            return new TickDecision(
                    false,
                    ScheduleDirectiveKind.HALT_UNSAFE_DRAIN,
                    null,
                    "Halting HLS scheduler on unsafe physical drain: status=" + outcome.status()
                            + ", stage=" + outcome.stage()
                            + ", reason=" + outcome.diagnosticReason()
            );
        }

        if (outcome.status() == HlsWorkerRuntimeStatus.SHUTDOWN_REQUESTED) {
            consecutiveIdleCount.set(0);
            consecutiveClaimOrRuntimeErrorCount.set(0);
            return new TickDecision(
                    false,
                    ScheduleDirectiveKind.HALT_SHUTDOWN,
                    null,
                    "Stopping HLS scheduler: worker runtime reported SHUTDOWN_REQUESTED."
            );
        }

        return switch (outcome.status()) {
            case SUCCESS -> {
                consecutiveIdleCount.set(0);
                consecutiveClaimOrRuntimeErrorCount.set(0);
                yield new TickDecision(
                        true,
                        ScheduleDirectiveKind.WORK_FOLLOW_UP,
                        policy.workFollowUpDelay(),
                        "Job completed cleanly; scheduling next tick after bounded work follow-up delay."
                );
            }
            case IDLE -> {
                consecutiveClaimOrRuntimeErrorCount.set(0);
                int count = consecutiveIdleCount.updateAndGet(c -> c >= 30 ? 30 : c + 1);
                Duration delay = policy.computeIdleDelay(count, jitterRandomSupplier.getAsDouble());
                yield new TickDecision(
                        true,
                        ScheduleDirectiveKind.IDLE_BACKOFF,
                        delay,
                        "Queue idle (consecutive=" + count + "); backing off cleanly."
                );
            }
            case ADMISSION_REJECTED -> {
                consecutiveIdleCount.set(0);
                consecutiveClaimOrRuntimeErrorCount.set(0);
                yield new TickDecision(
                        true,
                        ScheduleDirectiveKind.ADMISSION_BACKOFF,
                        policy.admissionBackoffDelay(),
                        "Local resource admission rejected: " + outcome.diagnosticReason()
                );
            }
            case STALE_OR_CANCELLED -> {
                consecutiveIdleCount.set(0);
                consecutiveClaimOrRuntimeErrorCount.set(0);
                yield new TickDecision(
                        true,
                        ScheduleDirectiveKind.STALE_RETRY,
                        policy.staleRetryDelay(),
                        "Attempt ended safely drained as STALE_OR_CANCELLED: " + outcome.diagnosticReason()
                );
            }
            case CLAIM_OR_RUNTIME_ERROR -> {
                consecutiveIdleCount.set(0);
                int errorStreak = consecutiveClaimOrRuntimeErrorCount.updateAndGet(c -> c >= 10 ? 10 : c + 1);
                Duration delay = computeBoundedClaimErrorBackoff(errorStreak);
                yield new TickDecision(
                        true,
                        ScheduleDirectiveKind.ERROR_BACKOFF,
                        delay,
                        "Attempt ended with status=" + outcome.status()
                                + " (consecutive=" + errorStreak + "); applying bounded error backoff."
                );
            }
            case ATTEMPT_TIMED_OUT,
                    TRANSIENT_FAILURE,
                    PERMANENT_FAILURE,
                    OPERATIONAL_BLOCKED -> {
                consecutiveIdleCount.set(0);
                consecutiveClaimOrRuntimeErrorCount.set(0);
                yield new TickDecision(
                        true,
                        ScheduleDirectiveKind.ERROR_BACKOFF,
                        policy.errorBackoffInterval(),
                        "Attempt ended with status=" + outcome.status() + "; applying error backoff."
                );
            }
            case NOT_SAFELY_DRAINED, SHUTDOWN_REQUESTED -> {
                consecutiveIdleCount.set(0);
                consecutiveClaimOrRuntimeErrorCount.set(0);
                yield new TickDecision(
                        false,
                        ScheduleDirectiveKind.HALT_UNSAFE_DRAIN,
                        null,
                        "Halting HLS scheduler on status=" + outcome.status()
                );
            }
        };
    }

    public boolean isRunning() {
        return running.get();
    }

    public boolean isStopRequested() {
        return stopRequested.get();
    }

    public boolean isHaltedUnhealthy() {
        return haltedUnhealthy.get();
    }

    public boolean isTickCurrentlyExecuting() {
        return inTick.get();
    }

    public int consecutiveIdleCount() {
        return consecutiveIdleCount.get();
    }

    public long completedTickCount() {
        return completedTickCount.get();
    }

    public Optional<HlsWorkerRunOutcome> lastOutcome() {
        return Optional.ofNullable(lastOutcome.get());
    }

    public Optional<TickDecision> lastDecision() {
        return Optional.ofNullable(lastDecision.get());
    }

    public Optional<String> haltReason() {
        return Optional.ofNullable(haltReason.get());
    }

    public String workerId() {
        return workerUseCase.workerId();
    }

    public boolean isInTick() {
        return inTick.get();
    }

    public Optional<Instant> lastTickCompletedAt() {
        return Optional.ofNullable(lastTickCompletedAt.get());
    }

    public Duration maxIdleBackoffInterval() {
        return policy.idleMaxInterval();
    }

    private void executeScheduledTick() {
        schedulerThread.compareAndSet(null, Thread.currentThread());
        if (!canContinueTick()) {
            return;
        }

        inTick.set(true);
        TickDecision decision;
        try {
            HlsWorkerRunOutcome outcome = null;
            RuntimeException unexpectedRuntimeEx = null;
            try {
                outcome = workerUseCase.runOnce();
            } catch (RuntimeException ex) {
                unexpectedRuntimeEx = ex;
            } catch (Error err) {
                consecutiveIdleCount.set(0);
                haltedUnhealthy.set(true);
                running.set(false);
                haltReason.compareAndSet(null, "Fatal JVM error during worker tick: " + err.getClass().getSimpleName());
                lastDecision.set(new TickDecision(
                        false,
                        ScheduleDirectiveKind.HALT_UNKNOWN_OUTCOME,
                        null,
                        "Fatal JVM error during worker tick."
                ));
                shutdownExecutorQuietlyLocked();
                throw err;
            }

            if (unexpectedRuntimeEx != null) {
                consecutiveIdleCount.set(0);
                int errorStreak = consecutiveClaimOrRuntimeErrorCount.updateAndGet(c -> c >= 10 ? 10 : c + 1);
                Duration backoffDelay = computeBoundedClaimErrorBackoff(errorStreak);
                decision = new TickDecision(
                        true,
                        ScheduleDirectiveKind.ERROR_BACKOFF,
                        backoffDelay,
                        "Unexpected runtime exception from runOnce() (consecutive=" + errorStreak + "): "
                                + unexpectedRuntimeEx.getMessage()
                );
                log.warn("HLS worker scheduler caught unexpected exception on tick (consecutive={}); applying error backoff ({}): {}",
                        errorStreak, backoffDelay, unexpectedRuntimeEx.getMessage());
            } else {
                lastOutcome.set(outcome);
                decision = evaluateOutcome(outcome);
            }

            lastDecision.set(decision);
            completedTickCount.incrementAndGet();
            lastTickCompletedAt.set(Instant.now());

            if (!decision.continueScheduling()) {
                if (decision.directiveKind() == ScheduleDirectiveKind.HALT_UNSAFE_DRAIN
                        || decision.directiveKind() == ScheduleDirectiveKind.HALT_UNKNOWN_OUTCOME) {
                    haltedUnhealthy.set(true);
                    haltReason.compareAndSet(null, decision.diagnosticReason());
                    log.error("{}", decision.diagnosticReason());
                } else {
                    log.info("{}", decision.diagnosticReason());
                }
                running.set(false);
                shutdownExecutorQuietlyLocked();
                return;
            }

            scheduleNextTickIfActiveLocked(decision.nextDelay());
        } finally {
            inTick.set(false);
        }
    }

    private boolean canContinueTick() {
        return running.get()
                && !stopRequested.get()
                && !haltedUnhealthy.get()
                && !workerUseCase.isShutdownRequested();
    }

    private void scheduleNextTickIfActiveLocked(Duration nextDelay) {
        synchronized (lifecycleLock) {
            if (!canContinueTick() || schedulerExecutor == null || schedulerExecutor.isShutdown()) {
                return;
            }
            this.pendingTickFuture = schedulerExecutor.schedule(
                    this::executeScheduledTick,
                    nextDelay.toNanos(),
                    TimeUnit.NANOSECONDS
            );
        }
    }

    private void shutdownExecutorQuietlyLocked() {
        synchronized (lifecycleLock) {
            if (pendingTickFuture != null) {
                pendingTickFuture.cancel(false);
            }
            if (schedulerExecutor != null) {
                schedulerExecutor.shutdown();
            }
        }
    }

    private Duration computeBoundedClaimErrorBackoff(int consecutiveErrors) {
        Duration base = policy.errorBackoffInterval();
        if (consecutiveErrors <= 1) {
            return base;
        }
        Duration cap = base.compareTo(Duration.ofMinutes(5)) > 0 ? base : Duration.ofMinutes(5);
        if (cap.compareTo(HlsWorkerSchedulingPolicy.MAX_ERROR_BACKOFF_INTERVAL) > 0) {
            cap = HlsWorkerSchedulingPolicy.MAX_ERROR_BACKOFF_INTERVAL;
        }
        int shift = Math.min(consecutiveErrors - 1, 6);
        long baseMillis = Math.max(1L, base.toMillis());
        long capMillis = Math.max(baseMillis, cap.toMillis());
        long scaled;
        try {
            scaled = Math.multiplyExact(baseMillis, 1L << shift);
        } catch (ArithmeticException overflow) {
            scaled = capMillis;
        }
        return Duration.ofMillis(Math.min(scaled, capMillis));
    }

    private static ScheduledThreadPoolExecutor createDefaultSchedulerExecutor(ThreadFactory threadFactory) {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, threadFactory);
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
}
