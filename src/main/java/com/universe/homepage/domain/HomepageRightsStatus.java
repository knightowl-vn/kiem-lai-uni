package com.universe.homepage.domain;

/**
 * Explicit public usage-rights clearance status for Homepage media assets.
 *
 * <p>Strictly distinct from {@code MediaVisibility.PUBLIC}: an asset is only eligible for Homepage
 * publication when both Media visibility is {@code PUBLIC} and Homepage rights status is
 * {@link #PUBLIC_RIGHTS_APPROVED}. Default when absent is {@link #PENDING_RIGHTS}.
 */
public enum HomepageRightsStatus {
    PENDING_RIGHTS,
    PUBLIC_RIGHTS_APPROVED,
    REVOKED
}
