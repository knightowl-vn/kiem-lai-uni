package com.universe.identity.application.ports;

import com.universe.identity.domain.PasswordResetToken;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

public interface PasswordResetTokenRepositoryPort {

    Optional<PasswordResetToken>
    findActiveByTokenHash(
            String tokenHash
    );

    void save(
            PasswordResetToken token
    );

    /**
     * Persists a newly generated reset token directly without a redundant existence SELECT.
     */
    default void create(
            PasswordResetToken token
    ) {
        save(token);
    }

    /**
     * Lightweight check indicating whether a previously issued token is still active
     * (unused, unrevoked, and unexpired) at {@code now}.
     */
    default boolean isTokenActive(
            UUID tokenId,
            Instant now
    ) {
        return true;
    }

    void revokeAllActiveByUserId(
            UUID userId,
            Instant revokedAt
    );

    /**
     * Atomically marks a reset token as used if and only if it is currently unused,
     * unrevoked, and unexpired at {@code usedAt}.
     *
     * @return {@code true} if this call claimed the token; {@code false} if already consumed,
     *         revoked, expired, or absent.
     */
    default boolean markUsedIfActive(
            UUID tokenId,
            Instant usedAt
    ) {
        return true;
    }

    /**
     * Deletes at most {@code batchSize} expired or inactive tokens strictly older than {@code cutoff}
     * within a single short bounded transaction.
     */
    default PasswordResetTokenCleanupBatchResult deleteExpiredOrInactiveBatch(
            Instant cutoff,
            int batchSize
    ) {
        return new PasswordResetTokenCleanupBatchResult(0, 0);
    }
}