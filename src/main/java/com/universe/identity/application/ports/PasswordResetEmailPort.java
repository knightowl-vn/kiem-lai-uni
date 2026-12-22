package com.universe.identity.application.ports;

/**
 * Outbound port for delivering password-reset emails.
 *
 * <p>Implementations must translate infrastructure transport failures into
 * {@link PasswordResetEmailDeliveryException} with sanitized non-PII diagnostics
 * rather than leaking framework mail exceptions across the application boundary.
 */
public interface PasswordResetEmailPort {

    void sendPasswordResetEmail(
            String recipientEmail,
            String resetLink
    );
}