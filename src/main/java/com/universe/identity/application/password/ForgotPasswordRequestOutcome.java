package com.universe.identity.application.password;

/**
 * Internal acceptance outcome for a Forgot Password request.
 *
 * <p>All values below map to the same neutral public acceptance UX so callers cannot
 * infer account existence, while internal diagnostics and tests cleanly distinguish
 * queued dispatch from suppressed or nonexistent-account requests (and never conflate
 * request acceptance with actual SMTP delivery).
 */
public enum ForgotPasswordRequestOutcome {
    ACCEPTED_QUEUED,
    ACCEPTED_NO_ACCOUNT,
    ACCEPTED_EMAIL_THROTTLED,
    ACCEPTED_QUEUE_SATURATED
}
