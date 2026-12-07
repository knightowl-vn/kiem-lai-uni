package com.universe.media.contracts.exceptions;

/**
 * Thrown fail-closed when a caller invokes local-first source browsing, probing,
 * or registration while {@code media.hls.local-first.enabled=false}.
 */
public class MediaHlsLocalFirstDisabledException extends RuntimeException {

    public MediaHlsLocalFirstDisabledException(String message) {
        super(message);
    }
}
