package com.universe.media.application.hls;

import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Bounded per-attempt lease heartbeat and monotonic wall-clock watchdog (MS-08 HLS-2B3B2).
 *
 * <p>Uses {@code scheduleWithFixedDelay} on a single dedicated daemon thread owned exclusively
 * by this attempt so heartbeats never overlap, never queue unboundedly, never perform background
 * job polling, and terminate cleanly on attempt completion or worker shutdown.
 */
public final class HlsPackagingHeartbeatSupervisor {

    private static final Logger log = LoggerFactory.getLogger(HlsPackagingHeartbeatSupervisor.class);
    private static final long STOP_WAIT_CAP_MILLIS = 5_000L;
    public static final Duration DEFAULT_MIN_PROGRESS_PERSIST_INTERVAL = Duration.ofSeconds(10);

    private final ClaimedVideoPackagingLease lease;
    private final String workerId;
    private final SupervisedHlsPackagingLeaseGuard leaseGuard;
    private final HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase;
    private final Duration leaseDuration;
    private final Duration heartbeatInterval;
    private final Duration maxAttemptDuration;
    private final Duration shutdownGrace;
    private final ClockPort clockPort;
    private final LongSupplier nanoTimeSupplier;
    private final int maxConsecutiveFailures;
    private final long minProgressPersistIntervalNanos;
    private final AtomicBoolean hasPersistedProgress = new AtomicBoolean(false);
    private volatile long lastProgressPersistedNanos = 0L;

    @FunctionalInterface
    interface SchedulerFactory {
        ScheduledExecutorService create(String threadName, Runnable onTerminated);
    }

    private final SchedulerFactory schedulerFactory;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicInteger heartbeatSuccessCount = new AtomicInteger(0);
    private final AtomicInteger heartbeatFailureCount = new AtomicInteger(0);
    private final AtomicInteger consecutiveFailureCount = new AtomicInteger(0);
    private final AtomicInteger inFlightBeatCount = new AtomicInteger(0);
    private final AtomicReference<HlsPackagingLeaseGuard.PhysicalWorkToken> heartbeatOwnershipToken =
            new AtomicReference<>();
    private final Object lifecycleLock = new Object();

    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> heartbeatFuture;
    private ScheduledFuture<?> attemptDeadlineFuture;
    private long attemptDeadlineNanos;

    public HlsPackagingHeartbeatSupervisor(
            ClaimedVideoPackagingLease lease,
            String workerId,
            SupervisedHlsPackagingLeaseGuard leaseGuard,
            HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase,
            HlsWorkerRuntimePolicy policy,
            ClockPort clockPort,
            LongSupplier nanoTimeSupplier
    ) {
        this(
                lease,
                workerId,
                leaseGuard,
                heartbeatUseCase,
                policy,
                clockPort,
                nanoTimeSupplier,
                HlsPackagingHeartbeatSupervisor::createDefaultScheduler
        );
    }

    HlsPackagingHeartbeatSupervisor(
            ClaimedVideoPackagingLease lease,
            String workerId,
            SupervisedHlsPackagingLeaseGuard leaseGuard,
            HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase,
            HlsWorkerRuntimePolicy policy,
            ClockPort clockPort,
            LongSupplier nanoTimeSupplier,
            SchedulerFactory schedulerFactory
    ) {
        this.lease = Objects.requireNonNull(lease, "lease cannot be null.");
        this.workerId = HlsWorkerIdentity.validate(workerId);
        this.leaseGuard = Objects.requireNonNull(leaseGuard, "leaseGuard cannot be null.");
        this.heartbeatUseCase = Objects.requireNonNull(heartbeatUseCase, "heartbeatUseCase cannot be null.");
        Objects.requireNonNull(policy, "policy cannot be null.");
        this.leaseDuration = policy.leaseDuration();
        this.heartbeatInterval = policy.heartbeatInterval();
        this.maxAttemptDuration = policy.resolveMaxAttemptDuration(lease.encodingProfile());
        this.shutdownGrace = policy.shutdownGrace();
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier cannot be null.");
        this.schedulerFactory = Objects.requireNonNull(schedulerFactory, "schedulerFactory cannot be null.");
        long totalAllowedWindowMillis = leaseDuration.toMillis() + policy.offlineComputationGrace().toMillis();
        long beatsInAllowedWindow = Math.max(1L, totalAllowedWindowMillis / Math.max(1L, heartbeatInterval.toMillis()));
        this.maxConsecutiveFailures = (int) Math.min(Integer.MAX_VALUE, Math.max(4L, beatsInAllowedWindow * 2L));
        this.minProgressPersistIntervalNanos = DEFAULT_MIN_PROGRESS_PERSIST_INTERVAL.toNanos();
    }

    public void start() {
        synchronized (lifecycleLock) {
            if (stopped.get() || !started.compareAndSet(false, true)) {
                return;
            }
            long startNanos = nanoTimeSupplier.getAsLong();
            long maxAttemptNanos = maxAttemptDuration.toNanos();
            this.attemptDeadlineNanos = addNanosSaturating(startNanos, maxAttemptNanos);

            HlsPackagingLeaseGuard.PhysicalWorkToken token =
                    leaseGuard.acquirePhysicalWorkToken("heartbeat-supervisor:" + lease.jobId());
            this.heartbeatOwnershipToken.set(token);

            String threadName = "hls-hb-" + lease.jobId().toString().substring(0, 8) + "-g" + lease.leaseGeneration();
            try {
                ScheduledExecutorService created = schedulerFactory.create(threadName, this::releaseHeartbeatOwnershipToken);
                this.scheduler = Objects.requireNonNull(created, "schedulerFactory returned null scheduler.");

                long intervalNanos = Math.max(1L, heartbeatInterval.toNanos());
                this.heartbeatFuture = created.scheduleWithFixedDelay(
                        this::runBeatSafely,
                        intervalNanos,
                        intervalNanos,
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
                        releaseHeartbeatOwnershipToken();
                    }
                } else {
                    releaseHeartbeatOwnershipToken();
                }
                throw startupFailure;
            }
        }
    }

    /**
     * Executes a single heartbeat cycle cleanly (package-visible/public for deterministic verification).
     */
    public void beatOnce() {
        if (stopped.get() || leaseGuard.isCancelled()) {
            cancelScheduledTasks();
            return;
        }
        if (isAttemptDeadlineElapsed()) {
            onAttemptDeadlineReached();
            return;
        }
        if (!leaseGuard.isLocalComputationAllowed()) {
            leaseGuard.cancelAndInterrupt(
                    SupervisedHlsPackagingLeaseGuard.CancellationCause.LEASE_DEADLINE_EXCEEDED,
                    "Confirmed lease safety deadline (and any bounded offline computation grace) reached for job ["
                            + lease.jobId() + "]."
            );
            cancelScheduledTasks();
            return;
        }

        if (!inFlightBeatCount.compareAndSet(0, 1)) {
            return;
        }
        try {
            final Instant beatStart = clockPort.now();
            final Instant conservativeCandidateExpiry;
            try {
                conservativeCandidateExpiry = beatStart.plus(leaseDuration);
            } catch (ArithmeticException | DateTimeException overflow) {
                leaseGuard.cancelAndInterrupt(
                        SupervisedHlsPackagingLeaseGuard.CancellationCause.LEASE_DEADLINE_EXCEEDED,
                        "Heartbeat lease extension overflowed Instant bounds."
                );
                cancelScheduledTasks();
                return;
            }

            HlsPackagingProgressSnapshot progressSnapshot = leaseGuard.latestProgress().orElse(null);
            long beatNanos = nanoTimeSupplier.getAsLong();
            boolean shouldPersistProgress = progressSnapshot != null
                    && (!hasPersistedProgress.get()
                            || (beatNanos - lastProgressPersistedNanos) >= minProgressPersistIntervalNanos);
            boolean renewed;
            if (shouldPersistProgress) {
                renewed = heartbeatUseCase.executeWithProgress(
                        lease.jobId(),
                        lease.packagingMode(),
                        workerId,
                        lease.leaseGeneration(),
                        leaseDuration,
                        progressSnapshot
                );
                if (renewed) {
                    lastProgressPersistedNanos = beatNanos;
                    hasPersistedProgress.set(true);
                }
            } else if (lease.packagingMode() == MediaVideoPackagingMode.LEGACY) {
                renewed = heartbeatUseCase.execute(
                        lease.jobId(),
                        workerId,
                        lease.leaseGeneration(),
                        leaseDuration
                );
            } else {
                renewed = heartbeatUseCase.execute(
                        lease.jobId(),
                        lease.packagingMode(),
                        workerId,
                        lease.leaseGeneration(),
                        leaseDuration
                );
            }
            if (renewed) {
                heartbeatSuccessCount.incrementAndGet();
                consecutiveFailureCount.set(0);
                if (!stopped.get() && !leaseGuard.isCancelled()) {
                    leaseGuard.recordConfirmedRenewal(lease.leaseGeneration(), conservativeCandidateExpiry);
                }
            } else {
                heartbeatFailureCount.incrementAndGet();
                boolean canReconcileExpiredUnreclaimed = leaseGuard.isTransientDbUnavailable()
                        && !leaseGuard.offlineComputationGrace().isZero()
                        && leaseGuard.isLocalComputationAllowed();
                if (canReconcileExpiredUnreclaimed) {
                    HeartbeatMediaVideoPackagingJobUseCase.LeaseReconciliationStatus recon =
                            heartbeatUseCase.inspectLeaseReconciliationStatus(
                                    lease.jobId(),
                                    lease.packagingMode(),
                                    workerId,
                                    lease.leaseGeneration()
                            );
                    if (recon == HeartbeatMediaVideoPackagingJobUseCase.LeaseReconciliationStatus.STILL_OWNED_EXPIRED_UNRECLAIMED
                            || recon == HeartbeatMediaVideoPackagingJobUseCase.LeaseReconciliationStatus.STILL_LIVE) {
                        log.warn("Heartbeat renewal returned 0 for job [{}], gen={} after transient DB outage, "
                                        + "but authoritative status is {} (unreclaimed, uncancelled). Preserving confirmed expiry ({}) "
                                        + "without extending lease so local FFmpeg may finish and seal checkpoint within offline grace.",
                                lease.jobId(), lease.leaseGeneration(), recon, leaseGuard.confirmedLeaseExpiresAt());
                        return;
                    }
                }
                leaseGuard.cancelAndInterrupt(
                        SupervisedHlsPackagingLeaseGuard.CancellationCause.HEARTBEAT_REJECTED,
                        "Heartbeat rejected for job [" + lease.jobId() + "], generation=" + lease.leaseGeneration()
                );
                cancelScheduledTasks();
            }
        } catch (Throwable ex) {
            if (ex instanceof VirtualMachineError vmError) {
                throw vmError;
            }
            heartbeatFailureCount.incrementAndGet();
            int consecutive = consecutiveFailureCount.incrementAndGet();
            leaseGuard.recordTransientHeartbeatFailure(sanitizeError(ex));
            if (!leaseGuard.isLocalComputationAllowed() || consecutive >= maxConsecutiveFailures) {
                leaseGuard.cancelAndInterrupt(
                        SupervisedHlsPackagingLeaseGuard.CancellationCause.LEASE_DEADLINE_EXCEEDED,
                        "Heartbeat unable to confirm renewal after " + consecutive
                                + " consecutive failure(s): " + sanitizeError(ex)
                );
                cancelScheduledTasks();
            } else {
                log.warn("Transient heartbeat failure #{} for job [{}], gen={} (confirmedLeaseExpiresAt={} preserved; "
                                + "leaseLive={}, offlineLocalGraceActive={}): {}",
                        consecutive,
                        lease.jobId(),
                        lease.leaseGeneration(),
                        leaseGuard.confirmedLeaseExpiresAt(),
                        leaseGuard.isLeaseConsideredLive(),
                        !leaseGuard.isLeaseConsideredLive() && leaseGuard.isLocalComputationAllowed(),
                        sanitizeError(ex));
            }
        } finally {
            inFlightBeatCount.set(0);
        }
    }

    public boolean stop() {
        ScheduledExecutorService exec;
        if (!stopped.compareAndSet(false, true)) {
            synchronized (lifecycleLock) {
                cancelScheduledTasksLocked();
                exec = this.scheduler;
            }
            if (exec == null || exec.isTerminated()) {
                releaseHeartbeatOwnershipToken();
                return true;
            }
            return false;
        }
        synchronized (lifecycleLock) {
            cancelScheduledTasksLocked();
            exec = this.scheduler;
        }
        if (exec == null) {
            releaseHeartbeatOwnershipToken();
            return true;
        }
        boolean interrupted = false;
        try {
            exec.shutdown();
            long waitMillis = Math.min(STOP_WAIT_CAP_MILLIS, Math.max(50L, shutdownGrace.toMillis()));
            if (!exec.awaitTermination(waitMillis, TimeUnit.MILLISECONDS)) {
                exec.shutdownNow();
                long forceWaitMillis = Math.min(500L, waitMillis);
                if (!exec.awaitTermination(forceWaitMillis, TimeUnit.MILLISECONDS)) {
                    return false;
                }
            }
            releaseHeartbeatOwnershipToken();
            return true;
        } catch (InterruptedException ie) {
            interrupted = true;
            exec.shutdownNow();
            if (exec.isTerminated()) {
                releaseHeartbeatOwnershipToken();
                return true;
            }
            return false;
        } catch (Throwable cleanupEx) {
            try {
                exec.shutdownNow();
            } catch (Throwable ignored) {
            }
            if (exec.isTerminated()) {
                releaseHeartbeatOwnershipToken();
            }
            throw cleanupEx;
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void releaseHeartbeatOwnershipToken() {
        HlsPackagingLeaseGuard.PhysicalWorkToken token = heartbeatOwnershipToken.getAndSet(null);
        if (token != null) {
            try {
                token.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static ScheduledExecutorService createDefaultScheduler(String threadName, Runnable onTerminated) {
        ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, threadName);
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

    Duration effectiveMaxAttemptDuration() {
        return maxAttemptDuration;
    }

    public int heartbeatSuccessCount() {
        return heartbeatSuccessCount.get();
    }

    public int heartbeatFailureCount() {
        return heartbeatFailureCount.get();
    }

    public boolean isStopped() {
        return stopped.get();
    }

    public boolean isSchedulerTerminated() {
        ScheduledExecutorService exec;
        synchronized (lifecycleLock) {
            exec = this.scheduler;
        }
        return exec == null || exec.isTerminated();
    }

    private void runBeatSafely() {
        try {
            beatOnce();
        } catch (Throwable uncaught) {
            log.warn("Unexpected error inside heartbeat supervisor loop for job [{}]: {}",
                    lease.jobId(), sanitizeError(uncaught));
        }
    }

    private void onAttemptDeadlineReached() {
        if (stopped.get()) {
            return;
        }
        leaseGuard.cancelAndInterrupt(
                SupervisedHlsPackagingLeaseGuard.CancellationCause.ATTEMPT_TIMEOUT,
                "Worker attempt wall-clock budget (" + maxAttemptDuration + ") exceeded for job [" + lease.jobId() + "]."
        );
        cancelScheduledTasks();
    }

    private boolean isAttemptDeadlineElapsed() {
        return started.get() && (nanoTimeSupplier.getAsLong() - attemptDeadlineNanos) >= 0L;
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
        if (attemptDeadlineFuture != null) {
            attemptDeadlineFuture.cancel(false);
        }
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

    private static String sanitizeError(Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.isBlank()) {
            return t.getClass().getSimpleName();
        }
        String trimmed = msg.trim();
        return trimmed.length() > 300 ? trimmed.substring(0, 300) : trimmed;
    }
}
