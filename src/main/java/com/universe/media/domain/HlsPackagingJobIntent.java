package com.universe.media.domain;

/**
 * Durable execution intent of a {@link MediaVideoPackagingJob}.
 *
 * <p>Historical pre-V114 rows store {@code NULL}, which resolves deterministically to
 * {@link #INITIAL_OR_FULL} via {@link #effectiveOrDefault(HlsPackagingJobIntent)}.
 */
public enum HlsPackagingJobIntent {
    INITIAL_OR_FULL,
    INCREMENTAL_ADD_RENDITIONS,
    EXPLICIT_DELIVERY_RECOVERY;

    public static HlsPackagingJobIntent effectiveOrDefault(HlsPackagingJobIntent intent) {
        return intent != null ? intent : INITIAL_OR_FULL;
    }

    public static HlsPackagingJobIntent fromNameOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return HlsPackagingJobIntent.valueOf(raw.trim());
    }
}
