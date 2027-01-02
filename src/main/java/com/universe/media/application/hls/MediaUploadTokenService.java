package com.universe.media.application.hls;

import tools.jackson.databind.ObjectMapper;
import com.universe.media.infrastructure.hls.MediaWorkerNodeProperties;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;

/**
 * Stateless HMAC-SHA256 upload capability token service (MS08-NEXT05-06 Stage E).
 *
 * <p>Binds every direct browser-to-Worker tus upload operation to an authorized Admin actor,
 * intake ID, target episode, declared byte size, Worker identity, storage root, and short expiry.
 * Uses constant-time signature comparison and never logs token values or signing secrets.
 */
@Service
public class MediaUploadTokenService {

    public static final String TOKEN_VERSION = "v1";
    public static final String SCOPE_UPLOAD_WRITE = "upload:write";
    public static final int MIN_SIGNING_SECRET_LENGTH = 32;
    private static final String HMAC_ALG = "HmacSHA256";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record UploadCapabilityClaims(
            String jti,
            String intakeId,
            String actorPrincipal,
            String consumerTitleId,
            String consumerTargetId,
            String workerId,
            String storageRootId,
            long declaredSizeBytes,
            long expEpochSeconds,
            String scope
    ) {
    }

    public record MintedUploadToken(
            String token,
            Instant expiresAt
    ) {
    }

    public static final class InvalidUploadTokenException extends RuntimeException {
        public InvalidUploadTokenException(String message) {
            super(message);
        }
    }

    private final MediaWorkerNodeProperties properties;
    private final ClockPort clockPort;

    @Autowired
    public MediaUploadTokenService(MediaWorkerNodeProperties properties, ClockPort clockPort) {
        this.properties = Objects.requireNonNull(properties, "properties cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
    }

    public boolean isSigningConfigured() {
        String s = properties.uploadSigningSecret();
        return s != null && s.length() >= MIN_SIGNING_SECRET_LENGTH;
    }

    public MintedUploadToken mintToken(
            UUID intakeId,
            String actorPrincipal,
            UUID consumerTitleId,
            UUID consumerTargetId,
            String workerId,
            String storageRootId,
            long declaredSizeBytes
    ) {
        String secret = requireSigningSecret();
        Instant now = clockPort.now();
        Duration ttl = properties.uploadTokenTtl();
        Instant expiresAt = now.plus(ttl);
        UploadCapabilityClaims claims = new UploadCapabilityClaims(
                UUID.randomUUID().toString(),
                Objects.requireNonNull(intakeId, "intakeId cannot be null.").toString(),
                actorPrincipal != null && !actorPrincipal.isBlank() ? actorPrincipal.trim() : "admin",
                consumerTitleId != null ? consumerTitleId.toString() : null,
                consumerTargetId != null ? consumerTargetId.toString() : null,
                workerId != null && !workerId.isBlank() ? workerId.trim() : null,
                storageRootId != null && !storageRootId.isBlank() ? storageRootId.trim() : "primary-library",
                declaredSizeBytes,
                expiresAt.getEpochSecond(),
                SCOPE_UPLOAD_WRITE
        );
        try {
            byte[] payloadJson = MAPPER.writeValueAsBytes(claims);
            String payloadB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson);
            String signingInput = TOKEN_VERSION + "." + payloadB64;
            byte[] sig = hmacSha256(secret, signingInput);
            String sigB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
            return new MintedUploadToken(signingInput + "." + sigB64, expiresAt);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to sign upload capability token.", ex);
        }
    }

    public UploadCapabilityClaims verifyToken(String rawBearerToken, UUID expectedIntakeIdOrNull) {
        String secret = requireSigningSecret();
        if (rawBearerToken == null || rawBearerToken.isBlank()) {
            throw new InvalidUploadTokenException("Missing upload authorization token.");
        }
        String token = rawBearerToken.trim();
        if (token.regionMatches(true, 0, "Bearer ", 0, 7)) {
            token = token.substring(7).trim();
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3 || !TOKEN_VERSION.equals(parts[0])) {
            throw new InvalidUploadTokenException("Malformed upload authorization token.");
        }
        String signingInput = parts[0] + "." + parts[1];
        byte[] expectedSig = hmacSha256(secret, signingInput);
        byte[] providedSig;
        try {
            providedSig = Base64.getUrlDecoder().decode(parts[2]);
        } catch (IllegalArgumentException ex) {
            throw new InvalidUploadTokenException("Malformed upload token signature encoding.");
        }
        if (!MessageDigest.isEqual(expectedSig, providedSig)) {
            throw new InvalidUploadTokenException("Invalid upload token signature.");
        }

        UploadCapabilityClaims claims;
        try {
            byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
            claims = MAPPER.readValue(payloadBytes, UploadCapabilityClaims.class);
        } catch (Exception ex) {
            throw new InvalidUploadTokenException("Malformed upload token payload.");
        }
        if (claims == null || !SCOPE_UPLOAD_WRITE.equals(claims.scope())) {
            throw new InvalidUploadTokenException("Unsupported upload token scope.");
        }
        Instant now = clockPort.now();
        if (claims.expEpochSeconds() <= now.getEpochSecond()) {
            throw new InvalidUploadTokenException("Upload authorization token has expired.");
        }
        if (expectedIntakeIdOrNull != null && !expectedIntakeIdOrNull.toString().equals(claims.intakeId())) {
            throw new InvalidUploadTokenException("Upload token does not match requested upload session.");
        }
        if (claims.workerId() != null && !claims.workerId().isBlank()
                && properties.workerId() != null && !properties.workerId().isBlank()
                && !claims.workerId().equals(properties.workerId())) {
            throw new InvalidUploadTokenException("Upload token is bound to a different Worker node.");
        }
        if (claims.storageRootId() != null && !claims.storageRootId().isBlank()
                && !claims.storageRootId().equalsIgnoreCase(properties.storageRootId())) {
            throw new InvalidUploadTokenException("Upload token is bound to a different storage root.");
        }
        return claims;
    }

    private String requireSigningSecret() {
        String secret = properties.uploadSigningSecret();
        if (secret == null || secret.length() < MIN_SIGNING_SECRET_LENGTH) {
            throw new IllegalStateException(
                    "media.worker.upload.signing-secret is not configured (minimum "
                            + MIN_SIGNING_SECRET_LENGTH + " characters)."
            );
        }
        return secret;
    }

    private static byte[] hmacSha256(String secret, String data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALG));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HmacSHA256 unavailable.", ex);
        }
    }
}
