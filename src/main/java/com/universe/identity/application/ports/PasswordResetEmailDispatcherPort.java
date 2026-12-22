package com.universe.identity.application.ports;

import java.util.Optional;

/**
 * Bounded asynchronous dispatch port for sending password-reset emails strictly after
 * the token-issuance database transaction has committed.
 *
 * <p>Callers must atomically acquire a {@link DispatchReservation} via {@link #tryReserve()}
 * strictly BEFORE revoking prior tokens or committing a new recovery token, and either submit
 * that reservation via {@link #dispatch(DispatchReservation, PasswordResetDispatchTask)} or
 * release it deterministically in a {@code finally} block.
 */
public interface PasswordResetEmailDispatcherPort {

    interface DispatchReservation extends AutoCloseable {

        long reservationId();

        /**
         * Idempotently releases an unused reservation slot. Calling release after
         * successful submission or more than once is a safe no-op.
         */
        void release();

        @Override
        default void close() {
            release();
        }
    }

    /**
     * Account-agnostic diagnostic check indicating whether the bounded dispatch pool
     * currently has no remaining capacity or is shutting down.
     */
    boolean isSaturated();

    /**
     * Atomically reserves a single dispatch slot before token issuance.
     * Returns {@link Optional#empty()} when capacity is exhausted or shutting down.
     */
    Optional<DispatchReservation> tryReserve();

    /**
     * Consumes a previously acquired {@link DispatchReservation} and enqueues a committed
     * reset task onto bounded background workers.
     * Implementations must never fall back to synchronous SMTP on the HTTP caller thread.
     */
    PasswordResetDispatchSubmission dispatch(DispatchReservation reservation, PasswordResetDispatchTask task);

    /**
     * Convenience single-step dispatch that reserves a slot and immediately submits the task.
     */
    default PasswordResetDispatchSubmission dispatch(PasswordResetDispatchTask task) {
        Optional<DispatchReservation> maybeReservation = tryReserve();
        if (maybeReservation.isEmpty()) {
            return PasswordResetDispatchSubmission.QUEUE_SATURATED;
        }
        DispatchReservation reservation = maybeReservation.get();
        try {
            return dispatch(reservation, task);
        } finally {
            reservation.release();
        }
    }
}
