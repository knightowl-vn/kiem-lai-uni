package com.universe.media.domain;

/**
 * Ownership role of a package-to-rendition reference ({@link MediaHlsPackageRenditionRef}).
 *
 * <p>Every role represents an active protection against physical rendition deletion:
 * a rendition is ineligible for deletion reservation while ANY reference row exists in
 * {@code media_hls_package_rendition_refs}.
 */
public enum HlsPackageRenditionRefRole {
    /**
     * Referenced by a live {@code READY} video package serving viewers.
     */
    ACTIVE_PACKAGE,

    /**
     * Referenced by a {@code SUPERSEDED} video package retained for instant O(1) rollback.
     */
    ROLLBACK_RETAINED,

    /**
     * Reserved/referenced by an in-progress ({@code PROCESSING}) publication attempt.
     */
    IN_PROGRESS_PUBLICATION
}
