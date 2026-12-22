package com.universe.identity.application.password;

import com.universe.identity.application.ports.PasswordResetTokenCleanupBatchResult;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Bounded, retention-aware cleanup use case for expired, used, and revoked password-reset tokens.
 *
 * <p>Intentionally NOT {@code @Transactional}: each batch commits in its own short
 * {@code REQUIRES_NEW} transaction inside {@link PasswordResetTokenRepositoryPort#deleteExpiredOrInactiveBatch}
 * so JDBC connections are never held across multi-batch loops and partial progress is preserved
 * if a transient database timeout occurs on a later batch.
 *
 * <p>Retention policy: only rows whose {@code expires_at < cutoff},
 * {@code (used_at IS NOT NULL AND used_at < cutoff)}, or
 * {@code (revoked_at IS NOT NULL AND revoked_at < cutoff)} are eligible, where
 * {@code cutoff = clockPort.now() - retention} and {@code retention >= 1 hour}.
 * Currently usable active tokens ({@code used_at IS NULL AND revoked_at IS NULL AND expires_at > now})
 * are mathematically disjoint from the cleanup predicate and are never eligible.
 */
@Service
public class CleanupPasswordResetTokensUseCase {

    private static final Logger log = LoggerFactory.getLogger(CleanupPasswordResetTokensUseCase.class);

    public static final Duration MIN_RETENTION = Duration.ofHours(1);
    public static final int MAX_BATCH_SIZE = 1000;
    public static final int MAX_BATCHES_PER_RUN = 100;

    private final ClockPort clockPort;
    private final PasswordResetTokenRepositoryPort tokenRepository;

    public CleanupPasswordResetTokensUseCase(
            ClockPort clockPort,
            PasswordResetTokenRepositoryPort tokenRepository
    ) {
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort must not be null");
        this.tokenRepository = Objects.requireNonNull(tokenRepository, "tokenRepository must not be null");
    }

    public PasswordResetTokenCleanupResult execute(
            Duration retention,
            int batchSize,
            int maxBatchesPerRun
    ) {
        if (retention == null || retention.compareTo(MIN_RETENTION) < 0) {
            throw new IllegalArgumentException(
                    "Retention duration must be at least " + MIN_RETENTION + ", given: " + retention
            );
        }
        if (batchSize <= 0 || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException(
                    "Batch size must be between 1 and " + MAX_BATCH_SIZE + ", given: " + batchSize
            );
        }
        if (maxBatchesPerRun <= 0 || maxBatchesPerRun > MAX_BATCHES_PER_RUN) {
            throw new IllegalArgumentException(
                    "Max batches per run must be between 1 and " + MAX_BATCHES_PER_RUN
                            + ", given: " + maxBatchesPerRun
            );
        }

        Instant now = clockPort.now();
        Instant cutoff = now.minus(retention);

        int batchesExecuted = 0;
        int totalSelected = 0;
        int totalDeleted = 0;
        boolean reachedBatchCap = false;
        boolean interrupted = false;

        for (int batchIndex = 0; batchIndex < maxBatchesPerRun; batchIndex++) {
            if (Thread.currentThread().isInterrupted()) {
                interrupted = true;
                break;
            }

            PasswordResetTokenCleanupBatchResult batchResult;
            try {
                batchResult = tokenRepository.deleteExpiredOrInactiveBatch(cutoff, batchSize);
            } catch (RuntimeException exception) {
                log.warn(
                        "Password reset token cleanup halted on batch {} after {} committed batches (totalDeleted={}): {}",
                        batchIndex + 1,
                        batchesExecuted,
                        totalDeleted,
                        exception.getClass().getSimpleName()
                );
                throw exception;
            }

            batchesExecuted++;
            totalSelected += batchResult.selectedCount();
            totalDeleted += batchResult.deletedCount();

            if (batchResult.selectedCount() < batchSize) {
                break;
            }

            if (batchIndex == maxBatchesPerRun - 1) {
                reachedBatchCap = true;
            }
        }

        return new PasswordResetTokenCleanupResult(
                cutoff,
                batchesExecuted,
                totalSelected,
                totalDeleted,
                reachedBatchCap,
                interrupted
        );
    }
}
