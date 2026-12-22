package com.universe.identity.application.password;

/**
 * Thrown strictly BEFORE user lookup when password-reset mail delivery is unavailable
 * due to a provider-wide outage (circuit breaker open) or pre-lookup queue saturation.
 */
public class PasswordResetDeliveryUnavailableException extends RuntimeException {

    public PasswordResetDeliveryUnavailableException(String message) {
        super(message);
    }
}
