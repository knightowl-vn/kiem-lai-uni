package com.universe.media.infrastructure.hls;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;

/**
 * Dormant-by-default configuration for the production Cloudflare Workers KV REST API
 * revocation floor adapter ({@code media.hls.hybrid.revocation-sync.enabled=false} by default).
 */
@ConfigurationProperties(prefix = "media.hls.hybrid.revocation-sync.cloudflare")
public class CloudflareHlsRevocationKvProperties {

    public static final String DEFAULT_API_BASE_URL = "https://api.cloudflare.com/client/v4";
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofSeconds(10);
    public static final Duration DEFAULT_TOTAL_OPERATION_TIMEOUT = Duration.ofSeconds(15);
    public static final Duration MAX_TOTAL_OPERATION_TIMEOUT = Duration.ofSeconds(25);

    private String apiBaseUrl = DEFAULT_API_BASE_URL;
    private String accountId = "";
    private String namespaceId = "";
    private String apiToken = "";
    private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT;
    private Duration requestTimeout = DEFAULT_REQUEST_TIMEOUT;
    private Duration totalOperationTimeout = DEFAULT_TOTAL_OPERATION_TIMEOUT;

    public String getApiBaseUrl() {
        return apiBaseUrl;
    }

    public void setApiBaseUrl(String apiBaseUrl) {
        this.apiBaseUrl = normalizeApiBaseUrl(apiBaseUrl);
    }

    public String getAccountId() {
        return accountId;
    }

    public void setAccountId(String accountId) {
        this.accountId = accountId != null ? accountId.trim() : "";
    }

    public String getNamespaceId() {
        return namespaceId;
    }

    public void setNamespaceId(String namespaceId) {
        this.namespaceId = namespaceId != null ? namespaceId.trim() : "";
    }

    public String getApiToken() {
        return apiToken;
    }

    public void setApiToken(String apiToken) {
        this.apiToken = apiToken != null ? apiToken.trim() : "";
    }

    public Duration getConnectTimeout() {
        return connectTimeout;
    }

    public void setConnectTimeout(Duration connectTimeout) {
        if (connectTimeout == null || connectTimeout.isNegative() || connectTimeout.isZero()
                || connectTimeout.toSeconds() > 10) {
            throw new IllegalArgumentException("Cloudflare KV connectTimeout must be between 1s and 10s.");
        }
        this.connectTimeout = connectTimeout;
    }

    public Duration getRequestTimeout() {
        return requestTimeout;
    }

    public void setRequestTimeout(Duration requestTimeout) {
        if (requestTimeout == null || requestTimeout.isNegative() || requestTimeout.isZero()
                || requestTimeout.toSeconds() > 20) {
            throw new IllegalArgumentException("Cloudflare KV requestTimeout must be between 1s and 20s.");
        }
        this.requestTimeout = requestTimeout;
    }

    public Duration getTotalOperationTimeout() {
        return totalOperationTimeout;
    }

    public void setTotalOperationTimeout(Duration totalOperationTimeout) {
        if (totalOperationTimeout == null || totalOperationTimeout.isNegative() || totalOperationTimeout.isZero()
                || totalOperationTimeout.compareTo(MAX_TOTAL_OPERATION_TIMEOUT) > 0) {
            throw new IllegalArgumentException(
                    "Cloudflare KV totalOperationTimeout must be strictly positive and <= 25s (inside the 30s claim lease)."
            );
        }
        this.totalOperationTimeout = totalOperationTimeout;
    }

    public void validateForActiveDispatch() {
        if (apiBaseUrl == null || apiBaseUrl.isBlank()) {
            throw new IllegalStateException("Cloudflare KV apiBaseUrl must be configured.");
        }
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalStateException("Cloudflare KV accountId must be configured when revocation-sync is enabled.");
        }
        if (namespaceId == null || namespaceId.isBlank()) {
            throw new IllegalStateException("Cloudflare KV namespaceId must be configured when revocation-sync is enabled.");
        }
        if (apiToken == null || apiToken.length() < 16) {
            throw new IllegalStateException("Cloudflare KV apiToken must be configured (length >= 16) when revocation-sync is enabled.");
        }
        if (connectTimeout.compareTo(requestTimeout) > 0) {
            throw new IllegalStateException("Cloudflare KV connectTimeout cannot exceed requestTimeout.");
        }
        if (requestTimeout.compareTo(totalOperationTimeout) > 0) {
            throw new IllegalStateException("Cloudflare KV requestTimeout cannot exceed totalOperationTimeout.");
        }
    }

    static String normalizeApiBaseUrl(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_API_BASE_URL;
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid Cloudflare KV apiBaseUrl syntax.", ex);
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
        if (host.isBlank() || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Cloudflare KV apiBaseUrl must be a clean origin/path without userinfo, query, or fragment.");
        }
        boolean isLoopback = "127.0.0.1".equals(host) || "localhost".equals(host) || "::1".equals(host);
        if (!"https".equals(scheme) && !("http".equals(scheme) && isLoopback)) {
            throw new IllegalArgumentException("Cloudflare KV apiBaseUrl must use https:// (http:// is permitted only for loopback offline tests).");
        }
        return trimmed;
    }

    @Override
    public String toString() {
        return "CloudflareHlsRevocationKvProperties[apiBaseUrl=" + apiBaseUrl
                + ", accountId=" + (accountId == null || accountId.isBlank() ? "<empty>" : "<configured>")
                + ", namespaceId=" + (namespaceId == null || namespaceId.isBlank() ? "<empty>" : "<configured>")
                + ", apiToken=[REDACTED]"
                + ", connectTimeout=" + connectTimeout
                + ", requestTimeout=" + requestTimeout
                + ", totalOperationTimeout=" + totalOperationTimeout
                + "]";
    }
}
