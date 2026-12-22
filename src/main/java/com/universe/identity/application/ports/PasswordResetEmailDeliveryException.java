package com.universe.identity.application.ports;

import java.util.Objects;

/**
 * Application-boundary exception translated from infrastructure mail failures.
 *
 * <p>Messages are strictly sanitized and must never include recipient email addresses,
 * SMTP credentials, raw reset tokens, recovery URLs, or provider debug transcripts.
 */
public class PasswordResetEmailDeliveryException extends RuntimeException {

    private final PasswordResetEmailFailureCategory category;
    private final String sourceExceptionType;

    public PasswordResetEmailDeliveryException(
            PasswordResetEmailFailureCategory category,
            String sourceExceptionType
    ) {
        super(Objects.requireNonNull(category, "category must not be null").sanitizedDiagnostic());
        this.category = category;
        this.sourceExceptionType = normalizeSourceType(sourceExceptionType);
    }

    public PasswordResetEmailDeliveryException(
            PasswordResetEmailFailureCategory category,
            String sourceExceptionType,
            Throwable cause
    ) {
        super(Objects.requireNonNull(category, "category must not be null").sanitizedDiagnostic(), cause);
        this.category = category;
        this.sourceExceptionType = normalizeSourceType(sourceExceptionType);
    }

    public PasswordResetEmailFailureCategory getCategory() {
        return category;
    }

    public String getSourceExceptionType() {
        return sourceExceptionType;
    }

    private static String normalizeSourceType(String sourceType) {
        if (sourceType == null || sourceType.isBlank()) {
            return "Unknown";
        }
        return sourceType.trim();
    }
}
