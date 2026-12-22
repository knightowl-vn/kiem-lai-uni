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
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Bounded in-memory asynchronous dispatcher for post-commit password-reset email delivery.
 *
 * <p><strong>Architectural guarantees and explicit tradeoffs:</strong>
 * <ul>
 *   <li>Uses bounded worker threads and a bounded queue with {@link ThreadPoolExecutor.AbortPolicy};
 *       never falls back to synchronous SMTP on the HTTP caller thread.</li>
 *   <li>Performs at most {@code maxTransientRetries} retry ONLY for pre-DATA
 *       {@link PasswordResetEmailFailureCategory#CONNECTION_FAILED} errors after verifying the
 *       token is still active and unexpired (preventing stale or duplicate emails).</li>
 *   <li>Pending in-memory deliveries are NOT durable across abrupt JVM termination ({@code SIGKILL});
 *       graceful shutdown drains in-flight tasks up to {@code awaitTerminationSeconds}.</li>
 * </ul>
 */
@Component
public class BoundedPasswordResetEmailDispatcher
        implements PasswordResetEmailDispatcherPort, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(BoundedPasswordResetEmailDispatcher.class);

    private final PasswordResetEmailPort emailPort;
    private final PasswordResetMailHealthPort healthPort;
    private final PasswordResetTokenIssuer tokenIssuer;
    private final ClockPort clockPort;
    private final ThreadPoolTaskExecutor ownedExecutor;
    private final Executor executor;
    private final int maxTransientRetries;
    private final long retryDelayMs;
    private final Consumer<PasswordResetDeliveryOutcome> outcomeObserver;
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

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
        this.maxTransientRetries = Math.max(0, maxTransientRetries);
        this.retryDelayMs = Math.max(0L, retryDelayMs);
        this.outcomeObserver = outcome -> {};
        this.ownedExecutor = createBoundedExecutor(
                Math.max(1, corePoolSize),
                Math.max(Math.max(1, corePoolSize), maxPoolSize),
                Math.max(1, queueCapacity),
                Math.max(1, awaitTerminationSeconds)
        );
        this.executor = this.ownedExecutor;
    }

    /**
     * Package/test constructor allowing deterministic custom executors and outcome inspection.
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
        this.emailPort = Objects.requireNonNull(emailPort, "emailPort must not be null");
        this.healthPort = Objects.requireNonNull(healthPort, "healthPort must not be null");
        this.tokenIssuer = Objects.requireNonNull(tokenIssuer, "tokenIssuer must not be null");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort must not be null");
        this.ownedExecutor = null;
        this.executor = Objects.requireNonNull(executor, "executor must not be null");
        this.maxTransientRetries = Math.max(0, maxTransientRetries);
        this.retryDelayMs = Math.max(0L, retryDelayMs);
        this.outcomeObserver = outcomeObserver == null ? outcome -> {} : outcomeObserver;
    }

    @Override
    public boolean isSaturated() {
        if (shuttingDown.get()) {
            return true;
        }
        if (ownedExecutor == null) {
            return false;
        }
        ThreadPoolExecutor nativePool = ownedExecutor.getThreadPoolExecutor();
        return nativePool.getQueue().remainingCapacity() == 0
                && nativePool.getActiveCount() >= nativePool.getMaximumPoolSize();
    }

    @Override
    public PasswordResetDispatchSubmission dispatch(PasswordResetDispatchTask task) {
        Objects.requireNonNull(task, "task must not be null");

        if (shuttingDown.get()) {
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
            executor.execute(() -> executeDelivery(task));
            return PasswordResetDispatchSubmission.QUEUED;
        } catch (RejectedExecutionException rejected) {
            log.error(
                    "Password reset email dispatch queue saturated: outcome={} userId={} tokenId={}",
                    PasswordResetDeliveryOutcome.QUEUE_SATURATED,
                    task.userId(),
                    task.tokenId()
            );
            outcomeObserver.accept(PasswordResetDeliveryOutcome.QUEUE_SATURATED);
            return PasswordResetDispatchSubmission.QUEUE_SATURATED;
        }
    }

    PasswordResetDeliveryOutcome executeDelivery(PasswordResetDispatchTask task) {
        int attempt = 0;
        while (true) {
            Instant now = clockPort.now();
            if (shuttingDown.get()) {
                healthPort.releaseUnusedProbe(now);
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
                healthPort.releaseUnusedProbe(now);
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
                healthPort.recordSuccess(clockPort.now());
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
                    healthPort.releaseUnusedProbe(clockPort.now());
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
                        && !shuttingDown.get()) {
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
                        healthPort.releaseUnusedProbe(clockPort.now());
                        outcomeObserver.accept(PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED);
                        return PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED;
                    }
                    continue;
                }

                healthPort.recordProviderFailure(category, clockPort.now());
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

    private boolean sleepBeforeRetry() {
        if (retryDelayMs <= 0L) {
            return true;
        }
        try {
            Thread.sleep(retryDelayMs);
            return !shuttingDown.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    @Override
    public void destroy() {
        shuttingDown.set(true);
        if (ownedExecutor != null) {
            ownedExecutor.shutdown();
        }
    }

    private static ThreadPoolTaskExecutor createBoundedExecutor(
            int corePoolSize,
            int maxPoolSize,
            int queueCapacity,
            int awaitTerminationSeconds
    ) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix("pwd-reset-mail-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(awaitTerminationSeconds);
        executor.setDaemon(false);
        executor.initialize();
        return executor;
    }
}
