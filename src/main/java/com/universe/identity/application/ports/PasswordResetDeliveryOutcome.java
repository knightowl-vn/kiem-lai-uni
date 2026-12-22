package com.universe.identity.application.ports;

/**
 * Explicit internal delivery outcomes for asynchronous password-reset mail dispatch.
 * Clearly distinguishes queued/accepted requests from confirmed SMTP handoff and failures.
 */
public enum PasswordResetDeliveryOutcome {
    DELIVERED,
    DEFERRED_RETRY_DELIVERED,
    FAILED_PROVIDER_UNAVAILABLE,
    FAILED_RECIPIENT_REJECTED,
    DROPPED_STALE_TOKEN,
    QUEUE_SATURATED,
    SHUTDOWN_DROPPED
}
