package com.universe.media.infrastructure.storage.r2hls;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Validated dormant configuration for dual-bucket Cloudflare R2 Hybrid HLS delivery
 * separating {@code PUBLIC_HLS} (custom-domain CDN) from {@code PRIVATE_HLS} (Worker-only private bucket).
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.hybrid.storage", name = "enabled", havingValue = "true")
public class HybridR2HlsStorageProperties {

    public static final int DEFAULT_MAX_VERIFICATION_COUNT = R2HlsStorageProperties.DEFAULT_MAX_VERIFICATION_COUNT;
    public static final int MIN_MAX_VERIFICATION_COUNT = 4;
    public static final int MAX_VERIFICATION_COUNT_CEILING = 20_000;

    private final boolean enabled;
    private final R2HlsStorageProperties publicHls;
    private final R2HlsStorageProperties privateHls;
    private final String publicCdnBaseUrl;
    private final boolean sourceMp4PublicDeliveryEnabled;

    public HybridR2HlsStorageProperties(
            boolean enabled,
            String publicBucket,
            String publicEndpoint,
            String publicAccessKeyId,
            String publicSecretKey,
            String publicRegion,
            String publicCdnBaseUrl,
            String privateBucket,
            String privateEndpoint,
            String privateAccessKeyId,
            String privateSecretKey,
            String privateRegion,
            boolean sourceMp4PublicDeliveryEnabled
    ) {
        this(
                enabled,
                publicBucket,
                publicEndpoint,
                publicAccessKeyId,
                publicSecretKey,
                publicRegion,
                publicCdnBaseUrl,
                null,
                privateBucket,
                privateEndpoint,
                privateAccessKeyId,
                privateSecretKey,
                privateRegion,
                sourceMp4PublicDeliveryEnabled
        );
    }

    public HybridR2HlsStorageProperties(
            boolean enabled,
            String publicBucket,
            String publicEndpoint,
            String publicAccessKeyId,
            String publicSecretKey,
            String publicRegion,
            String publicCdnBaseUrl,
            String legacyStoragePublicCdnBaseUrl,
            String privateBucket,
            String privateEndpoint,
            String privateAccessKeyId,
            String privateSecretKey,
            String privateRegion,
            boolean sourceMp4PublicDeliveryEnabled
    ) {
        this(
                enabled,
                publicBucket,
                publicEndpoint,
                publicAccessKeyId,
                publicSecretKey,
                publicRegion,
                publicCdnBaseUrl,
                legacyStoragePublicCdnBaseUrl,
                privateBucket,
                privateEndpoint,
                privateAccessKeyId,
                privateSecretKey,
                privateRegion,
                sourceMp4PublicDeliveryEnabled,
                R2HlsStorageProperties.DEFAULT_UPLOAD_STAGE_TIMEOUT_SECONDS
        );
    }

    public HybridR2HlsStorageProperties(
            boolean enabled,
            String publicBucket,
            String publicEndpoint,
            String publicAccessKeyId,
            String publicSecretKey,
            String publicRegion,
            String publicCdnBaseUrl,
            String legacyStoragePublicCdnBaseUrl,
            String privateBucket,
            String privateEndpoint,
            String privateAccessKeyId,
            String privateSecretKey,
            String privateRegion,
            boolean sourceMp4PublicDeliveryEnabled,
            int uploadStageTimeoutSeconds
    ) {
        this(
                enabled,
                publicBucket,
                publicEndpoint,
                publicAccessKeyId,
                publicSecretKey,
                publicRegion,
                publicCdnBaseUrl,
                legacyStoragePublicCdnBaseUrl,
                privateBucket,
                privateEndpoint,
                privateAccessKeyId,
                privateSecretKey,
                privateRegion,
                sourceMp4PublicDeliveryEnabled,
                uploadStageTimeoutSeconds,
                DEFAULT_MAX_VERIFICATION_COUNT
        );
    }

    @Autowired
    public HybridR2HlsStorageProperties(
            @Value("${media.hls.hybrid.storage.enabled:false}") boolean enabled,
            @Value("${media.storage.r2-hls-public.bucket:}") String publicBucket,
            @Value("${media.storage.r2-hls-public.endpoint:}") String publicEndpoint,
            @Value("${media.storage.r2-hls-public.access-key-id:}") String publicAccessKeyId,
            @Value("${media.storage.r2-hls-public.secret-access-key:}") String publicSecretKey,
            @Value("${media.storage.r2-hls-public.region:auto}") String publicRegion,
            @Value("${media.storage.r2-hls-public.cdn-base-url:}") String publicCdnBaseUrl,
            @Value("${media.hls.hybrid.storage.public-cdn-base-url:}") String legacyStoragePublicCdnBaseUrl,
            @Value("${media.storage.r2-hls-private.bucket:}") String privateBucket,
            @Value("${media.storage.r2-hls-private.endpoint:}") String privateEndpoint,
            @Value("${media.storage.r2-hls-private.access-key-id:}") String privateAccessKeyId,
            @Value("${media.storage.r2-hls-private.secret-access-key:}") String privateSecretKey,
            @Value("${media.storage.r2-hls-private.region:auto}") String privateRegion,
            @Value("${media.hls.hybrid.public-source-delivery.enabled:false}") boolean sourceMp4PublicDeliveryEnabled,
            @Value("${media.hls.hybrid.storage.upload-stage-timeout-seconds:"
                    + R2HlsStorageProperties.DEFAULT_UPLOAD_STAGE_TIMEOUT_SECONDS + "}")
            int uploadStageTimeoutSeconds,
            @Value("${media.hls.hybrid.storage.max-verification-count:"
                    + DEFAULT_MAX_VERIFICATION_COUNT + "}")
            int maxVerificationCount
    ) {
        this(
                enabled,
                defaultProperties(
                        publicBucket, publicEndpoint, publicAccessKeyId, publicSecretKey, publicRegion,
                        uploadStageTimeoutSeconds, validateMaxVerificationCount(maxVerificationCount)
                ),
                defaultProperties(
                        privateBucket, privateEndpoint, privateAccessKeyId, privateSecretKey, privateRegion,
                        uploadStageTimeoutSeconds, validateMaxVerificationCount(maxVerificationCount)
                ),
                resolveEffectivePublicCdnBaseUrl(publicCdnBaseUrl, legacyStoragePublicCdnBaseUrl),
                sourceMp4PublicDeliveryEnabled
        );
    }

    public HybridR2HlsStorageProperties(
            boolean enabled,
            R2HlsStorageProperties publicHls,
            R2HlsStorageProperties privateHls,
            String publicCdnBaseUrl,
            boolean sourceMp4PublicDeliveryEnabled
    ) {
        this.enabled = enabled;
        this.publicHls = Objects.requireNonNull(publicHls, "publicHls properties cannot be null.");
        this.privateHls = Objects.requireNonNull(privateHls, "privateHls properties cannot be null.");
        if (publicHls.bucket().equalsIgnoreCase(privateHls.bucket())) {
            throw new IllegalStateException(
                    "PUBLIC_HLS and PRIVATE_HLS must use distinct isolated R2 buckets; got shared bucket name."
            );
        }
        this.publicCdnBaseUrl = normalizeOptionalPublicCdnBaseUrl(publicCdnBaseUrl);
        if (sourceMp4PublicDeliveryEnabled && this.publicCdnBaseUrl == null) {
            throw new IllegalStateException(
                    "sourceMp4PublicDeliveryEnabled requires a valid custom-domain publicCdnBaseUrl."
            );
        }
        this.sourceMp4PublicDeliveryEnabled = sourceMp4PublicDeliveryEnabled;
    }

    private static int validateMaxVerificationCount(int maxVerificationCount) {
        if (maxVerificationCount < MIN_MAX_VERIFICATION_COUNT
                || maxVerificationCount > MAX_VERIFICATION_COUNT_CEILING) {
            throw new IllegalStateException(
                    "media.hls.hybrid.storage.max-verification-count must be between "
                            + MIN_MAX_VERIFICATION_COUNT + " and " + MAX_VERIFICATION_COUNT_CEILING
                            + ", got: " + maxVerificationCount
            );
        }
        return maxVerificationCount;
    }

    private static R2HlsStorageProperties defaultProperties(
            String bucket,
            String endpoint,
            String accessKeyId,
            String secretKey,
            String region,
            int uploadStageTimeoutSeconds,
            int maxVerificationCount
    ) {
        return new R2HlsStorageProperties(
                bucket,
                endpoint,
                accessKeyId,
                secretKey,
                region,
                R2HlsStorageProperties.DEFAULT_MAX_CONCURRENT_UPLOADS,
                R2HlsStorageProperties.DEFAULT_REQUEST_TIMEOUT_SECONDS,
                R2HlsStorageProperties.DEFAULT_TOTAL_ATTEMPT_TIMEOUT_SECONDS,
                uploadStageTimeoutSeconds,
                R2HlsStorageProperties.DEFAULT_MAX_RETRIES,
                R2HlsStorageProperties.DEFAULT_MAX_ARTIFACT_SIZE_BYTES,
                maxVerificationCount,
                R2HlsStorageProperties.DEFAULT_PURGE_MAX_DURATION_SECONDS,
                R2HlsStorageProperties.DEFAULT_PURGE_BATCH_SIZE,
                R2HlsStorageProperties.DEFAULT_PURGE_MAX_KEYS,
                false
        );
    }

    /**
     * Resolves the canonical storage CDN base URL ({@code media.storage.r2-hls-public.cdn-base-url})
     * while preserving backwards compatibility with the legacy alias
     * ({@code media.hls.hybrid.storage.public-cdn-base-url}).
     * <p>
     * Precedence and conflict safety:
     * <ul>
     *     <li>Both keys are validated when non-blank (rejecting non-HTTPS, {@code r2.dev}, userinfo, query, or fragment).</li>
     *     <li>Canonical key is authoritative when populated; legacy alias is used only when canonical is blank.</li>
     *     <li>When both keys are populated with different effective URLs, fails closed with {@link IllegalStateException}.</li>
     * </ul>
     */
    static String resolveEffectivePublicCdnBaseUrl(String canonicalUrl, String legacyAliasUrl) {
        String normalizedCanonical = normalizeOptionalPublicCdnBaseUrl(canonicalUrl);
        String normalizedLegacy = normalizeOptionalPublicCdnBaseUrl(legacyAliasUrl);
        if (normalizedCanonical != null && normalizedLegacy != null) {
            if (!sameEffectiveOriginAndPath(normalizedCanonical, normalizedLegacy)) {
                throw new IllegalStateException(
                        "Conflicting public HLS CDN base URLs configured between "
                                + "media.storage.r2-hls-public.cdn-base-url and legacy alias "
                                + "media.hls.hybrid.storage.public-cdn-base-url."
                );
            }
            return normalizedCanonical;
        }
        return normalizedCanonical != null ? normalizedCanonical : normalizedLegacy;
    }

    private static boolean sameEffectiveOriginAndPath(String first, String second) {
        URI u1 = URI.create(first);
        URI u2 = URI.create(second);
        String h1 = u1.getHost() != null ? u1.getHost().toLowerCase(Locale.ROOT) : "";
        String h2 = u2.getHost() != null ? u2.getHost().toLowerCase(Locale.ROOT) : "";
        String p1 = u1.getRawPath() != null ? u1.getRawPath() : "";
        String p2 = u2.getRawPath() != null ? u2.getRawPath() : "";
        return u1.getScheme().equalsIgnoreCase(u2.getScheme())
                && h1.equals(h2)
                && u1.getPort() == u2.getPort()
                && p1.equals(p2);
    }

    private static String normalizeOptionalPublicCdnBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Invalid public HLS CDN base URL syntax.", e);
        }
        if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalStateException("Public HLS CDN base URL must use HTTPS.");
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new IllegalStateException("Public HLS CDN base URL must not contain userinfo.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("Public HLS CDN base URL must include a valid host.");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if ("r2.dev".equals(lowerHost) || lowerHost.endsWith(".r2.dev")) {
            throw new IllegalStateException("Public r2.dev subdomain is forbidden for production CDN delivery.");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalStateException("Public HLS CDN base URL must not contain query or fragment.");
        }
        return trimmed;
    }

    public boolean enabled() {
        return enabled;
    }

    public R2HlsStorageProperties publicHls() {
        return publicHls;
    }

    public R2HlsStorageProperties privateHls() {
        return privateHls;
    }

    public Optional<String> publicCdnBaseUrl() {
        return Optional.ofNullable(publicCdnBaseUrl);
    }

    public boolean sourceMp4PublicDeliveryEnabled() {
        return sourceMp4PublicDeliveryEnabled;
    }
}
