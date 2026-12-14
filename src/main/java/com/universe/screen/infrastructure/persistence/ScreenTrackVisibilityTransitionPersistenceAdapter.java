package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
@Transactional(readOnly = true)
public class ScreenTrackVisibilityTransitionPersistenceAdapter implements ScreenTrackTransitionJournalPort {

    private final SpringDataScreenTrackVisibilityTransitionJpaRepository repository;
    private final ClockPort clockPort;

    @Autowired
    public ScreenTrackVisibilityTransitionPersistenceAdapter(
            SpringDataScreenTrackVisibilityTransitionJpaRepository repository,
            ObjectProvider<ClockPort> clockPortProvider
    ) {
        this(
                repository,
                clockPortProvider != null ? clockPortProvider.getIfAvailable(() -> Instant::now) : Instant::now
        );
    }

    public ScreenTrackVisibilityTransitionPersistenceAdapter(
            SpringDataScreenTrackVisibilityTransitionJpaRepository repository
    ) {
        this(repository, Instant::now);
    }

    public ScreenTrackVisibilityTransitionPersistenceAdapter(
            SpringDataScreenTrackVisibilityTransitionJpaRepository repository,
            ClockPort clockPort
    ) {
        this.repository = Objects.requireNonNull(repository, "repository cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
    }

    private static Instant toDbMicros(Instant ts) {
        return ts == null ? null : ts.truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * Resolves the authoritative UTC microsecond timestamp strictly AFTER acquiring the
     * pessimistic row lock, ensuring a lock wait that crosses a lease deadline cannot be
     * authorized by a stale pre-lock caller timestamp while preserving deterministic tests.
     */
    private Instant postLockNow(Instant callerNow) {
        Instant callerMicros = toDbMicros(callerNow);
        Instant clockMicros = toDbMicros(clockPort.now());
        if (clockMicros != null && clockMicros.isAfter(callerMicros)) {
            return clockMicros;
        }
        return callerMicros;
    }

    @Override
    public Optional<ScreenTrackTransitionRecord> findByIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        return repository.findByIdempotencyKey(idempotencyKey.trim())
                .map(ScreenTrackVisibilityTransitionPersistenceAdapter::toRecord);
    }

    @Override
    public Optional<ScreenTrackTransitionRecord> findLatestIncompleteForTrack(UUID trackId) {
        if (trackId == null) {
            return Optional.empty();
        }
        return repository.findFirstByTrackIdAndPhaseInOrderByUpdatedAtDesc(
                        trackId.toString(),
                        List.of(TransitionPhase.SCREEN_COMMITTED.name(), TransitionPhase.STAGED_COPY.name())
                )
                .map(ScreenTrackVisibilityTransitionPersistenceAdapter::toRecord);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ScreenTrackTransitionRecord beginStagedTransition(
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
    ) {
        Objects.requireNonNull(idempotencyKey, "idempotencyKey cannot be null.");
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(trackId, "trackId cannot be null.");
        Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
        Objects.requireNonNull(requestedAccessMode, "requestedAccessMode cannot be null.");
        Objects.requireNonNull(ownerInstanceId, "ownerInstanceId cannot be null.");
        Objects.requireNonNull(leaseExpiresAt, "leaseExpiresAt cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        Instant nowMicros = toDbMicros(now);
        Instant leaseMicros = toDbMicros(leaseExpiresAt);

        Optional<ScreenTrackVisibilityTransitionJpaEntity> existingOpt = repository.findByIdempotencyKey(idempotencyKey);
        if (existingOpt.isPresent()) {
            return toRecord(existingOpt.get());
        }

        try {
            ScreenTrackVisibilityTransitionJpaEntity entity = new ScreenTrackVisibilityTransitionJpaEntity(
                    UUID.randomUUID().toString(),
                    idempotencyKey,
                    titleId.toString(),
                    entryId.toString(),
                    trackId.toString(),
                    audioMediaAssetId.toString(),
                    sourceVersionNumber,
                    requestedAccessMode.name(),
                    TransitionPhase.STAGED_COPY.name(),
                    ownerInstanceId,
                    leaseMicros,
                    sourcePackageId != null ? sourcePackageId.toString() : null,
                    targetDestination,
                    nowMicros
            );
            return toRecord(repository.saveAndFlush(entity));
        } catch (DataIntegrityViolationException | OptimisticLockingFailureException | PessimisticLockingFailureException ex) {
            throw new ScreenTrackConcurrentModificationException(
                    trackId,
                    "Concurrent visibility transition already in flight or duplicate idempotency key.",
                    ex
            );
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean renewStagedCopyLease(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            Instant newLeaseExpiresAt,
            Instant now
    ) {
        Objects.requireNonNull(transitionId, "transitionId cannot be null.");
        Objects.requireNonNull(expectedOwnerId, "expectedOwnerId cannot be null.");
        Objects.requireNonNull(newLeaseExpiresAt, "newLeaseExpiresAt cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        Instant newLeaseMicros = toDbMicros(newLeaseExpiresAt);
        Optional<ScreenTrackVisibilityTransitionJpaEntity> opt = repository.findByTransitionIdForUpdate(transitionId.toString());
        if (opt.isEmpty()) {
            return false;
        }
        Instant effectiveNow = postLockNow(now);
        if (newLeaseMicros.isBefore(effectiveNow)) {
            return false;
        }
        ScreenTrackVisibilityTransitionJpaEntity entity = opt.get();
        if (!TransitionPhase.STAGED_COPY.name().equals(entity.getPhase())) {
            return false;
        }
        if (!expectedOwnerId.equals(entity.getOwnerInstanceId())
                || entity.getClaimGeneration() != expectedClaimGeneration) {
            return false;
        }
        Instant existingLease = toDbMicros(entity.getLeaseExpiresAt());
        if (existingLease == null || effectiveNow.isAfter(existingLease)) {
            return false;
        }
        entity.setLeaseExpiresAt(newLeaseMicros);
        entity.setUpdatedAt(effectiveNow);
        repository.saveAndFlush(entity);
        return true;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ScreenTrackTransitionRecord recordStagedTargetOutcome(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            UUID sourcePackageId,
            UUID targetPackageUuid,
            String targetBasePrefix,
            String targetDestination,
            Instant now
    ) {
        Objects.requireNonNull(transitionId, "transitionId cannot be null.");
        Objects.requireNonNull(expectedOwnerId, "expectedOwnerId cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        ScreenTrackVisibilityTransitionJpaEntity entity = repository.findByTransitionIdForUpdate(transitionId.toString())
                .orElseThrow(() -> new IllegalStateException("Transition journal record missing: " + transitionId));
        Instant effectiveNow = postLockNow(now);
        assertActiveStagedLeaseHeld(entity, expectedOwnerId, expectedClaimGeneration, effectiveNow, "recording staged target");
        if (sourcePackageId != null) {
            entity.setSourcePackageId(sourcePackageId.toString());
        }
        if (targetPackageUuid != null) {
            entity.setTargetPackageUuid(targetPackageUuid.toString());
        }
        if (targetBasePrefix != null) {
            entity.setTargetBasePrefix(targetBasePrefix);
        }
        if (targetDestination != null) {
            entity.setTargetDestination(targetDestination);
        }
        entity.setUpdatedAt(effectiveNow);
        return toRecord(repository.saveAndFlush(entity));
    }

    @Override
    @Transactional
    public ScreenTrackTransitionRecord markScreenCommittedInCurrentTx(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            UUID sourcePackageId,
            UUID targetPackageUuid,
            String targetBasePrefix,
            Instant now
    ) {
        Objects.requireNonNull(transitionId, "transitionId cannot be null.");
        Objects.requireNonNull(expectedOwnerId, "expectedOwnerId cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        try {
            ScreenTrackVisibilityTransitionJpaEntity entity = repository.findByTransitionIdForUpdate(transitionId.toString())
                    .orElseThrow(() -> new IllegalStateException("Transition journal record missing: " + transitionId));
            Instant effectiveNow = postLockNow(now);
            assertActiveStagedLeaseHeld(entity, expectedOwnerId, expectedClaimGeneration, effectiveNow, "committing Screen track flip");
            entity.setPhase(TransitionPhase.SCREEN_COMMITTED.name());
            entity.setLeaseExpiresAt(null);
            entity.setClaimGeneration(entity.getClaimGeneration() + 1L);
            if (sourcePackageId != null) {
                entity.setSourcePackageId(sourcePackageId.toString());
            }
            if (targetPackageUuid != null) {
                entity.setTargetPackageUuid(targetPackageUuid.toString());
            }
            entity.setTargetBasePrefix(targetBasePrefix);
            entity.setErrorCode(null);
            entity.setUpdatedAt(effectiveNow);
            return toRecord(repository.saveAndFlush(entity));
        } catch (OptimisticLockingFailureException | PessimisticLockingFailureException ex) {
            throw new ScreenTrackConcurrentModificationException(
                    transitionId,
                    "Concurrent modification committing transition journal.",
                    ex
            );
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ScreenTrackTransitionRecord> tryClaimExpiredStagedCopyForRecovery(
            UUID transitionId,
            String recoveryOwnerId,
            Instant leaseUntil,
            Instant now
    ) {
        Objects.requireNonNull(transitionId, "transitionId cannot be null.");
        Objects.requireNonNull(recoveryOwnerId, "recoveryOwnerId cannot be null.");
        Objects.requireNonNull(leaseUntil, "leaseUntil cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        Instant leaseMicros = toDbMicros(leaseUntil);

        Optional<ScreenTrackVisibilityTransitionJpaEntity> opt = repository.findByTransitionIdForUpdate(transitionId.toString());
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        Instant effectiveNow = postLockNow(now);
        if (leaseMicros.isBefore(effectiveNow)) {
            return Optional.empty();
        }
        ScreenTrackVisibilityTransitionJpaEntity entity = opt.get();
        if (!TransitionPhase.STAGED_COPY.name().equals(entity.getPhase())) {
            return Optional.empty();
        }
        Instant existingLease = toDbMicros(entity.getLeaseExpiresAt());
        if (existingLease != null && !effectiveNow.isAfter(existingLease)) {
            return Optional.empty();
        }
        entity.setOwnerInstanceId(recoveryOwnerId);
        entity.setLeaseExpiresAt(leaseMicros);
        entity.setClaimGeneration(entity.getClaimGeneration() + 1L);
        entity.setUpdatedAt(effectiveNow);
        return Optional.of(toRecord(repository.saveAndFlush(entity)));
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ScreenTrackTransitionRecord> tryClaimScreenCommittedForReconciliation(
            UUID transitionId,
            String reconciliationOwnerId,
            Instant leaseUntil,
            Instant now
    ) {
        Objects.requireNonNull(transitionId, "transitionId cannot be null.");
        Objects.requireNonNull(reconciliationOwnerId, "reconciliationOwnerId cannot be null.");
        Objects.requireNonNull(leaseUntil, "leaseUntil cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        Instant leaseMicros = toDbMicros(leaseUntil);

        Optional<ScreenTrackVisibilityTransitionJpaEntity> opt = repository.findByTransitionIdForUpdate(transitionId.toString());
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        Instant effectiveNow = postLockNow(now);
        if (leaseMicros.isBefore(effectiveNow)) {
            return Optional.empty();
        }
        ScreenTrackVisibilityTransitionJpaEntity entity = opt.get();
        if (!TransitionPhase.SCREEN_COMMITTED.name().equals(entity.getPhase())) {
            return Optional.empty();
        }
        Instant existingLease = toDbMicros(entity.getLeaseExpiresAt());
        if (existingLease != null && !effectiveNow.isAfter(existingLease)) {
            return Optional.empty();
        }
        entity.setOwnerInstanceId(reconciliationOwnerId);
        entity.setLeaseExpiresAt(leaseMicros);
        entity.setClaimGeneration(entity.getClaimGeneration() + 1L);
        entity.setUpdatedAt(effectiveNow);
        return Optional.of(toRecord(repository.saveAndFlush(entity)));
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void releaseReconciliationLeaseIfClaimHeld(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            Instant now
    ) {
        if (transitionId == null || expectedOwnerId == null || now == null) {
            return;
        }
        repository.findByTransitionIdForUpdate(transitionId.toString()).ifPresent(entity -> {
            if (TransitionPhase.SCREEN_COMMITTED.name().equals(entity.getPhase())
                    && expectedOwnerId.equals(entity.getOwnerInstanceId())
                    && entity.getClaimGeneration() == expectedClaimGeneration) {
                Instant effectiveNow = postLockNow(now);
                entity.setLeaseExpiresAt(null);
                entity.setUpdatedAt(effectiveNow);
                repository.saveAndFlush(entity);
            }
        });
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ScreenTrackTransitionRecord markCompletedIfClaimHeld(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            Instant now
    ) {
        Objects.requireNonNull(transitionId, "transitionId cannot be null.");
        Objects.requireNonNull(expectedOwnerId, "expectedOwnerId cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        ScreenTrackVisibilityTransitionJpaEntity entity = repository.findByTransitionIdForUpdate(transitionId.toString())
                .orElseThrow(() -> new IllegalStateException("Transition journal record missing: " + transitionId));
        Instant effectiveNow = postLockNow(now);
        if (!TransitionPhase.SCREEN_COMMITTED.name().equals(entity.getPhase())) {
            throw new ScreenTrackConcurrentModificationException(
                    UUID.fromString(entity.getTrackId()),
                    "Cannot mark COMPLETED from phase " + entity.getPhase()
            );
        }
        Instant existingLease = toDbMicros(entity.getLeaseExpiresAt());
        if (!expectedOwnerId.equals(entity.getOwnerInstanceId())
                || entity.getClaimGeneration() != expectedClaimGeneration
                || existingLease == null
                || effectiveNow.isAfter(existingLease)) {
            throw new ScreenTrackConcurrentModificationException(
                    UUID.fromString(entity.getTrackId()),
                    "Reconciliation claim expired, superseded, or mismatched before markCompleted."
            );
        }
        entity.setPhase(TransitionPhase.COMPLETED.name());
        entity.setLeaseExpiresAt(null);
        entity.setClaimGeneration(entity.getClaimGeneration() + 1L);
        entity.setErrorCode(null);
        entity.setUpdatedAt(effectiveNow);
        return toRecord(repository.saveAndFlush(entity));
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<ScreenTrackTransitionRecord> markBlockedWithEvidenceIfClaimHeld(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            UUID targetPackageUuid,
            String targetBasePrefix,
            String targetDestination,
            String errorCode,
            String recoveryNote,
            Instant now
    ) {
        Objects.requireNonNull(transitionId, "transitionId cannot be null.");
        Objects.requireNonNull(expectedOwnerId, "expectedOwnerId cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        Optional<ScreenTrackVisibilityTransitionJpaEntity> opt = repository.findByTransitionIdForUpdate(transitionId.toString());
        if (opt.isEmpty()) {
            return Optional.empty();
        }
        Instant effectiveNow = postLockNow(now);
        ScreenTrackVisibilityTransitionJpaEntity entity = opt.get();
        if (!TransitionPhase.STAGED_COPY.name().equals(entity.getPhase())) {
            return Optional.empty();
        }
        if (!expectedOwnerId.equals(entity.getOwnerInstanceId())
                || entity.getClaimGeneration() != expectedClaimGeneration) {
            return Optional.empty();
        }
        Instant existingLease = toDbMicros(entity.getLeaseExpiresAt());
        if (existingLease == null || effectiveNow.isAfter(existingLease)) {
            return Optional.empty();
        }
        entity.setPhase(TransitionPhase.BLOCKED.name());
        entity.setLeaseExpiresAt(null);
        entity.setClaimGeneration(entity.getClaimGeneration() + 1L);
        if (targetPackageUuid != null) {
            entity.setTargetPackageUuid(targetPackageUuid.toString());
        }
        if (targetBasePrefix != null) {
            entity.setTargetBasePrefix(targetBasePrefix);
        }
        if (targetDestination != null) {
            entity.setTargetDestination(targetDestination);
        }
        entity.setErrorCode(errorCode);
        if (recoveryNote != null) {
            entity.setRecoveryNote(recoveryNote.length() > 500 ? recoveryNote.substring(0, 500) : recoveryNote);
        }
        entity.setUpdatedAt(effectiveNow);
        return Optional.of(toRecord(repository.saveAndFlush(entity)));
    }

    private static void assertActiveStagedLeaseHeld(
            ScreenTrackVisibilityTransitionJpaEntity entity,
            String expectedOwnerId,
            long expectedClaimGeneration,
            Instant nowMicros,
            String operation
    ) {
        if (!TransitionPhase.STAGED_COPY.name().equals(entity.getPhase())) {
            throw new ScreenTrackConcurrentModificationException(
                    UUID.fromString(entity.getTrackId()),
                    "Expected STAGED_COPY phase when " + operation + ", found: " + entity.getPhase()
            );
        }
        Instant existingLease = toDbMicros(entity.getLeaseExpiresAt());
        if (!expectedOwnerId.equals(entity.getOwnerInstanceId())
                || entity.getClaimGeneration() != expectedClaimGeneration
                || existingLease == null
                || nowMicros.isAfter(existingLease)) {
            throw new ScreenTrackConcurrentModificationException(
                    UUID.fromString(entity.getTrackId()),
                    "STAGED_COPY claim expired or superseded while " + operation
                            + " (expected owner=" + expectedOwnerId + ", gen=" + expectedClaimGeneration + ")."
            );
        }
    }

    private static ScreenTrackTransitionRecord toRecord(ScreenTrackVisibilityTransitionJpaEntity e) {
        return new ScreenTrackTransitionRecord(
                UUID.fromString(e.getTransitionId()),
                e.getIdempotencyKey(),
                UUID.fromString(e.getTitleId()),
                UUID.fromString(e.getEntryId()),
                UUID.fromString(e.getTrackId()),
                UUID.fromString(e.getAudioMediaAssetId()),
                e.getSourceVersionNumber(),
                ScreenTrackAccessMode.valueOf(e.getRequestedAccessMode()),
                TransitionPhase.valueOf(e.getPhase()),
                e.getOwnerInstanceId(),
                e.getLeaseExpiresAt(),
                e.getClaimGeneration(),
                e.getSourcePackageId() != null ? UUID.fromString(e.getSourcePackageId()) : null,
                e.getTargetPackageUuid() != null ? UUID.fromString(e.getTargetPackageUuid()) : null,
                e.getTargetDestination(),
                e.getTargetBasePrefix(),
                e.getErrorCode(),
                e.getRecoveryNote(),
                e.getCreatedAt(),
                e.getUpdatedAt()
        );
    }
}
