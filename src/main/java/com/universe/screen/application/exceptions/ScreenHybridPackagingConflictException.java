package com.universe.screen.application.exceptions;

/**
 * Thrown when an Admin caller requests Hybrid HLS packaging for a video version that already
 * has an active packaging job in an incompatible mode (e.g. LEGACY).
 */
public class ScreenHybridPackagingConflictException extends RuntimeException {

    public ScreenHybridPackagingConflictException(String message, Throwable cause) {
        super(message, cause);
    }

    public ScreenHybridPackagingConflictException(String message) {
        super(message);
    }
}
