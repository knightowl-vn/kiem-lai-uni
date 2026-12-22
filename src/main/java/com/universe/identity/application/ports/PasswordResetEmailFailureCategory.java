package com.universe.identity.application.ports;

/**
 * Sanitized classification of password-reset email delivery failures.
 * Distinguishes provider-wide outages from per-recipient rejections and determines
 * circuit-breaker and pre-DATA retry policy without exposing raw SMTP transcripts.
 */
public enum PasswordResetEmailFailureCategory {

    AUTHENTICATION_FAILED(true, true, false, "SMTP authentication failed"),
    CONFIGURATION_ERROR(true, true, false, "SMTP mail configuration is invalid or incomplete"),
    CONNECTION_FAILED(true, false, true, "SMTP connection failed before DATA"),
    TLS_HANDSHAKE_FAILED(true, false, false, "SMTP TLS handshake or trust verification failed"),
    TIMEOUT(true, false, false, "SMTP operation timed out"),
    RECIPIENT_REJECTED(false, false, false, "SMTP server rejected recipient"),
    UNEXPECTED_TRANSPORT_ERROR(true, false, false, "Unexpected SMTP transport failure");

    private final boolean providerWide;
    private final boolean immediateOutageTrigger;
    private final boolean safeToRetryBeforeData;
    private final String sanitizedDiagnostic;

    PasswordResetEmailFailureCategory(
            boolean providerWide,
            boolean immediateOutageTrigger,
            boolean safeToRetryBeforeData,
            String sanitizedDiagnostic
    ) {
        this.providerWide = providerWide;
        this.immediateOutageTrigger = immediateOutageTrigger;
        this.safeToRetryBeforeData = safeToRetryBeforeData;
        this.sanitizedDiagnostic = sanitizedDiagnostic;
    }

    public boolean isProviderWide() {
        return providerWide;
    }

    public boolean isImmediateOutageTrigger() {
        return immediateOutageTrigger;
    }

    public boolean isSafeToRetryBeforeData() {
        return safeToRetryBeforeData;
    }

    public String sanitizedDiagnostic() {
        return sanitizedDiagnostic;
    }
}
