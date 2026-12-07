package com.universe.screen.application.exceptions;

/**
 * Thrown when an Admin caller requests asynchronous Hybrid HLS packaging while
 * {@code media.hls.hybrid.request.enabled} is disabled.
 */
public class ScreenHybridPackagingDisabledException extends RuntimeException {

    public ScreenHybridPackagingDisabledException(String message, Throwable cause) {
        super(message, cause);
    }

    public ScreenHybridPackagingDisabledException(String message) {
        super(message);
    }
}
