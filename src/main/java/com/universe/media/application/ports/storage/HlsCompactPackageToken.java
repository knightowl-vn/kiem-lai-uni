package com.universe.media.application.ports.storage;

import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Strict canonical 22-character unpadded Base64URL encoder/decoder for 128-bit package UUIDs
 * used in V2 compact immutable R2 HLS storage prefixes ({@code hls/v/<22-char>/} and
 * {@code hls/a/<22-char>/}).
 *
 * <p>Because 128 bits = 16 bytes -> 21 full 6-bit groups (126 bits) + 2 remaining bits shifted left
 * by 4 (4 trailing zero pad bits), the 22nd Base64URL character MUST be in {@code [AQgw]}. Any
 * other 22nd character represents non-canonical trailing bits and is rejected fail-closed.
 */
public final class HlsCompactPackageToken {

    public static final int TOKEN_LENGTH = 22;
    public static final String CANONICAL_TOKEN_REGEX = "[A-Za-z0-9_-]{21}[AQgw]";
    private static final Pattern CANONICAL_TOKEN_PATTERN = Pattern.compile("^" + CANONICAL_TOKEN_REGEX + "$");

    private static final Base64.Encoder B64_URL_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DEC = Base64.getUrlDecoder();

    private HlsCompactPackageToken() {
    }

    public static String encode(UUID packageUuid) {
        Objects.requireNonNull(packageUuid, "packageUuid cannot be null.");
        ByteBuffer buf = ByteBuffer.allocate(16);
        buf.putLong(packageUuid.getMostSignificantBits());
        buf.putLong(packageUuid.getLeastSignificantBits());
        String encoded = B64_URL_ENC.encodeToString(buf.array());
        if (encoded.length() != TOKEN_LENGTH || !CANONICAL_TOKEN_PATTERN.matcher(encoded).matches()) {
            throw new IllegalStateException("Unexpected non-canonical compact token produced for UUID " + packageUuid);
        }
        return encoded;
    }

    public static UUID decodeStrict(String token) {
        if (token == null || token.length() != TOKEN_LENGTH || !CANONICAL_TOKEN_PATTERN.matcher(token).matches()) {
            throw new IllegalArgumentException(
                    "Invalid canonical 22-character Base64URL package token: '" + token + "'."
            );
        }
        byte[] bytes;
        try {
            bytes = B64_URL_DEC.decode(token);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Malformed Base64URL package token: '" + token + "'.", ex);
        }
        if (bytes.length != 16) {
            throw new IllegalArgumentException("Decoded package token must be exactly 16 bytes, got: " + bytes.length);
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        UUID decoded = new UUID(buf.getLong(), buf.getLong());
        // Strict round-trip canonicality verification
        if (!encode(decoded).equals(token)) {
            throw new IllegalArgumentException("Non-canonical Base64URL package token rejected: '" + token + "'.");
        }
        return decoded;
    }

    public static boolean isCanonical(String token) {
        if (token == null || token.length() != TOKEN_LENGTH || !CANONICAL_TOKEN_PATTERN.matcher(token).matches()) {
            return false;
        }
        try {
            decodeStrict(token);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
