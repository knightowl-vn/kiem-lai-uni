package com.universe.identity.application.security;

import java.util.Objects;

/**
 * Identity-internal request snapshot combining the public {@link AuthenticatedRequestIdentity}
 * with the non-blank opaque {@link SessionCredentialFingerprint} computed in the same single SQL read.
 */
public record AuthenticatedRequestSessionSnapshot(
        AuthenticatedRequestIdentity identity,
        String credentialFingerprint
) {

    public AuthenticatedRequestSessionSnapshot {
        Objects.requireNonNull(identity, "identity must not be null");
        if (credentialFingerprint == null || credentialFingerprint.isBlank()) {
            throw new IllegalArgumentException("credentialFingerprint must not be blank");
        }
    }
}
