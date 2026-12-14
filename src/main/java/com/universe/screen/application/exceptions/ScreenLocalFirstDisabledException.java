package com.universe.screen.application.exceptions;

/**
 * Thrown fail-closed when a Screen Admin local-first workflow is invoked while
 * {@code media.hls.local-first.enabled=false}.
 */
public class ScreenLocalFirstDisabledException extends RuntimeException {

    public ScreenLocalFirstDisabledException(String message) {
        super(message);
    }

    public ScreenLocalFirstDisabledException(String message, Throwable cause) {
        super(message, cause);
    }
}
