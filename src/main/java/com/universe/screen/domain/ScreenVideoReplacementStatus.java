package com.universe.screen.domain;

/**
 * Seven-state lifecycle for a Screen-owned staged video replacement on a PUBLISHED entry.
 *
 * <p>Active states ({@code STAGED}, {@code PACKAGING}, {@code READY_FOR_CUTOVER}) hold
 * {@code active_candidate_flag = 1} in persistence and protect candidate assets from archival
 * or deletion. Terminal states ({@code CUTOVER_COMMITTED}, {@code CANCELLED}, {@code FAILED},
 * {@code SUPERSEDED}) are strictly immutable and can never be reopened.
 */
public enum ScreenVideoReplacementStatus {
    STAGED,
    PACKAGING,
    READY_FOR_CUTOVER,
    CUTOVER_COMMITTED,
    CANCELLED,
    FAILED,
    SUPERSEDED;

    public boolean isActive() {
        return this == STAGED || this == PACKAGING || this == READY_FOR_CUTOVER;
    }

    public boolean isTerminal() {
        return !isActive();
    }
}
