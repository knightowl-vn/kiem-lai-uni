package com.universe.media.infrastructure.hls;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Configuration properties for hybrid public/private HLS playback composition and
 * short-lived Worker token signing. Dormant ({@code enabled=false}) by default.
 */
@ConfigurationProperties(prefix = "media.hls.hybrid.playback")
public class HybridHlsPlaybackProperties {

    private boolean enabled = false;
    private String activeKeyId = "k1";
    private Map<String, String> signingKeys = new LinkedHashMap<>();
    private Duration tokenTtl = Duration.ofSeconds(300);
    private String publicCdnBaseUrl = "";
    private String privateWorkerBaseUrl = "";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getActiveKeyId() {
        return activeKeyId;
    }

    public void setActiveKeyId(String activeKeyId) {
        this.activeKeyId = activeKeyId;
    }

    public Map<String, String> getSigningKeys() {
        return signingKeys;
    }

    public void setSigningKeys(Map<String, String> signingKeys) {
        this.signingKeys = signingKeys != null ? new LinkedHashMap<>(signingKeys) : new LinkedHashMap<>();
    }

    public Duration getTokenTtl() {
        return tokenTtl;
    }

    public void setTokenTtl(Duration tokenTtl) {
        if (tokenTtl == null || tokenTtl.isNegative() || tokenTtl.isZero() || tokenTtl.toSeconds() > 900) {
            throw new IllegalArgumentException("Hybrid HLS playback tokenTtl must be between 1s and 900s.");
        }
        this.tokenTtl = tokenTtl;
    }

    public String getPublicCdnBaseUrl() {
        return publicCdnBaseUrl;
    }

    public void setPublicCdnBaseUrl(String publicCdnBaseUrl) {
        this.publicCdnBaseUrl = normalizeOptionalHttpsBaseUrl(publicCdnBaseUrl, false);
    }

    public String getPrivateWorkerBaseUrl() {
        return privateWorkerBaseUrl;
    }

    public void setPrivateWorkerBaseUrl(String privateWorkerBaseUrl) {
        this.privateWorkerBaseUrl = normalizeOptionalHttpsBaseUrl(privateWorkerBaseUrl, true);
    }

    public String resolveActiveSigningSecretOrThrow() {
        if (activeKeyId == null || activeKeyId.isBlank()) {
            throw new IllegalStateException("Hybrid HLS activeKeyId is not configured.");
        }
        String secret = signingKeys.get(activeKeyId);
        if (secret == null || secret.isBlank() || secret.length() < 16) {
            throw new IllegalStateException("Hybrid HLS signing secret missing or too short for kid=" + activeKeyId);
        }
        return secret;
    }

    public static String normalizeOptionalHttpsBaseUrl(String raw, boolean allowDevWorker) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String trimmed = raw.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (!trimmed.startsWith("https://")) {
            throw new IllegalArgumentException("Hybrid HLS delivery URL must use https:// scheme: " + trimmed);
        }
        String lower = trimmed.toLowerCase();
        if (!allowDevWorker && lower.contains(".r2.dev")) {
            throw new IllegalArgumentException("PUBLIC_HLS CDN URL must never use r2.dev: " + trimmed);
        }
        return trimmed;
    }

    @Override
    public String toString() {
        return "HybridHlsPlaybackProperties[enabled=" + enabled
                + ", activeKeyId=" + activeKeyId
                + ", signingKeyCount=" + Objects.requireNonNullElse(signingKeys, Map.of()).size()
                + ", tokenTtl=" + tokenTtl
                + ", signingSecrets=[REDACTED]]";
    }
}
