package com.universe.identity.infrastructure.email;

import com.universe.identity.application.password.PasswordResetTokenIssuer;
import com.universe.identity.application.ports.PasswordResetDeliveryOutcome;
import com.universe.identity.application.ports.PasswordResetDispatchSubmission;
import com.universe.identity.application.ports.PasswordResetDispatchTask;
import com.universe.identity.application.ports.PasswordResetEmailDeliveryException;
import com.universe.identity.application.ports.PasswordResetEmailDispatcherPort;
import com.universe.identity.application.ports.PasswordResetEmailFailureCategory;
import com.universe.identity.application.ports.PasswordResetEmailPort;
import com.universe.identity.application.ports.PasswordResetMailHealthPort;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Bounded in-memory asynchronous dispatcher for post-commit password-reset email delivery
 * with atomic pre-issuance capacity reservation.
 *
 * <p><strong>Architectural guarantees and explicit tradeoffs:</strong>
 * <ul>
 *   <li>Atomic {@link #tryReserve()} bounds total {@code pendingReservations + queued + running <= maxCapacity}
 *       strictly BEFORE token issuance so queue saturation never silently revokes an existing usable token.</li>
 *   <li>Backing worker pool queue capacity matches {@code maxCapacity} with {@link ThreadPoolExecutor.AbortPolicy},
 *       preventing post-reservation queue rejections and never falling back to synchronous SMTP on the HTTP thread.</li>
 *   <li>Every health-gate callback passes the task's {@code probeGeneration} so non-probe or stale tasks can never
 *       clobber another worker's active recovery probe.</li>
 *   <li>Pending in-memory deliveries are NOT durable across abrupt JVM termination ({@code SIGKILL});
 *       graceful shutdown stops new reservations, briefly drains active pre-commit reservations, and awaits
 *       in-flight tasks up to {@code awaitTerminationSeconds}.</li>
 * </ul>
 */
@Component
public class BoundedPasswordResetEmailDispatcher
        implements PasswordResetEmailDispatcherPort, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(BoundedPasswordResetEmailDispatcher.class);
    private static final int WORKER_KEEP_ALIVE_SECONDS = 60;
    private static final long MAX_PENDING_RESERVATION_DRAIN_MS = 2_000L;

    private final PasswordResetEmailPort emailPort;
    private final PasswordResetMailHealthPort healthPort;
    private final PasswordResetTokenIssuer tokenIssuer;
    private final ClockPort clockPort;
    private final ThreadPoolTaskExecutor ownedExecutor;
    private final Executor executor;
    private final int maxCapacity;
    private final int awaitTerminationSeconds;
    private final int maxTransientRetries;
    private final long retryDelayMs;
    private final Consumer<PasswordResetDeliveryOutcome> outcomeObserver;

    private final Object capacityLock = new Object();
    private final AtomicLong reservationSeq = new AtomicLong();
    private int inFlightSlots;
    private int pendingReservations;
    private boolean shuttingDown;
    private boolean executorShutdownStarted;

    @Autowired
    public BoundedPasswordResetEmailDispatcher(
            PasswordResetEmailPort emailPort,
            PasswordResetMailHealthPort healthPort,
            PasswordResetTokenIssuer tokenIssuer,
            ClockPort clockPort,
            @Value("${identity.password-reset.mail.dispatch.core-pool-size:2}") int corePoolSize,
            @Value("${identity.password-reset.mail.dispatch.max-pool-size:4}") int maxPoolSize,
            @Value("${identity.password-reset.mail.dispatch.queue-capacity:50}") int queueCapacity,
            @Value("${identity.password-reset.mail.dispatch.await-termination-seconds:10}") int awaitTerminationSeconds,
            @Value("${identity.password-reset.mail.dispatch.max-transient-retries:1}") int maxTransientRetries,
            @Value("${identity.password-reset.mail.dispatch.retry-delay-ms:500}") long retryDelayMs
    ) {
        this.emailPort = Objects.requireNonNull(emailPort, "emailPort must not be null");
        this.healthPort = Objects.requireNonNull(healthPort, "healthPort must not be null");
        this.tokenIssuer = Objects.requireNonNull(tokenIssuer, "tokenIssuer must not be null");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort must not be null");
        int effectiveCore = Math.max(1, corePoolSize);
        int effectiveMax = Math.max(effectiveCore, maxPoolSize);
        int effectiveQueue = Math.max(1, queueCapacity);
        this.maxCapacity = Math.addExact(effectiveMax, effectiveQueue);
        this.awaitTerminationSeconds = Math.max(1, awaitTerminationSeconds);
        this.maxTransientRetries = Math.max(0, maxTransientRetries);
        this.retryDelayMs = Math.max(0L, retryDelayMs);
        this.outcomeObserver = outcome -> {};
        this.ownedExecutor = createBoundedExecutor(
                effectiveMax,
                this.maxCapacity,
                this.awaitTerminationSeconds
        );
        this.executor = this.ownedExecutor;
    }

    /**
     * Package/test constructor allowing deterministic custom executors and outcome inspection
     * with capacity inferred from the provided executor.
     */
    public BoundedPasswordResetEmailDispatcher(
            PasswordResetEmailPort emailPort,
            PasswordResetMailHealthPort healthPort,
            PasswordResetTokenIssuer tokenIssuer,
            ClockPort clockPort,
            Executor executor,
            int maxTransientRetries,
            long retryDelayMs,
            Consumer<PasswordResetDeliveryOutcome> outcomeObserver
    ) {
        this(
                emailPort,
                healthPort,
                tokenIssuer,
                clockPort,
                executor,
                inferCapacity(executor),
                maxTransientRetries,
                retryDelayMs,
                outcomeObserver
        );
    }

    /**
     * Package/test constructor with explicit hard capacity bound for deterministic concurrency tests.
     */
    public BoundedPasswordResetEmailDispatcher(
            PasswordResetEmailPort emailPort,
            PasswordResetMailHealthPort healthPort,
            PasswordResetTokenIssuer tokenIssuer,
            ClockPort clockPort,
            Executor executor,
            int maxCapacity,
            int maxTransientRetries,
            long retryDelayMs,
            Consumer<PasswordResetDeliveryOutcome> outcomeObserver
    ) {
        this.emailPort = Objects.requireNonNull(emailPort, "emailPort must not be null");
        this.healthPort = Objects.requireNonNull(healthPort, "healthPort must not be null");
        this.tokenIssuer = Objects.requireNonNull(tokenIssuer, "tokenIssuer must not be null");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort must not be null");
        this.ownedExecutor = null;
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
        this.maxCapacity = Math.max(1, maxCapacity);
        this.awaitTerminationSeconds = 1;
        this.maxTransientRetries = Math.max(0, maxTransientRetries);
        this.retryDelayMs = Math.max(0L, retryDelayMs);
        this.outcomeObserver = outcomeObserver == null ? outcome -> {} : outcomeObserver;
    }

    @Override
    public boolean isSaturated() {
        synchronized (capacityLock) {
            return shuttingDown || inFlightSlots >= maxCapacity;
        }
    }

    @Override
    public Optional<DispatchReservation> tryReserve() {
        synchronized (capacityLock) {
            if (shuttingDown || inFlightSlots >= maxCapacity) {
                return Optional.empty();
            }
            inFlightSlots++;
            pendingReservations++;
            return Optional.of(new ReservationHandle(reservationSeq.incrementAndGet()));
        }
    }

    @Override
    public PasswordResetDispatchSubmission dispatch(PasswordResetDispatchTask task) {
        Objects.requireNonNull(task, "task must not be null");

        boolean wasShuttingDown;
        Optional<DispatchReservation> maybeReservation;
        synchronized (capacityLock) {
            wasShuttingDown = shuttingDown;
            if (shuttingDown || inFlightSlots >= maxCapacity) {
                maybeReservation = Optional.empty();
            } else {
                inFlightSlots++;
                pendingReservations++;
                maybeReservation = Optional.of(new ReservationHandle(reservationSeq.incrementAndGet()));
            }
        }

        if (maybeReservation.isEmpty()) {
            PasswordResetDeliveryOutcome outcome = wasShuttingDown
                    ? PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED
                    : PasswordResetDeliveryOutcome.QUEUE_SATURATED;
            healthPort.releaseUnusedProbe(task.probeGeneration(), clockPort.now());
            if (wasShuttingDown) {
                log.warn(
                        "Password reset email dispatch skipped during shutdown: outcome={} userId={} tokenId={}",
                        outcome,
                        task.userId(),
                        task.tokenId()
                );
            } else {
                log.error(
                        "Password reset email dispatch queue saturated: outcome={} userId={} tokenId={}",
                        outcome,
                        task.userId(),
                        task.tokenId()
                );
            }
            outcomeObserver.accept(outcome);
            return PasswordResetDispatchSubmission.QUEUE_SATURATED;
        }

        DispatchReservation reservation = maybeReservation.get();
        try {
            return dispatch(reservation, task);
        } finally {
            reservation.release();
        }
    }

    @Override
    public PasswordResetDispatchSubmission dispatch(
            DispatchReservation reservation,
            PasswordResetDispatchTask task
    ) {
        Objects.requireNonNull(reservation, "reservation must not be null");
        Objects.requireNonNull(task, "task must not be null");
        if (!(reservation instanceof ReservationHandle handle) || !handle.belongsTo(this)) {
            throw new IllegalArgumentException("reservation does not belong to this dispatcher");
        }

        boolean rejectedByShutdown = false;
        synchronized (capacityLock) {
            if (handle.state != ReservationState.RESERVED) {
                throw new IllegalStateException("Dispatch reservation has already been consumed or released");
            }
            handle.state = ReservationState.SUBMITTED;
            pendingReservations--;
            if (executorShutdownStarted || (ownedExecutor == null && shuttingDown)) {
                inFlightSlots--;
                rejectedByShutdown = true;
            }
            capacityLock.notifyAll();
        }

        if (rejectedByShutdown) {
            healthPort.releaseUnusedProbe(task.probeGeneration(), clockPort.now());
            log.warn(
                    "Password reset email dispatch skipped during shutdown: outcome={} userId={} tokenId={}",
                    PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED,
                    task.userId(),
                    task.tokenId()
            );
            outcomeObserver.accept(PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED);
            return PasswordResetDispatchSubmission.QUEUE_SATURATED;
        }

        try {
            executor.execute(() -> {
                try {
                    executeDelivery(task);
                } finally {
                    releaseSubmittedSlot();
                }
            });
            return PasswordResetDispatchSubmission.QUEUED;
        } catch (RejectedExecutionException rejected) {
            releaseSubmittedSlot();
            healthPort.releaseUnusedProbe(task.probeGeneration(), clockPort.now());
            boolean isShutdownNow;
            synchronized (capacityLock) {
                isShutdownNow = shuttingDown;
            }
            PasswordResetDeliveryOutcome outcome = isShutdownNow
                    ? PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED
                    : PasswordResetDeliveryOutcome.QUEUE_SATURATED;
            log.error(
                    "Password reset email executor rejected reserved task: outcome={} userId={} tokenId={}",
                    outcome,
                    task.userId(),
                    task.tokenId()
            );
            outcomeObserver.accept(outcome);
            return PasswordResetDispatchSubmission.QUEUE_SATURATED;
        }
    }

    PasswordResetDeliveryOutcome executeDelivery(PasswordResetDispatchTask task) {
        int attempt = 0;
        while (true) {
            Instant now = clockPort.now();
            if (isShuttingDownNow()) {
                healthPort.releaseUnusedProbe(task.probeGeneration(), now);
                log.warn(
                        "Password reset delivery aborted on shutdown: outcome={} userId={} tokenId={}",
                        PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED,
                        task.userId(),
                        task.tokenId()
                );
                outcomeObserver.accept(PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED);
                return PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED;
            }

            boolean delayedOrRetry = attempt > 0
                    || !Duration.between(task.issuedAt(), now).minusSeconds(5).isNegative();
            if (!task.expiresAt().isAfter(now)
                    || (delayedOrRetry && !tokenIssuer.isTokenStillActive(task.tokenId(), now))) {
                healthPort.releaseUnusedProbe(task.probeGeneration(), now);
                log.info(
                        "Password reset delivery dropped because token is stale or revoked: outcome={} userId={} tokenId={}",
                        PasswordResetDeliveryOutcome.DROPPED_STALE_TOKEN,
                        task.userId(),
                        task.tokenId()
                );
                outcomeObserver.accept(PasswordResetDeliveryOutcome.DROPPED_STALE_TOKEN);
                return PasswordResetDeliveryOutcome.DROPPED_STALE_TOKEN;
            }

            try {
                emailPort.sendPasswordResetEmail(task.recipientEmail(), task.resetLink());
                healthPort.recordSuccess(task.probeGeneration(), clockPort.now());
                PasswordResetDeliveryOutcome outcome = attempt == 0
                        ? PasswordResetDeliveryOutcome.DELIVERED
                        : PasswordResetDeliveryOutcome.DEFERRED_RETRY_DELIVERED;
                log.info(
                        "Password reset email handed off to SMTP: outcome={} userId={} tokenId={} attempts={}",
                        outcome,
                        task.userId(),
                        task.tokenId(),
                        attempt + 1
                );
                outcomeObserver.accept(outcome);
                return outcome;
            } catch (PasswordResetEmailDeliveryException deliveryException) {
                PasswordResetEmailFailureCategory category = deliveryException.getCategory();
                if (category == PasswordResetEmailFailureCategory.RECIPIENT_REJECTED) {
                    healthPort.releaseUnusedProbe(task.probeGeneration(), clockPort.now());
                    log.warn(
                            "Password reset email rejected for recipient: outcome={} category={} sourceType={} userId={} tokenId={}",
                            PasswordResetDeliveryOutcome.FAILED_RECIPIENT_REJECTED,
                            category,
                            deliveryException.getSourceExceptionType(),
                            task.userId(),
                            task.tokenId()
                    );
                    outcomeObserver.accept(PasswordResetDeliveryOutcome.FAILED_RECIPIENT_REJECTED);
                    return PasswordResetDeliveryOutcome.FAILED_RECIPIENT_REJECTED;
                }

                if (category.isSafeToRetryBeforeData()
                        && attempt < maxTransientRetries
                        && !isShuttingDownNow()) {
                    attempt++;
                    log.warn(
                            "Transient pre-DATA SMTP failure; scheduling bounded retry {}/{}: category={} userId={} tokenId={}",
                            attempt,
                            maxTransientRetries,
                            category,
                            task.userId(),
                            task.tokenId()
                    );
                    if (!sleepBeforeRetry()) {
                        healthPort.releaseUnusedProbe(task.probeGeneration(), clockPort.now());
                        outcomeObserver.accept(PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED);
                        return PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED;
                    }
                    continue;
                }

                healthPort.recordProviderFailure(task.probeGeneration(), category, clockPort.now());
                log.error(
                        "Password reset email delivery failed: outcome={} category={} sourceType={} userId={} tokenId={} attempts={}",
                        PasswordResetDeliveryOutcome.FAILED_PROVIDER_UNAVAILABLE,
                        category,
                        deliveryException.getSourceExceptionType(),
                        task.userId(),
                        task.tokenId(),
                        attempt + 1
                );
                outcomeObserver.accept(PasswordResetDeliveryOutcome.FAILED_PROVIDER_UNAVAILABLE);
                return PasswordResetDeliveryOutcome.FAILED_PROVIDER_UNAVAILABLE;
            } catch (RuntimeException unexpected) {
                healthPort.recordProviderFailure(
                        task.probeGeneration(),
                        PasswordResetEmailFailureCategory.UNEXPECTED_TRANSPORT_ERROR,
                        clockPort.now()
                );
                log.error(
                        "Unexpected runtime error during password reset email dispatch: outcome={} exceptionType={} userId={} tokenId={}",
                        PasswordResetDeliveryOutcome.FAILED_PROVIDER_UNAVAILABLE,
                        unexpected.getClass().getSimpleName(),
                        task.userId(),
                        task.tokenId()
                );
                outcomeObserver.accept(PasswordResetDeliveryOutcome.FAILED_PROVIDER_UNAVAILABLE);
                return PasswordResetDeliveryOutcome.FAILED_PROVIDER_UNAVAILABLE;
            }
        }
    }

    public int getInFlightSlots() {
        synchronized (capacityLock) {
            return inFlightSlots;
        }
    }

    public int getPendingReservations() {
        synchronized (capacityLock) {
            return pendingReservations;
        }
    }

    private boolean isShuttingDownNow() {
        synchronized (capacityLock) {
            return shuttingDown;
        }
    }

    private void releaseSubmittedSlot() {
        synchronized (capacityLock) {
            if (inFlightSlots > 0) {
                inFlightSlots--;
            }
            capacityLock.notifyAll();
        }
    }

    private boolean sleepBeforeRetry() {
        if (retryDelayMs <= 0L) {
            return true;
        }
        try {
            Thread.sleep(retryDelayMs);
            return !isShuttingDownNow();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void destroy() {
        long drainBudgetMs = Math.min(awaitTerminationSeconds * 1_000L, MAX_PENDING_RESERVATION_DRAIN_MS);
        long deadlineNanos = System.nanoTime() + Duration.ofMillis(drainBudgetMs).toNanos();
        synchronized (capacityLock) {
            shuttingDown = true;
            while (pendingReservations > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                long waitMs = Math.max(1L, remainingNanos / 1_000_000L);
                try {
                    capacityLock.wait(waitMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            executorShutdownStarted = true;
        }
        if (ownedExecutor != null) {
            ownedExecutor.shutdown();
        }
    }

    private static int inferCapacity(Executor executor) {
        if (executor instanceof ThreadPoolExecutor pool) {
            long total = (long) pool.getMaximumPoolSize()
                    + pool.getQueue().size()
                    + pool.getQueue().remainingCapacity();
            return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, total));
        }
        return Integer.MAX_VALUE;
    }

    private static ThreadPoolTaskExecutor createBoundedExecutor(
            int maxPoolSize,
            int maxCapacity,
            int awaitTerminationSeconds
    ) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        // Set core == max with core thread timeout so workers scale immediately up to maxPoolSize
        // while backing queue capacity matches maxCapacity (guaranteeing zero post-reservation saturation).
        executor.setCorePoolSize(maxPoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setAllowCoreThreadTimeOut(true);
        executor.setKeepAliveSeconds(WORKER_KEEP_ALIVE_SECONDS);
        executor.setQueueCapacity(maxCapacity);
        executor.setThreadNamePrefix("pwd-reset-mail-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(awaitTerminationSeconds);
        executor.setDaemon(false);
        executor.initialize();
        return executor;
    }

    private enum ReservationState {
        RESERVED,
        SUBMITTED,
        RELEASED
    }

    private final class ReservationHandle implements DispatchReservation {

        private final long id;
        private ReservationState state = ReservationState.RESERVED;

        ReservationHandle(long id) {
            this.id = id;
        }

        boolean belongsTo(BoundedPasswordResetEmailDispatcher candidate) {
            return BoundedPasswordResetEmailDispatcher.this == candidate;
        }

        @Override
        public long reservationId() {
            return id;
        }

        @Override
        public void release() {
            synchronized (capacityLock) {
                if (state != ReservationState.RESERVED) {
                    return;
                }
                state = ReservationState.RELEASED;
                if (pendingReservations > 0) {
                    pendingReservations--;
                }
                if (inFlightSlots > 0) {
                    inFlightSlots--;
                }
                capacityLock.notifyAll();
            }
        }
    }
}
