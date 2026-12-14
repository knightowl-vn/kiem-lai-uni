package com.universe.screen.domain;

/**
 * Authoritative origin of an audio track attached to a {@link ScreenEntry}.
 *
 * <p>Legacy pre-V106 tracks intentionally retain {@code null} (unknown provenance — zero
 * speculative backfill) and are never auto-archived during staged video replacement.
 */
public enum ScreenAudioTrackSourceOrigin {
    EMBEDDED_VIDEO_EXTRACTION,
    STANDALONE_LOCAL,
    CLOUD_UPLOAD
}
