package com.universe.screen.domain;

/**
 * Semantic classification of an audio rendition attached to a {@link ScreenEntry}.
 * Does not hardcode access visibility; access mode is configured independently per track.
 */
public enum ScreenTrackKind {
    ORIGINAL,
    VOICE_OVER,
    DUBBED
}
