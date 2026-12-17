package com.universe.homepage.domain;

/**
 * Usage-rights status for Homepage media assets/versions (V109/V110 schema compatible).
 *
 * <p><strong>Owner Policy Amendment (UIUX-HOME06C.2B-CLOSE01):</strong> Normal authorized Homepage assets
 * no longer require a separate manual rights-approval step before selection, preview, draft save, or
 * explicit publication. Absent or {@link #PENDING_RIGHTS} records are permitted alongside historical
 * {@link #PUBLIC_RIGHTS_APPROVED} records. Only explicitly {@link #REVOKED} assets/versions remain blocked.
 */
public enum HomepageRightsStatus {
    PENDING_RIGHTS,
    PUBLIC_RIGHTS_APPROVED,
    REVOKED;

    public static boolean isPermittedForHomepage(HomepageRightsStatus status) {
        return status != REVOKED;
    }
}
