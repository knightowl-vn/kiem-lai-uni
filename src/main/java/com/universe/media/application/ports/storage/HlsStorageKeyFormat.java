package com.universe.media.application.ports.storage;

import java.util.Locale;

/**
 * Storage key layout format for newly packaged Hybrid HLS track packages (CP06-C).
 *
 * <ul>
 *   <li>{@link #V1} (default, dormant rollout): {@code objects/hls/video/<assetId>/v<n>/<pkgUuid>/video/<tier>/...}
 *       and {@code objects/hls/audio/<assetId>/v<n>/<pkgUuid>/...}.</li>
 *   <li>{@link #V2} (opt-in compact immutable): {@code hls/v/<22-char-b64url-pkgUuid>/<tier>/...}
 *       and {@code hls/a/<22-char-b64url-pkgUuid>/...}.</li>
 * </ul>
 */
public enum HlsStorageKeyFormat {
    V1,
    V2;

    public static HlsStorageKeyFormat fromPropertyOrDefault(String raw) {
        if (raw == null || raw.isBlank()) {
            return V1;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "V1" -> V1;
            case "V2" -> V2;
            default -> throw new IllegalArgumentException(
                    "Unsupported media.hls.storage.key-format: '" + raw + "' (expected V1 or V2)."
            );
        };
    }
}
