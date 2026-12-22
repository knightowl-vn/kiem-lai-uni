package com.universe.identity.application.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("SessionCredentialFingerprint (AUTH-SEC02 / SEC-06)")
class SessionCredentialFingerprintTest {

    private static final UUID USER_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID USER_B = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Test
    @DisplayName("computes deterministic non-reversible 64-hex SHA-256 digest without exposing raw password hash")
    void computesDeterministicOpaqueDigest() {
        String rawHash = "$2a$10$syntheticHashValue1234567890abcdefghijklmnop";

        String fp1 = SessionCredentialFingerprint.compute(USER_A, rawHash);
        String fp2 = SessionCredentialFingerprint.compute(USER_A, rawHash);

        assertThat(fp1).isEqualTo(fp2);
        assertThat(fp1).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(fp1).doesNotContain(rawHash);
        assertThat(fp1).doesNotContain("$2a$");
    }

    @Test
    @DisplayName("changes deterministically across password hash rotation, null-to-password transition, and distinct user IDs")
    void changesAcrossHashRotationNullTransitionAndUsers() {
        String googleOnlyFp = SessionCredentialFingerprint.compute(USER_A, null);
        String blankHashFp = SessionCredentialFingerprint.compute(USER_A, "   ");
        String hash1Fp = SessionCredentialFingerprint.compute(USER_A, "$2a$10$hashOne");
        String hash2Fp = SessionCredentialFingerprint.compute(USER_A, "$2a$10$hashTwo");
        String otherUserSameHashFp = SessionCredentialFingerprint.compute(USER_B, "$2a$10$hashOne");

        assertThat(googleOnlyFp).isEqualTo(blankHashFp);
        assertThat(googleOnlyFp).isNotEqualTo(hash1Fp);
        assertThat(hash1Fp).isNotEqualTo(hash2Fp);
        assertThat(hash1Fp).isNotEqualTo(otherUserSameHashFp);
    }

    @Test
    @DisplayName("matches returns true only for equal non-blank fingerprints and rejects null/blank/mismatched values")
    void constantTimeMatchingContract() {
        String fp1 = SessionCredentialFingerprint.compute(USER_A, "$2a$10$hashOne");
        String fp2 = SessionCredentialFingerprint.compute(USER_A, "$2a$10$hashTwo");

        assertThat(SessionCredentialFingerprint.matches(fp1, new String(fp1))).isTrue();
        assertThat(SessionCredentialFingerprint.matches(fp1, fp2)).isFalse();
        assertThat(SessionCredentialFingerprint.matches(fp1, null)).isFalse();
        assertThat(SessionCredentialFingerprint.matches(null, fp1)).isFalse();
        assertThat(SessionCredentialFingerprint.matches(fp1, "   ")).isFalse();
        assertThat(SessionCredentialFingerprint.matches("", fp1)).isFalse();
    }

    @Test
    @DisplayName("rejects null userId")
    void rejectsNullUserId() {
        assertThatThrownBy(() -> SessionCredentialFingerprint.compute(null, "$2a$10$hash"))
                .isInstanceOf(NullPointerException.class);
    }
}
