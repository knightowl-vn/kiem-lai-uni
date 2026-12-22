package com.universe.identity.application.ports;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Volatile in-memory payload for post-commit password-reset email dispatch.
 *
 * <p>Raw reset links are held strictly in JVM memory during dispatch and never written
 * to database tables or logs. {@link #toString()} intentionally redacts both email and link.
 */
public record PasswordResetDispatchTask(
        UUID tokenId,
        UUID userId,
        String recipientEmail,
        String resetLink,
        Instant issuedAt,
        Instant expiresAt,
        long probeGeneration
) {

    public PasswordResetDispatchTask {
        Objects.requireNonNull(tokenId, "tokenId must not be null");
        Objects.requireNonNull(userId, "userId must not be null");
        if (recipientEmail == null || recipientEmail.isBlank()) {
            throw new IllegalArgumentException("recipientEmail must not be blank");
        }
        if (resetLink == null || resetLink.isBlank()) {
            throw new IllegalArgumentException("resetLink must not be blank");
        }
        Objects.requireNonNull(issuedAt, "issuedAt must not be null");
        Objects.requireNonNull(expiresAt, "expiresAt must not be null");
        if (probeGeneration < PasswordResetMailHealthPort.NO_PROBE_GENERATION) {
            throw new IllegalArgumentException("probeGeneration must not be negative");
        }
    }

    public PasswordResetDispatchTask(
            UUID tokenId,
            UUID userId,
            String recipientEmail,
            String resetLink,
            Instant issuedAt,
            Instant expiresAt
    ) {
        this(
                tokenId,
                userId,
                recipientEmail,
                resetLink,
                issuedAt,
                expiresAt,
                PasswordResetMailHealthPort.NO_PROBE_GENERATION
        );
    }

    public PasswordResetDispatchTask withProbeGeneration(long generation) {
        return new PasswordResetDispatchTask(
                tokenId,
                userId,
                recipientEmail,
                resetLink,
                issuedAt,
                expiresAt,
                generation
        );
    }

    @Override
    public String toString() {
        return "PasswordResetDispatchTask[tokenId=" + tokenId
                + ", userId=" + userId
                + ", issuedAt=" + issuedAt
                + ", expiresAt=" + expiresAt
                + ", probeGeneration=" + probeGeneration
                + "]";
    }
}
