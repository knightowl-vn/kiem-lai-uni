package com.universe.media.domain;

/**
 * Physical storage ownership layout of a {@code media_hls_track_packages} row.
 *
 * <p>Historical pre-V114 rows store {@code NULL}, which resolves deterministically to
 * {@link #EXCLUSIVE_PACKAGE_PREFIX}.
 */
public enum HlsTrackPackageStorageLayout {
    EXCLUSIVE_PACKAGE_PREFIX,
    SHARED_IMMUTABLE_RENDITIONS;

    public static HlsTrackPackageStorageLayout effectiveOrLegacyDefault(HlsTrackPackageStorageLayout layout) {
        return layout != null ? layout : EXCLUSIVE_PACKAGE_PREFIX;
    }

    public static HlsTrackPackageStorageLayout fromNameOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return HlsTrackPackageStorageLayout.valueOf(raw.trim());
    }
}
