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

    private final boolean enabled;
    private final R2HlsStorageProperties publicHls;
    private final R2HlsStorageProperties privateHls;
    private final String publicCdnBaseUrl;
    private final boolean sourceMp4PublicDeliveryEnabled;

    @Autowired
    public HybridR2HlsStorageProperties(
            @Value("${media.hls.hybrid.storage.enabled:false}") boolean enabled,
            @Value("${media.storage.r2-hls-public.bucket:}") String publicBucket,
            @Value("${media.storage.r2-hls-public.endpoint:}") String publicEndpoint,
            @Value("${media.storage.r2-hls-public.access-key-id:}") String publicAccessKeyId,
            @Value("${media.storage.r2-hls-public.secret-access-key:}") String publicSecretKey,
            @Value("${media.storage.r2-hls-public.region:auto}") String publicRegion,
            @Value("${media.storage.r2-hls-public.cdn-base-url:}") String publicCdnBaseUrl,
            @Value("${media.storage.r2-hls-private.bucket:}") String privateBucket,
            @Value("${media.storage.r2-hls-private.endpoint:}") String privateEndpoint,
            @Value("${media.storage.r2-hls-private.access-key-id:}") String privateAccessKeyId,
            @Value("${media.storage.r2-hls-private.secret-access-key:}") String privateSecretKey,
            @Value("${media.storage.r2-hls-private.region:auto}") String privateRegion,
            @Value("${media.hls.hybrid.public-source-delivery.enabled:false}") boolean sourceMp4PublicDeliveryEnabled
    ) {
        this(
                enabled,
                defaultProperties(publicBucket, publicEndpoint, publicAccessKeyId, publicSecretKey, publicRegion),
                defaultProperties(privateBucket, privateEndpoint, privateAccessKeyId, privateSecretKey, privateRegion),
                publicCdnBaseUrl,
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

    private static R2HlsStorageProperties defaultProperties(
            String bucket,
            String endpoint,
            String accessKeyId,
            String secretKey,
            String region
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
                R2HlsStorageProperties.DEFAULT_UPLOAD_STAGE_TIMEOUT_SECONDS,
                R2HlsStorageProperties.DEFAULT_MAX_RETRIES,
                R2HlsStorageProperties.DEFAULT_MAX_ARTIFACT_SIZE_BYTES,
                R2HlsStorageProperties.DEFAULT_MAX_VERIFICATION_COUNT,
                R2HlsStorageProperties.DEFAULT_PURGE_MAX_DURATION_SECONDS,
                R2HlsStorageProperties.DEFAULT_PURGE_BATCH_SIZE,
                R2HlsStorageProperties.DEFAULT_PURGE_MAX_KEYS,
                false
        );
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
