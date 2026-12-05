package com.universe.screen.application.exceptions;

import java.util.UUID;

/**
 * Application-layer concurrency/optimistic-locking exception shielding Screen use cases
 * from Spring Data / JPA persistence exceptions while preserving fail-closed retry semantics.
 */
public class ScreenTrackConcurrentModificationException extends RuntimeException {

    public ScreenTrackConcurrentModificationException(UUID trackId, String message) {
        super("Concurrent modification detected on ScreenEntryAudioTrack [" + trackId + "]: " + message);
    }

    public ScreenTrackConcurrentModificationException(UUID trackId, String message, Throwable cause) {
        super("Concurrent modification detected on ScreenEntryAudioTrack [" + trackId + "]: " + message, cause);
    }
}
