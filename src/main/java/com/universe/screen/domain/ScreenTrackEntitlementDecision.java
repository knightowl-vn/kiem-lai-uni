package com.universe.screen.domain;

/**
 * Result of evaluating whether a viewer may access a specific track resource.
 * Default evaluation for {@link ScreenTrackAccessMode#PRIVATE} tracks fails closed ({@link #DENIED}).
 */
public enum ScreenTrackEntitlementDecision {
    PUBLIC,
    ENTITLED,
    DENIED;

    public boolean isPlayable() {
        return this == PUBLIC || this == ENTITLED;
    }
}
