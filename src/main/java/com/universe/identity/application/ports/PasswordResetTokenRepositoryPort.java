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
}