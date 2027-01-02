package com.universe.media.domain;

/**
 * Explicit durable lifecycle states for background source intake and resumable upload receipt.
 *
 * <p>Guarantees that no source can become eligible for encoding ({@link #READY_FOR_PACKAGING} /
 * {@link #PACKAGING_JOB_CREATED}) before completing source verification ({@link #SOURCE_VERIFIED}).
 */
public enum MediaSourceIntakeStatus {
    REQUEST_ACCEPTED,
    WAITING_FOR_TRANSFER,
    RECEIVING_SOURCE,
    SOURCE_RECEIVED,
    VALIDATING_SOURCE,
    SOURCE_VERIFIED,
    READY_FOR_PACKAGING,
    PACKAGING_JOB_CREATED,
    INTAKE_FAILED,
    CANCELLED;

    public boolean isTerminal() {
        return this == PACKAGING_JOB_CREATED || this == CANCELLED;
    }

    public boolean isTransferComplete() {
        return this == SOURCE_RECEIVED
                || this == VALIDATING_SOURCE
                || this == SOURCE_VERIFIED
                || this == READY_FOR_PACKAGING
                || this == PACKAGING_JOB_CREATED;
    }

    public boolean isClaimableForValidation() {
        return this == REQUEST_ACCEPTED || this == SOURCE_RECEIVED;
    }
}
