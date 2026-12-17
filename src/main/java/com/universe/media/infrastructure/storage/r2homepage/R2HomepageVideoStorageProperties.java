package com.universe.media.infrastructure.storage.r2homepage;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;

/**
 * Validated configuration properties for dedicated Homepage decorative VIDEO storage on Cloudflare R2
 * ({@code r2-homepage}, UIUX-HOME06C.2B).
 *
 * <p><strong>Dormant by default:</strong> Active ONLY when {@code media.storage.r2-homepage.enabled=true}.
 * When enabled, fails closed with {@link IllegalStateException} if any required bucket, S3 endpoint,
 * credentials, or approved HTTPS Custom Domain public delivery base URL is missing or invalid.
 * Production {@code r2.dev} subdomains are explicitly forbidden.
 */
@Component
@ConditionalOnProperty(prefix = "media.storage.r2-homepage", name = "enabled", havingValue = "true")
public class R2HomepageVideoStorageProperties {

    private final String bucket;
    private final String endpoint;
    private final String accessKeyId;
    private final String secretAccessKey;
    private final String region;
    private final String publicBaseUrl;

    @Autowired
    public R2HomepageVideoStorageProperties(
            @Value("${media.storage.r2-homepage.bucket:}") String bucket,
            @Value("${media.storage.r2-homepage.endpoint:}") String endpoint,
            @Value("${media.storage.r2-homepage.access-key-id:}") String accessKeyId,
            @Value("${media.storage.r2-homepage.secret-access-key:}") String secretAccessKey,
            @Value("${media.storage.r2-homepage.region:auto}") String region,
            @Value("${media.storage.r2-homepage.public-base-url:}") String publicBaseUrl
    ) {
        this.bucket = requireValidBucket(bucket);
        this.endpoint = validateHttpsUri(endpoint, "media.storage.r2-homepage.endpoint", false);
        this.accessKeyId = requireNonBlank(accessKeyId, "media.storage.r2-homepage.access-key-id");
        this.secretAccessKey = requireNonBlank(secretAccessKey, "media.storage.r2-homepage.secret-access-key");
        this.region = (region == null || region.isBlank()) ? "auto" : region.trim();
        this.publicBaseUrl = validateHttpsUri(publicBaseUrl, "media.storage.r2-homepage.public-base-url", true);
    }

    private static String requireNonBlank(String value, String propertyName) {
        if (value == null || value.trim().isBlank()) {
            throw new IllegalStateException("Cloudflare R2 Homepage configuration [" + propertyName
                    + "] must not be blank when media.storage.r2-homepage.enabled=true.");
        }
        return value.trim();
    }

    private static String requireValidBucket(String bucket) {
        String trimmed = requireNonBlank(bucket, "media.storage.r2-homepage.bucket");
        if (trimmed.length() < 3 || trimmed.length() > 63 || !trimmed.matches("^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$")) {
            throw new IllegalStateException("Invalid Cloudflare R2 Homepage bucket name: " + trimmed);
        }
        return trimmed;
    }

    static String validateHttpsUri(String raw, String propertyName, boolean forbidR2Dev) {
        String trimmed = requireNonBlank(raw, propertyName);
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Invalid URI syntax for [" + propertyName + "].", e);
        }
        if (!uri.isAbsolute() || !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalStateException("Configuration [" + propertyName + "] must use HTTPS scheme.");
        }
        if (uri.getRawUserInfo() != null || uri.getUserInfo() != null) {
            throw new IllegalStateException("Configuration [" + propertyName + "] must not contain userinfo credentials.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("Configuration [" + propertyName + "] must contain a valid host.");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if (forbidR2Dev && ("r2.dev".equals(lowerHost) || lowerHost.endsWith(".r2.dev"))) {
            throw new IllegalStateException(
                    "Configuration [" + propertyName + "] forbids r2.dev subdomains; configure a dedicated Custom Domain."
            );
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalStateException("Configuration [" + propertyName + "] must not contain query or fragment.");
        }
        return trimmed;
    }

    public String bucket() {
        return bucket;
    }

    public String endpoint() {
        return endpoint;
    }

    public String accessKeyId() {
        return accessKeyId;
    }

    public String secretAccessKey() {
        return secretAccessKey;
    }

    public String region() {
        return region;
    }

    public String publicBaseUrl() {
        return publicBaseUrl;
    }

    @Override
    public String toString() {
        return "R2HomepageVideoStorageProperties{" +
                "bucket='" + bucket + '\'' +
                ", endpoint='" + endpoint + '\'' +
                ", accessKeyId='[PROTECTED]'" +
                ", secretAccessKey='[PROTECTED]'" +
                ", region='" + region + '\'' +
                ", publicBaseUrl='" + publicBaseUrl + '\'' +
                '}';
    }
}
