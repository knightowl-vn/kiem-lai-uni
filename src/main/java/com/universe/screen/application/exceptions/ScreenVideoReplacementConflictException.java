package com.universe.screen.application.exceptions;

import com.universe.shared.exceptions.BaseApplicationException;

/**
 * Thrown when a staged published-video replacement violates a concurrency, idempotency,
 * state-machine, readiness, or base-video fencing precondition.
 */
public class ScreenVideoReplacementConflictException extends BaseApplicationException {

    public ScreenVideoReplacementConflictException(String errorCode, String message) {
        super(errorCode, message);
    }

    public ScreenVideoReplacementConflictException(String errorCode, String message, Throwable cause) {
        super(errorCode, message, cause);
    }
}
