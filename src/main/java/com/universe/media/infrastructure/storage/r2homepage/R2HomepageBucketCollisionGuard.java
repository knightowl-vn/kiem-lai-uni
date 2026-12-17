package com.universe.media.infrastructure.storage.r2homepage;

import com.universe.media.infrastructure.storage.r2.R2StorageProperties;
import com.universe.media.infrastructure.storage.r2hls.HybridR2HlsStorageProperties;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.media.infrastructure.storage.r2movie.R2MovieStorageProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.Locale;
import java.util.Objects;

/**
 * Startup configuration safeguard rejecting conflicting physical R2 bucket mappings between
 * public Homepage decorative video storage ({@code r2-homepage}) and any active protected
 * R2 storage provider ({@code r2-movie}, {@code r2}, {@code r2-hls}, {@code r2-hls-private},
 * {@code r2-hls-public}) on the same storage account/endpoint (UIUX-HOME06C.2B-CLOSE01 F02).
 *
 * <p><strong>Dormant when {@code media.storage.r2-homepage.enabled=false}:</strong> Does not
 * interfere with harmless configurations while Homepage R2 is disabled, and never disables,
 * migrates, or repoints existing Screen/HLS providers.
 *
 * <p><strong>Scope note:</strong> This JVM-level configuration guard complements—and does not
 * replace—owner verification of other deployed environments, retained database references, and
 * physical Cloudflare R2 bucket contents before attaching a public Custom Domain.
 */
@Component
@ConditionalOnProperty(prefix = "media.storage.r2-homepage", name = "enabled", havingValue = "true")
public class R2HomepageBucketCollisionGuard {

    @Autowired
    public R2HomepageBucketCollisionGuard(
            R2HomepageVideoStorageProperties homepageProperties,
            @Autowired(required = false) R2MovieStorageProperties r2MovieProperties,
            @Autowired(required = false) R2StorageProperties r2StorageProperties,
            @Autowired(required = false) R2HlsStorageProperties r2HlsProperties,
            @Autowired(required = false) HybridR2HlsStorageProperties hybridR2HlsProperties
    ) {
        validateNoPhysicalBucketCollision(
                homepageProperties,
                r2MovieProperties,
                r2StorageProperties,
                r2HlsProperties,
                hybridR2HlsProperties
        );
    }

    static void validateNoPhysicalBucketCollision(
            R2HomepageVideoStorageProperties homepageProperties,
            R2MovieStorageProperties r2MovieProperties,
            R2StorageProperties r2StorageProperties,
            R2HlsStorageProperties r2HlsProperties,
            HybridR2HlsStorageProperties hybridR2HlsProperties
    ) {
        Objects.requireNonNull(homepageProperties, "homepageProperties must not be null");

        if (r2MovieProperties != null) {
            assertDistinctPhysicalBucket(
                    homepageProperties,
                    "r2-movie",
                    r2MovieProperties.endpoint(),
                    r2MovieProperties.bucket()
            );
        }
        if (r2StorageProperties != null) {
            assertDistinctPhysicalBucket(
                    homepageProperties,
                    "r2",
                    r2StorageProperties.endpoint(),
                    r2StorageProperties.bucket()
            );
        }
        if (r2HlsProperties != null) {
            assertDistinctPhysicalBucket(
                    homepageProperties,
                    "r2-hls",
                    r2HlsProperties.endpoint(),
                    r2HlsProperties.bucket()
            );
        }
        if (hybridR2HlsProperties != null) {
            assertDistinctPhysicalBucket(
                    homepageProperties,
                    "r2-hls-private",
                    hybridR2HlsProperties.privateHls().endpoint(),
                    hybridR2HlsProperties.privateHls().bucket()
            );
            assertDistinctPhysicalBucket(
                    homepageProperties,
                    "r2-hls-public",
                    hybridR2HlsProperties.publicHls().endpoint(),
                    hybridR2HlsProperties.publicHls().bucket()
            );
        }
    }

    private static void assertDistinctPhysicalBucket(
            R2HomepageVideoStorageProperties homepageProperties,
            String protectedProviderId,
            String otherEndpoint,
            String otherBucket
    ) {
        if (otherBucket == null || otherBucket.isBlank() || otherEndpoint == null || otherEndpoint.isBlank()) {
            return;
        }
        String homepageBucket = normalizeBucket(homepageProperties.bucket());
        String protectedBucket = normalizeBucket(otherBucket);
        if (!homepageBucket.equals(protectedBucket)) {
            return;
        }
        if (sameStorageEndpoint(homepageProperties.endpoint(), otherEndpoint)) {
            String host = extractEndpointHost(homepageProperties.endpoint());
            throw new IllegalStateException(
                    "Conflicting Cloudflare R2 physical bucket configuration: public Homepage provider [r2-homepage] "
                            + "cannot share bucket [" + homepageBucket + "] on endpoint [" + host
                            + "] with active provider [" + protectedProviderId
                            + "]. Reconfigure or disable the conflicting protected provider before enabling "
                            + "media.storage.r2-homepage.enabled=true."
            );
        }
    }

    static boolean sameStorageEndpoint(String firstEndpoint, String secondEndpoint) {
        EndpointIdentity first = EndpointIdentity.parse(firstEndpoint);
        EndpointIdentity second = EndpointIdentity.parse(secondEndpoint);
        if (first == null || second == null) {
            return firstEndpoint.trim().equalsIgnoreCase(secondEndpoint.trim());
        }
        return first.equals(second);
    }

    private static String normalizeBucket(String bucket) {
        return bucket.trim().toLowerCase(Locale.ROOT);
    }

    private static String extractEndpointHost(String endpoint) {
        try {
            URI uri = URI.create(endpoint.trim());
            return uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "[unknown-endpoint]";
        } catch (IllegalArgumentException ex) {
            return "[unknown-endpoint]";
        }
    }

    private record EndpointIdentity(String scheme, String host, int effectivePort, String normalizedPath) {
        static EndpointIdentity parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            try {
                URI uri = URI.create(raw.trim());
                if (uri.getScheme() == null || uri.getHost() == null) {
                    return null;
                }
                String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
                String host = uri.getHost().toLowerCase(Locale.ROOT);
                int port = uri.getPort();
                if (port == -1) {
                    port = "https".equals(scheme) ? 443 : ("http".equals(scheme) ? 80 : -1);
                }
                String path = uri.getRawPath() == null ? "" : uri.getRawPath();
                while (path.endsWith("/")) {
                    path = path.substring(0, path.length() - 1);
                }
                return new EndpointIdentity(scheme, host, port, path);
            } catch (IllegalArgumentException ex) {
                return null;
            }
        }
    }
}
