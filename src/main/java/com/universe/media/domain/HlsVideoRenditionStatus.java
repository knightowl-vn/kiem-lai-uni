package com.universe.media.domain;

/**
 * Finite lifecycle state machine for an immutable physical HLS video rendition
 * ({@link MediaHlsVideoRendition}).
 *
 * <p>Safety invariants:
 * <ul>
 *     <li>Only {@link #VERIFIED_AVAILABLE} renditions may accept new package references or pass reuse evaluation.</li>
 *     <li>Once a rendition enters {@link #DELETION_RESERVED} or {@link #PURGING}, new package references are
 *     strictly forbidden so concurrent publication cannot race with cleanup.</li>
 *     <li>A failed/aborted purge or missing remote object check transitions to {@link #MISSING_UNVERIFIED}
 *     and NEVER silently reverts to {@link #VERIFIED_AVAILABLE}.</li>
 * </ul>
 */
public enum HlsVideoRenditionStatus {
    STAGING,
    VERIFIED_AVAILABLE,
    DELETION_RESERVED,
    PURGING,
    PURGED,
    FAILED_ABANDONED,
    MISSING_UNVERIFIED;

    public boolean isReusableCandidate() {
        return this == VERIFIED_AVAILABLE;
    }

    public boolean acceptsNewPackageReferences() {
        return this == VERIFIED_AVAILABLE;
    }

    public boolean isEligibleForDeletionReservation() {
        return this == VERIFIED_AVAILABLE
                || this == FAILED_ABANDONED
                || this == MISSING_UNVERIFIED;
    }

    public boolean isPendingPurgeState() {
        return this == DELETION_RESERVED
                || this == PURGING
                || this == FAILED_ABANDONED
                || this == MISSING_UNVERIFIED;
    }

    public boolean isTerminal() {
        return this == PURGED;
    }
}
