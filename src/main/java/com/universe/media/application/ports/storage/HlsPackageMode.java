package com.universe.media.application.ports.storage;

/**
 * Packaging structural mode separating legacy combined packages from independent
 * shared video ladders and independent audio renditions (MS-08 HLS-TRACK-CONTRACT01).
 */
public enum HlsPackageMode {
    COMBINED_LEGACY,
    VIDEO_ONLY,
    AUDIO_ONLY
}
