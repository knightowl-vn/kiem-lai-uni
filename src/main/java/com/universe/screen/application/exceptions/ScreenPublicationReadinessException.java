package com.universe.screen.application.exceptions;

/**
 * Structured trusted application exception thrown when a Screen publication or live-media
 * readiness precondition (such as LF-03 Local-First public Hybrid HLS readiness) is not satisfied.
 *
 * <p>Extends {@link IllegalStateException} to preserve backward compatibility with existing
 * application callers and tests while enabling entry controllers to surface safe, actionable
 * Vietnamese readiness messages without leaking arbitrary internal exceptions.
 */
public class ScreenPublicationReadinessException extends IllegalStateException {

    public ScreenPublicationReadinessException(String message) {
        super(message);
    }

    public ScreenPublicationReadinessException(String message, Throwable cause) {
        super(message, cause);
    }
}
