package com.universe.screen.domain;

/**
 * Configurable per-track storage/delivery access policy, decoupled from language and {@link ScreenTrackKind}.
 */
public enum ScreenTrackAccessMode {
    PUBLIC,
    PRIVATE;

    public static ScreenTrackAccessMode defaultForKind(ScreenTrackKind kind) {
        if (kind == ScreenTrackKind.ORIGINAL) {
            return PUBLIC;
        }
        return PRIVATE;
    }
}
