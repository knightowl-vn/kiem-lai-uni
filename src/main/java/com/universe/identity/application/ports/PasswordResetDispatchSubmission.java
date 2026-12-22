package com.universe.identity.application.ports;

/**
 * Submission status returned immediately to the HTTP caller thread when handing off
 * a committed password-reset task to the bounded asynchronous mail dispatcher.
 */
public enum PasswordResetDispatchSubmission {
    QUEUED,
    QUEUE_SATURATED
}
