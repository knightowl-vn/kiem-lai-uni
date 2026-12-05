package com.universe.screen.application.exceptions;

/**
 * Thrown (and mapped cleanly to HTTP 409 CONFLICT in Admin API) whenever a track
 * access-mode transition is blocked by fail-closed safety, retirement, readiness, or
 * concurrency guards. Carries sanitized status details distinguishing requested vs
 * effective state and whether prior public URLs remain accessible.
 */
public class ScreenTrackTransitionBlockedException extends IllegalStateException {

    private final String errorCode;
    private final String transitionStatus;
    private final String requestedAccessMode;
    private final String effectiveAccessMode;
    private final String trackPublicationStatus;
    private final String resolvedDestination;
    private final boolean priorPublicUrlsRemainAccessible;

    public ScreenTrackTransitionBlockedException(
            String errorCode,
            String transitionStatus,
            String requestedAccessMode,
            String effectiveAccessMode,
            String trackPublicationStatus,
            String resolvedDestination,
            boolean priorPublicUrlsRemainAccessible,
            String message
    ) {
        super(message);
        this.errorCode = errorCode;
        this.transitionStatus = transitionStatus;
        this.requestedAccessMode = requestedAccessMode;
        this.effectiveAccessMode = effectiveAccessMode;
        this.trackPublicationStatus = trackPublicationStatus;
        this.resolvedDestination = resolvedDestination;
        this.priorPublicUrlsRemainAccessible = priorPublicUrlsRemainAccessible;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getTransitionStatus() {
        return transitionStatus;
    }

    public String getRequestedAccessMode() {
        return requestedAccessMode;
    }

    public String getEffectiveAccessMode() {
        return effectiveAccessMode;
    }

    public String getTrackPublicationStatus() {
        return trackPublicationStatus;
    }

    public String getResolvedDestination() {
        return resolvedDestination;
    }

    public boolean isPriorPublicUrlsRemainAccessible() {
        return priorPublicUrlsRemainAccessible;
    }
}
