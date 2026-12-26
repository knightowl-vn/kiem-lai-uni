package com.universe.media.application.hls;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.domain.StorageKey;
import com.universe.media.infrastructure.hls.HybridHlsPlaybackProperties;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Compact HMAC-SHA256 scoped token issuer & verifier for private HLS audio Workers.
 * Token byte layout matches {@code cloudflare-worker/private-hls-audio-worker/worker.js}.
 */
@Service
public class HlsPlaybackTokenService {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Base64.Encoder B64_URL_ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64_URL_DEC = Base64.getUrlDecoder();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    private final HybridHlsPlaybackProperties properties;

    public HlsPlaybackTokenService(HybridHlsPlaybackProperties properties) {
        this.properties = Objects.requireNonNull(properties, "properties cannot be null.");
    }

    public IssuedPlaybackToken issuePrivateAudioToken(
            UUID viewerUserId,
            UUID entryId,
            UUID trackId,
            UUID audioAssetId,
            String basePrefix,
            long revocationEpoch,
            Instant now
    ) {
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(trackId, "trackId cannot be null.");
        Objects.requireNonNull(audioAssetId, "audioAssetId cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        if (revocationEpoch < 1) {
            throw new IllegalArgumentException("revocationEpoch must be >= 1.");
        }

        // Strict canonical V2 compact AUDIO_ONLY prefix validation prevents issuing tokens for legacy V1 or arbitrary prefixes.
        // Authoritative ownership is bound via DB package row + signed aid/tid/eid claims.
        var parsedPrefix = HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY,
                StorageKey.of(basePrefix)
        );
        if (parsedPrefix.keyFormat() != HlsStorageKeyFormat.V2) {
            throw new IllegalArgumentException(
                    "Private audio playback tokens require canonical V2 compact prefix (hls/a/...), rejected: " + basePrefix
            );
        }

        String workerBaseUrl = properties.getPrivateWorkerBaseUrl();
        if (workerBaseUrl == null || workerBaseUrl.isBlank()) {
            throw new IllegalStateException("privateWorkerBaseUrl is not configured; cannot issue private audio token.");
        }
        String secret = properties.resolveActiveSigningSecretOrThrow();
        String kid = properties.getActiveKeyId();

        long iat = now.getEpochSecond();
        long exp = now.plus(properties.getTokenTtl()).getEpochSecond();
        String sub = viewerUserId != null ? viewerUserId.toString() : "anon";
        String jti = UUID.randomUUID().toString();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("v", 1);
        payload.put("kid", kid);
        payload.put("sub", sub);
        payload.put("eid", entryId.toString());
        payload.put("tid", trackId.toString());
        payload.put("aid", audioAssetId.toString());
        payload.put("pfx", parsedPrefix.basePrefix().value());
        payload.put("rve", revocationEpoch);
        payload.put("iat", iat);
        payload.put("exp", exp);
        payload.put("jti", jti);

        String payloadB64;
        try {
            byte[] jsonBytes = OBJECT_MAPPER.writeValueAsBytes(payload);
            payloadB64 = B64_URL_ENC.encodeToString(jsonBytes);
        } catch (Exception e) {
            throw new IllegalStateException("Failed encoding playback token payload.", e);
        }

        String sigB64 = hmacSha256B64Url(secret, payloadB64);
        String compactToken = payloadB64 + "." + sigB64;
        String playlistUrl = workerBaseUrl + "/t/" + compactToken + "/playlist.m3u8";

        return new IssuedPlaybackToken(
                kid,
                trackId,
                entryId,
                parsedPrefix.basePrefix().value(),
                revocationEpoch,
                Instant.ofEpochSecond(iat),
                Instant.ofEpochSecond(exp),
                compactToken,
                playlistUrl
        );
    }

    /**
     * Verifies a compact token synchronously (primarily for server diagnostics and JS parity tests).
     */
    public VerifiedClaims verifyToken(String compactToken, long minRequiredEpoch, Instant now) {
        Objects.requireNonNull(compactToken, "compactToken cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");

        int dot = compactToken.indexOf('.');
        if (dot <= 0 || dot != compactToken.lastIndexOf('.') || dot == compactToken.length() - 1) {
            throw new IllegalArgumentException("Malformed compact playback token.");
        }
        String payloadB64 = compactToken.substring(0, dot);
        String sigB64 = compactToken.substring(dot + 1);

        Map<String, Object> claims;
        try {
            claims = OBJECT_MAPPER.readValue(B64_URL_DEC.decode(payloadB64), MAP_TYPE);
        } catch (Exception e) {
            throw new IllegalArgumentException("Malformed token payload.", e);
        }

        Object versionObj = claims.get("v");
        if (!(versionObj instanceof Number vn) || vn.intValue() != 1) {
            throw new IllegalArgumentException("Unsupported token version.");
        }
        String kid = asNonBlankString(claims.get("kid"), "kid");
        String secret = properties.getSigningKeys().get(kid);
        if (secret == null || secret.isBlank()) {
            throw new SecurityException("Unknown signing key id.");
        }

        byte[] expectedSig = hmacSha256Bytes(secret, payloadB64);
        byte[] suppliedSig;
        try {
            suppliedSig = B64_URL_DEC.decode(sigB64);
        } catch (IllegalArgumentException e) {
            throw new SecurityException("Malformed signature encoding.");
        }
        if (!MessageDigest.isEqual(expectedSig, suppliedSig)) {
            throw new SecurityException("Invalid playback token signature.");
        }

        long iat = asLong(claims.get("iat"), "iat");
        long exp = asLong(claims.get("exp"), "exp");
        long rve = asLong(claims.get("rve"), "rve");
        long nowSec = now.getEpochSecond();
        if (exp <= iat || nowSec > exp || iat > nowSec + 60L) {
            throw new SecurityException("Playback token expired or invalid timestamps.");
        }
        if (rve < minRequiredEpoch || rve < 1L) {
            throw new SecurityException("Playback token revoked by epoch.");
        }

        String pfx = asNonBlankString(claims.get("pfx"), "pfx");
        HlsPackageKeyValidator.parseAndValidateCanonicalPrefix(HlsPackageMode.AUDIO_ONLY, StorageKey.of(pfx));

        return new VerifiedClaims(
                kid,
                asNonBlankString(claims.get("sub"), "sub"),
                UUID.fromString(asNonBlankString(claims.get("eid"), "eid")),
                UUID.fromString(asNonBlankString(claims.get("tid"), "tid")),
                UUID.fromString(asNonBlankString(claims.get("aid"), "aid")),
                pfx,
                rve,
                Instant.ofEpochSecond(iat),
                Instant.ofEpochSecond(exp)
        );
    }

    private static String hmacSha256B64Url(String secret, String data) {
        return B64_URL_ENC.encodeToString(hmacSha256Bytes(secret, data));
    }

    private static byte[] hmacSha256Bytes(String secret, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 calculation failed.", e);
        }
    }

    private static String asNonBlankString(Object v, String field) {
        if (!(v instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("Missing or blank claim: " + field);
        }
        return s;
    }

    private static long asLong(Object v, String field) {
        if (!(v instanceof Number n)) {
            throw new IllegalArgumentException("Missing numeric claim: " + field);
        }
        return n.longValue();
    }

    public record IssuedPlaybackToken(
            String keyId,
            UUID trackId,
            UUID entryId,
            String basePrefix,
            long revocationEpoch,
            Instant issuedAt,
            Instant expiresAt,
            String compactToken,
            String workerPlaylistUrl
    ) {
        @Override
        public String toString() {
            return "IssuedPlaybackToken[keyId=" + keyId
                    + ", trackId=" + trackId
                    + ", entryId=" + entryId
                    + ", revocationEpoch=" + revocationEpoch
                    + ", expiresAt=" + expiresAt
                    + ", compactToken=[REDACTED], workerPlaylistUrl=[REDACTED]]";
        }
    }

    public record VerifiedClaims(
            String keyId,
            String subject,
            UUID entryId,
            UUID trackId,
            UUID audioAssetId,
            String basePrefix,
            long revocationEpoch,
            Instant issuedAt,
            Instant expiresAt
    ) {
    }
}
