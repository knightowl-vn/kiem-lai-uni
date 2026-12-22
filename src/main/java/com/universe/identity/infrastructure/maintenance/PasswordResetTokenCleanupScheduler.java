package com.universe.identity.infrastructure.maintenance;

import com.universe.identity.application.password.CleanupPasswordResetTokensUseCase;
import com.universe.identity.application.password.PasswordResetTokenCleanupResult;
import jakarta.persistence.PersistenceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Scheduled bounded cleanup of expired, used, and revoked password-reset tokens.
 *
 * <p>Disabled by default via {@code identity.password-reset.token-cleanup.schedule.enabled=false}.
 * Default schedule is {@code 0 15 4 * * *} in {@code Asia/Ho_Chi_Minh}, off-peak and staggered
 * from Wiki ({@code 03:00}), Media ({@code 03:30}), and Interaction ({@code 04:00}).
 *
 * <p>Concurrency scope: an in-JVM {@link AtomicBoolean} prevents overlapping runs within a single
 * JVM instance. Multi-instance deployments must enable the schedule on only one designated worker
 * instance (or add a distributed leader lock) to avoid redundant concurrent scans.
 */
@Component
@ConditionalOnProperty(
        name = "identity.password-reset.token-cleanup.schedule.enabled",
        havingValue = "true"
)
public class PasswordResetTokenCleanupScheduler {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetTokenCleanupScheduler.class);

    private final CleanupPasswordResetTokensUseCase useCase;
    private final Duration retention;
    private final int batchSize;
    private final int maxBatchesPerRun;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public PasswordResetTokenCleanupScheduler(
            CleanupPasswordResetTokensUseCase useCase,
            @Value("${identity.password-reset.token-cleanup.retention-hours:24}") int retentionHours,
            @Value("${identity.password-reset.token-cleanup.batch-size:100}") int batchSize,
            @Value("${identity.password-reset.token-cleanup.max-batches-per-run:10}") int maxBatchesPerRun
    ) {
        this.useCase = Objects.requireNonNull(useCase, "CleanupPasswordResetTokensUseCase must not be null");
        if (retentionHours < 1) {
            throw new IllegalArgumentException("retentionHours must be at least 1, given: " + retentionHours);
        }
        if (batchSize <= 0 || batchSize > CleanupPasswordResetTokensUseCase.MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("batchSize must be between 1 and "
                    + CleanupPasswordResetTokensUseCase.MAX_BATCH_SIZE + ", given: " + batchSize);
        }
        if (maxBatchesPerRun <= 0 || maxBatchesPerRun > CleanupPasswordResetTokensUseCase.MAX_BATCHES_PER_RUN) {
            throw new IllegalArgumentException("maxBatchesPerRun must be between 1 and "
                    + CleanupPasswordResetTokensUseCase.MAX_BATCHES_PER_RUN + ", given: " + maxBatchesPerRun);
        }
        this.retention = Duration.ofHours(retentionHours);
        this.batchSize = batchSize;
        this.maxBatchesPerRun = maxBatchesPerRun;
    }

    @Scheduled(
            cron = "${identity.password-reset.token-cleanup.schedule.cron:0 15 4 * * *}",
            zone = "${identity.password-reset.token-cleanup.schedule.zone:Asia/Ho_Chi_Minh}"
    )
    public void runTokenCleanup() {
        if (!running.compareAndSet(false, true)) {
            log.warn("Skipping password reset token cleanup tick because a previous run is still active.");
            return;
        }

        try {
            log.info(
                    "Starting scheduled password reset token cleanup (retentionHours={}, batchSize={}, maxBatchesPerRun={}).",
                    retention.toHours(),
                    batchSize,
                    maxBatchesPerRun
            );
            PasswordResetTokenCleanupResult result = useCase.execute(retention, batchSize, maxBatchesPerRun);
            log.info(
                    "Completed scheduled password reset token cleanup (batches={}, selected={}, deleted={}, reachedBatchCap={}, interrupted={}).",
                    result.batchesExecuted(),
                    result.totalSelected(),
                    result.totalDeleted(),
                    result.reachedBatchCap(),
                    result.interrupted()
            );
        } catch (Exception exception) {
            Throwable rootCause = unwrapRootCause(exception);
            log.error(
                    "Scheduled password reset token cleanup failed safely: failureCategory={} exceptionType={} rootCauseType={}",
                    classifyFailureCategory(exception, rootCause),
                    exception.getClass().getSimpleName(),
                    rootCause.getClass().getSimpleName()
            );
        } finally {
            running.set(false);
        }
    }

    private static Throwable unwrapRootCause(Throwable throwable) {
        Throwable current = throwable;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current;
    }

    private static String classifyFailureCategory(Throwable outer, Throwable root) {
        if (outer instanceof QueryTimeoutException
                || outer instanceof CannotAcquireLockException
                || outer instanceof PessimisticLockingFailureException
                || root instanceof SQLTimeoutException) {
            return "DATABASE_TIMEOUT";
        }
        if (outer instanceof DataAccessResourceFailureException
                || root instanceof SQLTransientConnectionException
                || root instanceof SQLNonTransientConnectionException) {
            return "DATABASE_UNAVAILABLE";
        }
        if (outer instanceof DataAccessException
                || outer instanceof PersistenceException
                || root instanceof SQLException) {
            return "DATA_ACCESS_ERROR";
        }
        return "UNEXPECTED_ERROR";
    }
}
