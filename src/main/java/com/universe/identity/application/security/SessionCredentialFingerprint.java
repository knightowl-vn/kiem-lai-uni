package com.universe.identity.application.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * Computes and verifies an opaque, non-reversible, restart-safe credential fingerprint
 * derived from persistent account state ({@code userId} and {@code passwordHash}).
 *
 * <p>Because every password reset, password change, or Google-to-local password creation
 * transitions {@code passwordHash} deterministically (including {@code null -> BCrypt hash}
 * and {@code old BCrypt hash -> newly salted BCrypt hash}), binding this digest to active
 * sessions allows cross-device, multi-instance, restart-safe revocation with zero schema
 * migration and zero extra database queries.
 *
 * <p>Raw {@code passwordHash} values must never leave the persistence adapter or be stored
 * in sessions, cookies, logs, or cross-module request attributes.
 */
public final class SessionCredentialFingerprint {

    public static final String SESSION_ATTRIBUTE_NAME =
            "com.universe.identity.session.credentialFingerprint";

    private static final String VERSION_PREFIX = "kl-cred-fp-v1:";
    private static final String NO_PASSWORD_MARKER = "<NO_PASSWORD>";

    private SessionCredentialFingerprint() {
    }

    public static String compute(UUID userId, String passwordHash) {
        Objects.requireNonNull(userId, "userId must not be null");
        String normalizedHash = (passwordHash == null || passwordHash.isBlank())
                ? NO_PASSWORD_MARKER
                : passwordHash;
        String material = VERSION_PREFIX + userId + ":" + normalizedHash;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = digest.digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hashBytes);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 algorithm is unavailable", exception);
        }
    }

    public static boolean matches(String expectedFingerprint, String candidateFingerprint) {
        if (expectedFingerprint == null || expectedFingerprint.isBlank()
                || candidateFingerprint == null || candidateFingerprint.isBlank()) {
            return false;
        }
        return MessageDigest.isEqual(
                expectedFingerprint.getBytes(StandardCharsets.UTF_8),
                candidateFingerprint.getBytes(StandardCharsets.UTF_8)
        );
    }
}
