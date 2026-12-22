package com.universe.identity.application.ports;

/**
 * Bounded asynchronous dispatch port for sending password-reset emails strictly after
 * the token-issuance database transaction has committed.
 */
public interface PasswordResetEmailDispatcherPort {

    /**
     * Account-agnostic pre-lookup check indicating whether the bounded dispatch queue
     * is currently saturated or shutting down.
     */
    boolean isSaturated();

    /**
     * Enqueues a committed reset task onto bounded background workers.
     * Implementations must never fall back to synchronous SMTP on the HTTP caller thread.
     */
    PasswordResetDispatchSubmission dispatch(PasswordResetDispatchTask task);
}
