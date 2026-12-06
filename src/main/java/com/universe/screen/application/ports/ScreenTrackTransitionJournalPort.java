package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenTrackAccessMode;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Durable Screen-owned transition and idempotency journal enforcing claim-generation
 * ownership fencing for both {@code STAGED_COPY} remote-copy heartbeats and
 * {@code SCREEN_COMMITTED} post-commit reconciliation.
 */
public interface ScreenTrackTransitionJournalPort {

    Optional<ScreenTrackTransitionRecord> findByIdempotencyKey(String idempotencyKey);

    Optional<ScreenTrackTransitionRecord> findLatestIncompleteForTrack(UUID trackId);

    ScreenTrackTransitionRecord beginStagedTransition(
            String idempotencyKey,
            UUID titleId,
            UUID entryId,
            UUID trackId,
            UUID audioMediaAssetId,
            int sourceVersionNumber,
            ScreenTrackAccessMode requestedAccessMode,
            UUID sourcePackageId,
            String targetDestination,
            String ownerInstanceId,
            Instant leaseExpiresAt,
            Instant now
    );

    /**
     * Renews an active {@code STAGED_COPY} lease exclusively for the current matching owner
     * and claim generation. Never extends an expired or superseded lease.
     */
    boolean renewStagedCopyLease(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            Instant newLeaseExpiresAt,
            Instant now
    );

    /**
     * Records verified staged copy artifacts strictly for the active {@code STAGED_COPY}
     * lease holder ({@code expectedOwnerId}, {@code expectedClaimGeneration}, unexpired lease).
     * Throws {@link com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException}
     * if claim ownership was lost or expired.
     */
    ScreenTrackTransitionRecord recordStagedTargetOutcome(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            UUID sourcePackageId,
            UUID targetPackageUuid,
            String targetBasePrefix,
            String targetDestination,
            Instant now
    );

    /**
     * Advances a claimed {@code STAGED_COPY} record to {@code SCREEN_COMMITTED} inside the
     * SAME database transaction that flips {@link com.universe.screen.domain.ScreenEntryAudioTrack},
     * strictly fencing on {@code expectedOwnerId}, {@code expectedClaimGeneration}, and unexpired lease.
     */
    ScreenTrackTransitionRecord markScreenCommittedInCurrentTx(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            UUID sourcePackageId,
            UUID targetPackageUuid,
            String targetBasePrefix,
            Instant now
    );

    Optional<ScreenTrackTransitionRecord> tryClaimExpiredStagedCopyForRecovery(
            UUID transitionId,
            String recoveryOwnerId,
            Instant leaseUntil,
            Instant now
    );

    Optional<ScreenTrackTransitionRecord> tryClaimScreenCommittedForReconciliation(
            UUID transitionId,
            String reconciliationOwnerId,
            Instant leaseUntil,
            Instant now
    );

    void releaseReconciliationLeaseIfClaimHeld(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            Instant now
    );

    /**
     * Marks a {@code SCREEN_COMMITTED} record {@code COMPLETED} strictly for the active
     * reconciliation claim holder with an unexpired lease.
     */
    ScreenTrackTransitionRecord markCompletedIfClaimHeld(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            Instant now
    );

    /**
     * Moves a {@code STAGED_COPY} record to {@code BLOCKED} strictly when the caller holds
     * the exact {@code expectedOwnerId}, {@code expectedClaimGeneration}, and an active
     * unexpired lease ({@code leaseExpiresAt != null && !authoritativeNow.isAfter(leaseExpiresAt)}),
     * preventing stale or expired owners from mutating journal state or overwriting recovery evidence.
     */
    Optional<ScreenTrackTransitionRecord> markBlockedWithEvidenceIfClaimHeld(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            UUID targetPackageUuid,
            String targetBasePrefix,
            String targetDestination,
            String errorCode,
            String recoveryNote,
            Instant now
    );

    enum TransitionPhase {
        STAGED_COPY,
        SCREEN_COMMITTED,
        COMPLETED,
        BLOCKED
    }

    record ScreenTrackTransitionRecord(
            UUID transitionId,
            String idempotencyKey,
            UUID titleId,
            UUID entryId,
            UUID trackId,
            UUID audioMediaAssetId,
            int sourceVersionNumber,
            ScreenTrackAccessMode requestedAccessMode,
            TransitionPhase phase,
            String ownerInstanceId,
            Instant leaseExpiresAt,
            long claimGeneration,
            UUID sourcePackageId,
            UUID targetPackageUuid,
            String targetDestination,
            String targetBasePrefix,
            String errorCode,
            String recoveryNote,
            Instant createdAt,
            Instant updatedAt
    ) {
    }
}
