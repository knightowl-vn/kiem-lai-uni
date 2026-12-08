package com.universe.screen.application.exceptions;

/**
 * Thrown when an Admin caller requests Hybrid HLS packaging for a video version that already
 * has an active packaging job in an incompatible mode (e.g. LEGACY).
 */
public class ScreenHybridPackagingConflictException extends RuntimeException {

    private final boolean candidateFenced;

    public ScreenHybridPackagingConflictException(String message, Throwable cause) {
        this(message, cause, false);
    }

    public ScreenHybridPackagingConflictException(String message) {
        this(message, null, false);
    }

    public ScreenHybridPackagingConflictException(String message, Throwable cause, boolean candidateFenced) {
        super(message, cause);
        this.candidateFenced = candidateFenced;
    }

    public boolean isCandidateFenced() {
        return candidateFenced;
    }
}
