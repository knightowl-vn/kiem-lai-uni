package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ScreenEntryAudioTrackDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.exceptions.ScreenTrackTransitionBlockedException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort.LockedAudioTrackSnapshot;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort.OptionalPackageSummary;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort.TransitionCommand;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.ActiveAssetVersionInfo;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort.ScreenTrackTransitionRecord;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort.TransitionPhase;
import com.universe.screen.application.usecase.ScreenTrackTransitionHeartbeatSupervisor.CancellationCause;
import com.universe.screen.application.usecase.ScreenTrackTransitionHeartbeatSupervisor.TransitionHeartbeatPolicy;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Coordinates fail-closed {@code PUBLIC <-> PRIVATE} access-mode transitions on audio tracks
 * backed by a durable transition journal ({@code V102}/{@code V103}/{@code V104}) with
 * claim-generation fencing across {@code STAGED_COPY} heartbeats and {@code SCREEN_COMMITTED}
 * reconciliation.
 *
 * <p>Security & Atomicity Invariants:
 * <ul>
 *     <li>Never holds a database transaction open across remote R2 copy/verification I/O.</li>
 *     <li>Fails closed unconditionally for both {@code PUBLIC -> PRIVATE} (missing verified retirement)
 *     and {@code PRIVATE -> PUBLIC} (missing atomic pre-commit publication boundary) in production.</li>
 *     <li>Only the current valid {@code (ownerInstanceId, claimGeneration)} lease holder may renew,
 *     record staged results, commit, or mark {@code COMPLETED}.</li>
 *     <li>Non-destructive preserve-source policy: never supersedes global reusable {@code AUDIO_ONLY}
 *     source {@code READY} packages across Screen entries.</li>
 * </ul>
 */
@Service
public class ManageScreenTrackVisibilityTransitionUseCase {

    public static final Duration DEFAULT_STAGED_COPY_LEASE = Duration.ofMinutes(2);
    public static final Duration DEFAULT_RECONCILE_LEASE = Duration.ofSeconds(30);
    public static final int MAX_CONCURRENT_SUPERVISED_TRANSITIONS = 4;

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenTrackMediaContractPort mediaContractPort;
    private final ScreenHlsTrackTransitionPort hlsTrackTransitionPort;
    private final ScreenTrackTransitionJournalPort transitionJournalPort;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final String instanceOwnerId;
    private final TransitionHeartbeatPolicy heartbeatPolicy;
    private final LongSupplier nanoTimeSupplier;
    private final Semaphore supervisedTransitionPermits;
    private final Set<ScreenTrackTransitionHeartbeatSupervisor> activeSupervisors = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);

    public ManageScreenTrackVisibilityTransitionUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenTrackMediaContractPort mediaContractPort,
            ScreenHlsTrackTransitionPort hlsTrackTransitionPort,
            TransactionTemplate transactionTemplate
    ) {
        this(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                mediaContractPort,
                hlsTrackTransitionPort,
                null,
                transactionTemplate,
                Clock.systemUTC(),
                "screen-inst-" + UUID.randomUUID()
        );
    }

    @Autowired
    public ManageScreenTrackVisibilityTransitionUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenTrackMediaContractPort mediaContractPort,
            ScreenHlsTrackTransitionPort hlsTrackTransitionPort,
            ScreenTrackTransitionJournalPort transitionJournalPort,
            TransactionTemplate transactionTemplate
    ) {
        this(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                mediaContractPort,
                hlsTrackTransitionPort,
                transitionJournalPort,
                transactionTemplate,
                Clock.systemUTC(),
                "screen-inst-" + UUID.randomUUID()
        );
    }

    public ManageScreenTrackVisibilityTransitionUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenTrackMediaContractPort mediaContractPort,
            ScreenHlsTrackTransitionPort hlsTrackTransitionPort,
            ScreenTrackTransitionJournalPort transitionJournalPort,
            TransactionTemplate transactionTemplate,
            Clock clock,
            String instanceOwnerId
    ) {
        this(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                mediaContractPort,
                hlsTrackTransitionPort,
                transitionJournalPort,
                transactionTemplate,
                clock,
                instanceOwnerId,
                TransitionHeartbeatPolicy.defaultPolicy(),
                System::nanoTime,
                MAX_CONCURRENT_SUPERVISED_TRANSITIONS
        );
    }

    public ManageScreenTrackVisibilityTransitionUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenTrackMediaContractPort mediaContractPort,
            ScreenHlsTrackTransitionPort hlsTrackTransitionPort,
            ScreenTrackTransitionJournalPort transitionJournalPort,
            TransactionTemplate transactionTemplate,
            Clock clock,
            String instanceOwnerId,
            TransitionHeartbeatPolicy heartbeatPolicy,
            LongSupplier nanoTimeSupplier
    ) {
        this(
                titleRepository,
                entryRepository,
                audioTrackRepository,
                mediaContractPort,
                hlsTrackTransitionPort,
                transitionJournalPort,
                transactionTemplate,
                clock,
                instanceOwnerId,
                heartbeatPolicy,
                nanoTimeSupplier,
                MAX_CONCURRENT_SUPERVISED_TRANSITIONS
        );
    }

    public ManageScreenTrackVisibilityTransitionUseCase(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            ScreenTrackMediaContractPort mediaContractPort,
            ScreenHlsTrackTransitionPort hlsTrackTransitionPort,
            ScreenTrackTransitionJournalPort transitionJournalPort,
            TransactionTemplate transactionTemplate,
            Clock clock,
            String instanceOwnerId,
            TransitionHeartbeatPolicy heartbeatPolicy,
            LongSupplier nanoTimeSupplier,
            int maxConcurrentSupervisedTransitions
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "titleRepository cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "entryRepository cannot be null.");
        this.audioTrackRepository = Objects.requireNonNull(audioTrackRepository, "audioTrackRepository cannot be null.");
        this.mediaContractPort = Objects.requireNonNull(mediaContractPort, "mediaContractPort cannot be null.");
        this.hlsTrackTransitionPort = Objects.requireNonNull(hlsTrackTransitionPort, "hlsTrackTransitionPort cannot be null.");
        this.transitionJournalPort = transitionJournalPort;
        this.transactionTemplate = transactionTemplate;
        this.clock = Objects.requireNonNull(clock, "clock cannot be null.");
        this.instanceOwnerId = Objects.requireNonNull(instanceOwnerId, "instanceOwnerId cannot be null.");
        this.heartbeatPolicy = Objects.requireNonNull(heartbeatPolicy, "heartbeatPolicy cannot be null.");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier cannot be null.");
        if (maxConcurrentSupervisedTransitions < 1 || maxConcurrentSupervisedTransitions > MAX_CONCURRENT_SUPERVISED_TRANSITIONS) {
            throw new IllegalArgumentException(
                    "maxConcurrentSupervisedTransitions must be between 1 and "
                            + MAX_CONCURRENT_SUPERVISED_TRANSITIONS + ", got: " + maxConcurrentSupervisedTransitions
            );
        }
        this.supervisedTransitionPermits = new Semaphore(maxConcurrentSupervisedTransitions);
    }

    @PreDestroy
    public void shutdown() {
        shuttingDown.set(true);
        for (ScreenTrackTransitionHeartbeatSupervisor supervisor : activeSupervisors) {
            supervisor.cancel(
                    CancellationCause.SHUTDOWN_REQUESTED,
                    "Application shutdown requested while visibility transition was active."
            );
            supervisor.stop();
        }
    }

    public int activeSupervisedTransitionCount() {
        return activeSupervisors.size();
    }

    public int availableSupervisedTransitionPermits() {
        return supervisedTransitionPermits.availablePermits();
    }

    public TrackTransitionResponse transitionAudioTrackAccessMode(
            UUID titleId,
            UUID entryId,
            UUID trackId,
            ScreenTrackAccessMode targetAccessMode
    ) {
        return transitionAudioTrackAccessMode(titleId, entryId, trackId, targetAccessMode, null, null);
    }

    public TrackTransitionResponse transitionAudioTrackAccessMode(
            UUID titleId,
            UUID entryId,
            UUID trackId,
            ScreenTrackAccessMode targetAccessMode,
            String idempotencyKey,
            ScreenTrackAccessMode expectedCurrentAccessMode
    ) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(trackId, "trackId cannot be null.");
        Objects.requireNonNull(targetAccessMode, "targetAccessMode cannot be null.");

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "transitionAudioTrackAccessMode must not be invoked inside an ambient DB transaction holding locks over remote I/O."
            );
        }

        String normalizedIdempKey = (idempotencyKey != null && !idempotencyKey.isBlank())
                ? idempotencyKey.trim()
                : null;
        Instant now = nowMicros();

        // 1. Validate Screen entity scope and inspect durable idempotency record
        requireEntryBelongsToTitle(titleId, entryId);
        if (normalizedIdempKey != null && transitionJournalPort != null) {
            var existingOpt = transitionJournalPort.findByIdempotencyKey(normalizedIdempKey);
            if (existingOpt.isPresent()) {
                return handleExistingIdempotencyRecord(existingOpt.get(), entryId, trackId, targetAccessMode, now);
            }
        }

        LockedAudioTrackSnapshot initialSnapshot = audioTrackRepository.findSnapshotById(trackId)
                .orElseThrow(() -> new IllegalArgumentException("Audio track not found: " + trackId));
        ScreenEntryAudioTrack snapshotTrack = initialSnapshot.track();
        long expectedPersistenceVersion = initialSnapshot.persistenceVersion();
        if (!entryId.equals(snapshotTrack.getScreenEntryId())) {
            throw new IllegalArgumentException("Audio track does not belong to ScreenEntry: " + entryId);
        }
        if (snapshotTrack.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED) {
            throw blocked(
                    "TRACK_ARCHIVED",
                    "BLOCKED",
                    targetAccessMode.name(),
                    snapshotTrack,
                    "NONE",
                    snapshotTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Archived audio track cannot transition visibility."
            );
        }

        // Check durable incomplete recovery record before treating matching mode as NO_OP
        if (transitionJournalPort != null) {
            var incompleteOpt = transitionJournalPort.findLatestIncompleteForTrack(trackId);
            if (incompleteOpt.isPresent()) {
                ScreenTrackTransitionRecord incomplete = incompleteOpt.get();
                if (incomplete.phase() == TransitionPhase.SCREEN_COMMITTED
                        && incomplete.requestedAccessMode() == targetAccessMode
                        && snapshotTrack.getAccessMode() == targetAccessMode) {
                    return reconcileScreenCommittedRecord(incomplete, snapshotTrack, now);
                }
                if (incomplete.phase() == TransitionPhase.STAGED_COPY && !isLeaseActive(incomplete, now)) {
                    recoverExpiredStagedCopyToBlocked(incomplete, snapshotTrack, now);
                    initialSnapshot = audioTrackRepository.findSnapshotById(trackId)
                            .orElseThrow(() -> new IllegalArgumentException("Audio track not found: " + trackId));
                    snapshotTrack = initialSnapshot.track();
                    expectedPersistenceVersion = initialSnapshot.persistenceVersion();
                } else {
                    throw blocked(
                            "CONCURRENT_TRANSITION_IN_PROGRESS",
                            "PENDING",
                            targetAccessMode.name(),
                            snapshotTrack,
                            "NONE",
                            snapshotTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                            "Another visibility transition for this track is active or awaiting reconciliation ("
                                    + incomplete.phase() + ")."
                    );
                }
            }
        }

        if (expectedCurrentAccessMode != null && snapshotTrack.getAccessMode() != expectedCurrentAccessMode) {
            throw blocked(
                    "CONCURRENT_STATE_MISMATCH",
                    "BLOCKED",
                    targetAccessMode.name(),
                    snapshotTrack,
                    destForMode(snapshotTrack.getAccessMode()),
                    snapshotTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Track access mode changed concurrently before transition; expected "
                            + expectedCurrentAccessMode + " but found " + snapshotTrack.getAccessMode() + "."
            );
        }
        if (snapshotTrack.getAccessMode() == targetAccessMode) {
            String dest = destForMode(targetAccessMode);
            boolean priorPublic = targetAccessMode == ScreenTrackAccessMode.PUBLIC;
            return new TrackTransitionResponse(
                    ScreenEntryAudioTrackDTO.fromDomain(snapshotTrack),
                    "NO_OP",
                    targetAccessMode.name(),
                    snapshotTrack.getAccessMode().name(),
                    snapshotTrack.getPublicationStatus().name(),
                    priorPublic,
                    null,
                    new ScreenHlsTrackTransitionPort.TransitionOutcome(
                            false,
                            "NO_OP",
                            dest,
                            null,
                            null,
                            null,
                            false,
                            priorPublic,
                            false,
                            null,
                            "Track is already in " + targetAccessMode + " mode."
                    )
            );
        }

        // Fail closed when live transitions are disabled OR durable journal is not wired
        if (!hlsTrackTransitionPort.isVisibilityTransitionsEnabled() || transitionJournalPort == null) {
            boolean publicPkgPresent = snapshotTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC
                    && snapshotTrack.getPublicationStatus() == ScreenTrackPublicationStatus.PUBLISHED;
            throw blocked(
                    "TRANSITIONS_DISABLED",
                    "BLOCKED",
                    targetAccessMode.name(),
                    snapshotTrack,
                    destForMode(snapshotTrack.getAccessMode()),
                    publicPkgPresent,
                    !hlsTrackTransitionPort.isVisibilityTransitionsEnabled()
                            ? "Live HLS track visibility transitions are disabled by configuration."
                            : "Live HLS track visibility transitions require a durable transition journal."
            );
        }

        var mediaSnapshot = mediaContractPort.lockAndValidateAudioAsset(snapshotTrack.getAudioMediaAssetId());
        int expectedAudioVersionNumber = mediaSnapshot.currentVersionNumber();
        UUID expectedAudioAssetId = snapshotTrack.getAudioMediaAssetId();
        ScreenTrackAccessMode expectedAccessMode = snapshotTrack.getAccessMode();
        ScreenTrackPublicationStatus expectedPubStatus = snapshotTrack.getPublicationStatus();
        long expectedRevocationEpoch = snapshotTrack.getRevocationEpoch();
        String targetDestName = destForMode(targetAccessMode);

        // Publication boundary & draft protection for PRIVATE -> PUBLIC (Sections 6 & 7)
        if (targetAccessMode == ScreenTrackAccessMode.PUBLIC) {
            if (!hlsTrackTransitionPort.hasVerifiedAtomicPublicPublicationBoundary(expectedAudioAssetId, expectedAudioVersionNumber)) {
                throw blocked(
                        "PRIVATE_TO_PUBLIC_PUBLICATION_BOUNDARY_UNVERIFIED",
                        "BLOCKED",
                        "PUBLIC",
                        snapshotTrack,
                        "NONE",
                        false,
                        "PRIVATE -> PUBLIC blocked unconditionally: PUBLIC_R2 lacks an atomic pre-commit publication boundary."
                );
            }
            if (snapshotTrack.getPublicationStatus() != ScreenTrackPublicationStatus.PUBLISHED) {
                throw blocked(
                        "TRACK_NOT_PUBLISHED",
                        "BLOCKED",
                        "PUBLIC",
                        snapshotTrack,
                        "NONE",
                        false,
                        "Draft or unpublished track artifacts cannot be staged or promoted into public R2 storage."
                );
            }
        }

        OptionalPackageSummary existingPublicPkg = hlsTrackTransitionPort.findReadyPackage(
                expectedAudioAssetId, expectedAudioVersionNumber, "PUBLIC_HLS"
        );
        OptionalPackageSummary existingPrivatePkg = hlsTrackTransitionPort.findReadyPackage(
                expectedAudioAssetId, expectedAudioVersionNumber, "PRIVATE_HLS"
        );
        boolean historicalPublicExposure = hlsTrackTransitionPort.hasAnyPublicPackageExposure(expectedAudioAssetId);
        boolean trackPublishedPublic = expectedAccessMode == ScreenTrackAccessMode.PUBLIC
                && (expectedPubStatus == ScreenTrackPublicationStatus.PUBLISHED
                || existingPublicPkg != null
                || historicalPublicExposure);

        // Unconditional P0 block on PUBLIC -> PRIVATE without verified per-package R2 delete + CDN purge evidence
        if (targetAccessMode == ScreenTrackAccessMode.PRIVATE
                && (existingPublicPkg != null
                || trackPublishedPublic
                || historicalPublicExposure
                || !hlsTrackTransitionPort.hasVerifiedPublicArtifactRetirement(expectedAudioAssetId, expectedAudioVersionNumber))) {
            throw blocked(
                    "PUBLIC_TO_PRIVATE_RETIREMENT_UNVERIFIED",
                    "BLOCKED",
                    "PRIVATE",
                    snapshotTrack,
                    existingPublicPkg != null ? "PUBLIC_HLS" : "NONE",
                    true,
                    "PUBLIC -> PRIVATE blocked unconditionally: verified per-package public R2 deletion and CDN purge evidence do not exist; prior public URLs remain accessible."
            );
        }

        long candidateEpoch = targetAccessMode == ScreenTrackAccessMode.PRIVATE
                ? expectedRevocationEpoch + 1L
                : expectedRevocationEpoch;

        UUID expectedSourcePackageId = targetAccessMode == ScreenTrackAccessMode.PUBLIC
                ? (existingPrivatePkg != null ? existingPrivatePkg.packageId() : null)
                : (existingPublicPkg != null ? existingPublicPkg.packageId() : null);

        if (shuttingDown.get()) {
            throw blocked(
                    "TRANSITION_SHUTDOWN_CANCELLED",
                    "BLOCKED",
                    targetAccessMode.name(),
                    snapshotTrack,
                    "NONE",
                    trackPublishedPublic,
                    "Visibility transition rejected because application shutdown is in progress."
            );
        }
        if (!supervisedTransitionPermits.tryAcquire()) {
            throw blocked(
                    "TRANSITION_CONCURRENCY_LIMIT_REACHED",
                    "BLOCKED",
                    targetAccessMode.name(),
                    snapshotTrack,
                    "NONE",
                    trackPublishedPublic,
                    "Maximum concurrent supervised visibility transitions (" + MAX_CONCURRENT_SUPERVISED_TRANSITIONS + ") reached."
            );
        }

        final AtomicBoolean permitReleased = new AtomicBoolean(false);
        final Runnable releasePermitOnce = () -> {
            if (permitReleased.compareAndSet(false, true)) {
                supervisedTransitionPermits.release();
            }
        };

        String claimKey = normalizedIdempKey != null ? normalizedIdempKey : UUID.randomUUID().toString();
        ScreenTrackTransitionRecord stagedRecord;
        try {
            stagedRecord = transitionJournalPort.beginStagedTransition(
                    claimKey,
                    titleId,
                    entryId,
                    trackId,
                    expectedAudioAssetId,
                    expectedAudioVersionNumber,
                    targetAccessMode,
                    expectedSourcePackageId,
                    targetDestName,
                    instanceOwnerId,
                    now.plus(heartbeatPolicy.leaseDuration()),
                    now
            );
        } catch (ScreenTrackConcurrentModificationException ex) {
            releasePermitOnce.run();
            throw blocked(
                    "CONCURRENT_TRANSITION_IN_PROGRESS",
                    "PENDING",
                    targetAccessMode.name(),
                    snapshotTrack,
                    "NONE",
                    trackPublishedPublic,
                    ex.getMessage()
            );
        } catch (RuntimeException ex) {
            releasePermitOnce.run();
            throw ex;
        }

        final UUID stagedId = stagedRecord.transitionId();
        final String stagedOwner = stagedRecord.ownerInstanceId();
        final long stagedClaimGen = stagedRecord.claimGeneration();
        final Instant initialLeaseExpiresAt = stagedRecord.leaseExpiresAt() != null
                ? stagedRecord.leaseExpiresAt()
                : now.plus(heartbeatPolicy.leaseDuration());

        // Independent bounded background heartbeat supervisor + monotonic watchdog (HB-01).
        // Permit is released ONLY when physical supervisor threads terminate.
        final ScreenTrackTransitionHeartbeatSupervisor supervisor = new ScreenTrackTransitionHeartbeatSupervisor(
                stagedId,
                stagedOwner,
                stagedClaimGen,
                initialLeaseExpiresAt,
                transitionJournalPort,
                heartbeatPolicy,
                clock,
                nanoTimeSupplier,
                releasePermitOnce
        );
        supervisor.bindExecutionThread(Thread.currentThread());
        activeSupervisors.add(supervisor);
        try {
            supervisor.start();
        } catch (RuntimeException ex) {
            activeSupervisors.remove(supervisor);
            supervisor.markRemoteWorkCompleted();
            supervisor.stop();
            safeMarkJournalBlockedIfClaimHeld(
                    stagedId,
                    stagedOwner,
                    stagedClaimGen,
                    null,
                    null,
                    targetDestName,
                    "HEARTBEAT_SUPERVISOR_START_FAILED",
                    "Transition heartbeat supervisor failed to start: " + ex.getMessage(),
                    nowMicros()
            );
            throw ex;
        }

        if (shuttingDown.get()) {
            supervisor.cancel(
                    CancellationCause.SHUTDOWN_REQUESTED,
                    "Application shutdown requested prior to remote storage copy."
            );
        }

        // 2. External non-destructive R2 package copy + target staging under independent supervision (NO DB lock held)
        ScreenHlsTrackTransitionPort.TransitionOutcome outcome;
        try {
            outcome = hlsTrackTransitionPort.transitionTrackStorage(
                    new TransitionCommand(
                            snapshotTrack.getId(),
                            entryId,
                            expectedAudioAssetId,
                            expectedAudioVersionNumber,
                            targetAccessMode,
                            candidateEpoch,
                            now,
                            claimKey,
                            expectedSourcePackageId,
                            true,
                            trackPublishedPublic,
                            supervisor::isLeaseActiveForContinuation
                    )
            );
        } catch (RuntimeException ex) {
            supervisor.markRemoteWorkCompleted();
            supervisor.stop();
            activeSupervisors.remove(supervisor);
            if (supervisor.isCancelled()) {
                CancellationCause cause = supervisor.cancellationCause().orElse(CancellationCause.LEASE_DEADLINE_EXCEEDED);
                if (cause != CancellationCause.EXECUTION_THREAD_INTERRUPTED) {
                    Thread.interrupted();
                }
                boolean publicExposed = "PUBLIC_HLS".equals(targetDestName) || trackPublishedPublic;
                String errCode = errorCodeForCancellation(cause);
                String reason = supervisor.cancellationReason().orElse(ex.getMessage());
                if (shouldAttemptLocalBlockedEvidence(cause)) {
                    safeMarkJournalBlockedIfClaimHeld(
                            stagedId,
                            stagedOwner,
                            stagedClaimGen,
                            null,
                            null,
                            targetDestName,
                            errCode,
                            reason,
                            nowMicros()
                    );
                }
                throw new ScreenTrackTransitionBlockedException(
                        errCode,
                        "BLOCKED",
                        targetAccessMode.name(),
                        expectedAccessMode.name(),
                        expectedPubStatus.name(),
                        targetDestName,
                        publicExposed,
                        reason
                );
            }
            safeMarkJournalBlockedIfClaimHeld(
                    stagedId,
                    stagedOwner,
                    stagedClaimGen,
                    null,
                    null,
                    targetDestName,
                    "STORAGE_TRANSITION_FAILED",
                    "Storage copy failed: " + ex.getMessage(),
                    nowMicros()
            );
            throw ex;
        } finally {
            supervisor.markRemoteWorkCompleted();
            supervisor.stop();
            activeSupervisors.remove(supervisor);
        }

        // Reject any late remote completion observed after supervisor cancellation or lease loss (HB-01).
        if (supervisor.isCancelled()) {
            CancellationCause cause = supervisor.cancellationCause().orElse(CancellationCause.LEASE_DEADLINE_EXCEEDED);
            if (cause != CancellationCause.EXECUTION_THREAD_INTERRUPTED) {
                Thread.interrupted();
            }
            boolean publicExposed = ("PUBLIC_HLS".equals(targetDestName)
                    && (outcome == null || outcome.activePackageUuid() != null || outcome.priorPublicUrlsRemainAccessible()))
                    || trackPublishedPublic;
            String errCode = errorCodeForCancellation(cause);
            String reason = supervisor.cancellationReason()
                    .orElse("Transition cancelled during remote storage operation; late completion rejected without deletion.");
            if (shouldAttemptLocalBlockedEvidence(cause)) {
                safeMarkJournalBlockedIfClaimHeld(
                        stagedId,
                        stagedOwner,
                        stagedClaimGen,
                        outcome != null ? outcome.activePackageUuid() : null,
                        outcome != null ? outcome.activeBasePrefix() : null,
                        targetDestName,
                        errCode,
                        reason,
                        nowMicros()
                );
            }
            throw new ScreenTrackTransitionBlockedException(
                    errCode,
                    "BLOCKED",
                    targetAccessMode.name(),
                    expectedAccessMode.name(),
                    expectedPubStatus.name(),
                    targetDestName,
                    publicExposed,
                    reason
            );
        }

        if (outcome == null
                || !outcome.storageTransitioned()
                || !outcome.readyPackageVerified()
                || outcome.activePackageUuid() == null
                || !targetDestName.equals(outcome.resolvedDestination())
                || "BLOCKED".equalsIgnoreCase(outcome.transitionStatus())) {
            String errCode = (outcome != null && outcome.errorCode() != null)
                    ? outcome.errorCode()
                    : (outcome != null && outcome.activePackageUuid() == null
                            ? "TARGET_PACKAGE_UUID_MISSING"
                            : "TRANSITION_STORAGE_NOT_READY");
            String note = (outcome != null && outcome.note() != null)
                    ? outcome.note()
                    : "Storage transition did not produce a verified READY target package with valid identity.";
            boolean publicExposed = ("PUBLIC_HLS".equals(targetDestName)
                    && outcome != null
                    && (outcome.priorPublicUrlsRemainAccessible() || outcome.activePackageUuid() != null))
                    || trackPublishedPublic;
            safeMarkJournalBlockedIfClaimHeld(
                    stagedId,
                    stagedOwner,
                    stagedClaimGen,
                    outcome != null ? outcome.activePackageUuid() : null,
                    outcome != null ? outcome.activeBasePrefix() : null,
                    outcome != null && outcome.resolvedDestination() != null ? outcome.resolvedDestination() : targetDestName,
                    errCode,
                    note,
                    nowMicros()
            );
            throw new ScreenTrackTransitionBlockedException(
                    errCode,
                    "BLOCKED",
                    targetAccessMode.name(),
                    expectedAccessMode.name(),
                    expectedPubStatus.name(),
                    outcome != null && outcome.resolvedDestination() != null ? outcome.resolvedDestination() : "NONE",
                    publicExposed,
                    note
            );
        }

        UUID resolvedSourcePkgId = outcome.sourcePackageId() != null ? outcome.sourcePackageId() : expectedSourcePackageId;
        UUID resolvedTargetPkgUuid = outcome.activePackageUuid();
        String resolvedTargetBasePrefix = outcome.activeBasePrefix();
        boolean publicStagedInR2 = "PUBLIC_HLS".equals(targetDestName);

        // Fenced recording of staged target evidence BEFORE Screen commit TX
        try {
            transitionJournalPort.recordStagedTargetOutcome(
                    stagedId,
                    stagedOwner,
                    stagedClaimGen,
                    resolvedSourcePkgId,
                    resolvedTargetPkgUuid,
                    resolvedTargetBasePrefix,
                    targetDestName,
                    nowMicros()
            );
        } catch (ScreenTrackConcurrentModificationException ex) {
            throw new ScreenTrackTransitionBlockedException(
                    "STAGED_COPY_LEASE_LOST",
                    "BLOCKED",
                    targetAccessMode.name(),
                    expectedAccessMode.name(),
                    expectedPubStatus.name(),
                    targetDestName,
                    publicStagedInR2 || trackPublishedPublic,
                    ex.getMessage()
            );
        }

        // 3. Atomic Screen TX: revalidates snapshot + MediaAsset + target READY + exact (owner, claimGen, lease) -> flips track + SCREEN_COMMITTED
        CommitResult commitResult;
        try {
            commitResult = commitTrackFlipAndJournal(
                    stagedId,
                    stagedOwner,
                    stagedClaimGen,
                    entryId,
                    trackId,
                    targetAccessMode,
                    expectedAccessMode,
                    expectedPubStatus,
                    expectedRevocationEpoch,
                    expectedPersistenceVersion,
                    expectedAudioAssetId,
                    expectedAudioVersionNumber,
                    resolvedSourcePkgId,
                    resolvedTargetPkgUuid,
                    targetDestName,
                    resolvedTargetBasePrefix,
                    nowMicros()
            );
        } catch (ScreenTrackTransitionBlockedException ex) {
            boolean publicExposed = publicStagedInR2 || ex.isPriorPublicUrlsRemainAccessible();
            safeMarkJournalBlockedIfClaimHeld(
                    stagedId,
                    stagedOwner,
                    stagedClaimGen,
                    resolvedTargetPkgUuid,
                    resolvedTargetBasePrefix,
                    targetDestName,
                    ex.getErrorCode(),
                    "Screen commit blocked after staged copy: " + ex.getMessage(),
                    nowMicros()
            );
            if (publicStagedInR2 && !ex.isPriorPublicUrlsRemainAccessible()) {
                throw new ScreenTrackTransitionBlockedException(
                        ex.getErrorCode(),
                        ex.getTransitionStatus(),
                        ex.getRequestedAccessMode(),
                        ex.getEffectiveAccessMode(),
                        ex.getTrackPublicationStatus(),
                        targetDestName,
                        true,
                        ex.getMessage() + " (Staged PUBLIC_HLS artifacts already exist at target prefix.)"
                );
            }
            throw ex;
        } catch (ScreenTrackConcurrentModificationException ex) {
            safeMarkJournalBlockedIfClaimHeld(
                    stagedId,
                    stagedOwner,
                    stagedClaimGen,
                    resolvedTargetPkgUuid,
                    resolvedTargetBasePrefix,
                    targetDestName,
                    "CONCURRENT_STATE_MISMATCH",
                    "Track modified concurrently before final commit: " + ex.getMessage(),
                    nowMicros()
            );
            throw new ScreenTrackTransitionBlockedException(
                    "CONCURRENT_STATE_MISMATCH",
                    "BLOCKED",
                    targetAccessMode.name(),
                    expectedAccessMode.name(),
                    expectedPubStatus.name(),
                    targetDestName,
                    publicStagedInR2 || trackPublishedPublic,
                    ex.getMessage()
            );
        } catch (RuntimeException ex) {
            safeMarkJournalBlockedIfClaimHeld(
                    stagedId,
                    stagedOwner,
                    stagedClaimGen,
                    resolvedTargetPkgUuid,
                    resolvedTargetBasePrefix,
                    targetDestName,
                    "SCREEN_COMMIT_FAILED",
                    "Screen commit aborted after staged copy: " + ex.getMessage(),
                    nowMicros()
            );
            throw ex;
        }

        // 4. Single fenced finalization path reusing reconcileScreenCommittedRecord (Section 4 & 5)
        return reconcileScreenCommittedRecord(commitResult.journalRecord(), commitResult.savedTrack(), nowMicros());
    }

    public TrackTransitionResponse reconcilePendingTransition(UUID titleId, UUID entryId, UUID trackId) {
        Objects.requireNonNull(titleId, "titleId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        Objects.requireNonNull(trackId, "trackId cannot be null.");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("reconcilePendingTransition must run outside active DB transactions.");
        }
        requireEntryBelongsToTitle(titleId, entryId);
        LockedAudioTrackSnapshot snap = audioTrackRepository.findSnapshotById(trackId)
                .orElseThrow(() -> new IllegalArgumentException("Audio track not found: " + trackId));
        if (!entryId.equals(snap.track().getScreenEntryId())) {
            throw new IllegalArgumentException("Audio track does not belong to ScreenEntry: " + entryId);
        }
        if (transitionJournalPort == null) {
            throw new IllegalStateException("Durable ScreenTrackTransitionJournalPort is required for reconciliation.");
        }
        Instant now = nowMicros();
        ScreenTrackTransitionRecord rec = transitionJournalPort.findLatestIncompleteForTrack(trackId)
                .orElseThrow(() -> blocked(
                        "NO_INCOMPLETE_TRANSITION",
                        "NO_OP",
                        snap.track().getAccessMode().name(),
                        snap.track(),
                        "NONE",
                        snap.track().getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                        "No incomplete visibility transition awaiting reconciliation."
                ));
        if (!entryId.equals(rec.entryId())) {
            throw new IllegalArgumentException("Transition journal record does not belong to entry " + entryId);
        }
        if (rec.phase() == TransitionPhase.SCREEN_COMMITTED) {
            return reconcileScreenCommittedRecord(rec, snap.track(), now);
        }
        if (rec.phase() == TransitionPhase.STAGED_COPY) {
            if (isLeaseActive(rec, now)) {
                throw blocked(
                        "CONCURRENT_TRANSITION_IN_PROGRESS",
                        "PENDING",
                        rec.requestedAccessMode().name(),
                        snap.track(),
                        "NONE",
                        snap.track().getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                        "Active worker lease still owns this STAGED_COPY transition until " + rec.leaseExpiresAt() + "."
                );
            }
            ScreenTrackTransitionRecord diagnosticRecord = recoverExpiredStagedCopyToBlocked(rec, snap.track(), now);
            boolean publicExposed = snap.track().getAccessMode() == ScreenTrackAccessMode.PUBLIC
                    || "PUBLIC_HLS".equals(diagnosticRecord.targetDestination());
            return new TrackTransitionResponse(
                    ScreenEntryAudioTrackDTO.fromDomain(snap.track()),
                    "BLOCKED",
                    rec.requestedAccessMode().name(),
                    snap.track().getAccessMode().name(),
                    snap.track().getPublicationStatus().name(),
                    publicExposed,
                    diagnosticRecord.errorCode(),
                    new ScreenHlsTrackTransitionPort.TransitionOutcome(
                            false,
                            "BLOCKED",
                            diagnosticRecord.targetDestination() != null ? diagnosticRecord.targetDestination() : "NONE",
                            diagnosticRecord.targetPackageUuid(),
                            diagnosticRecord.sourcePackageId(),
                            diagnosticRecord.targetBasePrefix(),
                            diagnosticRecord.targetPackageUuid() != null,
                            publicExposed,
                            false,
                            diagnosticRecord.errorCode(),
                            diagnosticRecord.recoveryNote()
                    )
            );
        }
        throw blocked(
                "TRANSITION_NOT_RECONCILABLE",
                "BLOCKED",
                rec.requestedAccessMode().name(),
                snap.track(),
                "NONE",
                snap.track().getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                "Cannot reconcile transition in phase " + rec.phase()
        );
    }

    private TrackTransitionResponse handleExistingIdempotencyRecord(
            ScreenTrackTransitionRecord rec,
            UUID entryId,
            UUID trackId,
            ScreenTrackAccessMode targetAccessMode,
            Instant now
    ) {
        if (!entryId.equals(rec.entryId()) || !trackId.equals(rec.trackId())) {
            throw new ScreenTrackTransitionBlockedException(
                    "IDEMPOTENCY_KEY_SCOPE_MISMATCH",
                    "BLOCKED",
                    targetAccessMode.name(),
                    null,
                    null,
                    "NONE",
                    false,
                    "Idempotency key is bound to a different Screen entry or track."
            );
        }
        if (rec.requestedAccessMode() != targetAccessMode) {
            throw new ScreenTrackTransitionBlockedException(
                    "IDEMPOTENCY_KEY_CONFLICT",
                    "BLOCKED",
                    targetAccessMode.name(),
                    rec.requestedAccessMode().name(),
                    null,
                    "NONE",
                    false,
                    "Idempotency key was already used for a different targetAccessMode."
            );
        }
        LockedAudioTrackSnapshot liveSnap = audioTrackRepository.findSnapshotById(trackId)
                .orElseThrow(() -> new IllegalArgumentException("Audio track not found: " + trackId));
        ScreenEntryAudioTrack liveTrack = liveSnap.track();
        if (liveTrack.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED) {
            throw blocked(
                    "TRACK_ARCHIVED",
                    "BLOCKED",
                    targetAccessMode.name(),
                    liveTrack,
                    "NONE",
                    liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Audio track has been archived since the original transition."
            );
        }
        if (rec.phase() == TransitionPhase.BLOCKED) {
            boolean publicExposed = liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC
                    || ("PUBLIC_HLS".equals(rec.targetDestination())
                    && (rec.targetPackageUuid() != null || rec.recoveryNote() != null));
            throw blocked(
                    rec.errorCode() != null ? rec.errorCode() : "PREVIOUS_TRANSITION_BLOCKED",
                    "BLOCKED",
                    targetAccessMode.name(),
                    liveTrack,
                    rec.targetDestination() != null ? rec.targetDestination() : "NONE",
                    publicExposed,
                    rec.recoveryNote() != null
                            ? rec.recoveryNote()
                            : "Prior transition attempt for this idempotency key was blocked; supply a new key to retry."
            );
        }
        if (rec.phase() == TransitionPhase.STAGED_COPY) {
            if (isLeaseActive(rec, now)) {
                throw blocked(
                        "CONCURRENT_TRANSITION_IN_PROGRESS",
                        "PENDING",
                        targetAccessMode.name(),
                        liveTrack,
                        "NONE",
                        liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                        "Visibility transition with this idempotency key is actively staged under an unexpired worker lease."
                );
            }
            ScreenTrackTransitionRecord recovered = recoverExpiredStagedCopyToBlocked(rec, liveTrack, now);
            boolean publicExposed = liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC
                    || "PUBLIC_HLS".equals(recovered.targetDestination());
            throw blocked(
                    recovered.errorCode(),
                    "BLOCKED",
                    targetAccessMode.name(),
                    liveTrack,
                    recovered.targetDestination() != null ? recovered.targetDestination() : "NONE",
                    publicExposed,
                    recovered.recoveryNote()
            );
        }
        if (rec.phase() == TransitionPhase.SCREEN_COMMITTED) {
            return reconcileScreenCommittedRecord(rec, liveTrack, now);
        }

        // Phase == COMPLETED: strictly revalidate live track, active MediaAsset version, AND target READY package
        ActiveAssetVersionInfo activeVer = mediaContractPort.findActiveAssetVersion(rec.audioMediaAssetId(), "AUDIO")
                .orElseThrow(() -> blocked(
                        "SOURCE_ASSET_VERSION_UNAVAILABLE",
                        "BLOCKED",
                        targetAccessMode.name(),
                        liveTrack,
                        "NONE",
                        liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                        "Audio MediaAsset is no longer active or has missing version since initial transition."
                ));
        if (!rec.audioMediaAssetId().equals(activeVer.assetId())
                || activeVer.currentVersionNumber() != rec.sourceVersionNumber()) {
            throw blocked(
                    "SOURCE_ASSET_VERSION_CHANGED",
                    "BLOCKED",
                    targetAccessMode.name(),
                    liveTrack,
                    "NONE",
                    liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Audio MediaAsset active version changed after initial transition (v"
                            + rec.sourceVersionNumber() + " -> v" + activeVer.currentVersionNumber() + ")."
            );
        }
        if (liveTrack.getAccessMode() != targetAccessMode) {
            throw blocked(
                    "CONCURRENT_STATE_MISMATCH",
                    "BLOCKED",
                    targetAccessMode.name(),
                    liveTrack,
                    "NONE",
                    liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Current track access mode no longer matches committed transition record."
            );
        }
        String dest = destForMode(targetAccessMode);
        validateExactReadyTargetPackage(
                targetAccessMode,
                liveTrack.getAccessMode().name(),
                liveTrack.getPublicationStatus().name(),
                rec.audioMediaAssetId(),
                rec.sourceVersionNumber(),
                rec.targetPackageUuid(),
                rec.targetDestination() != null ? rec.targetDestination() : dest,
                targetAccessMode == ScreenTrackAccessMode.PUBLIC
        );

        return new TrackTransitionResponse(
                ScreenEntryAudioTrackDTO.fromDomain(liveTrack),
                "COMPLETED",
                targetAccessMode.name(),
                liveTrack.getAccessMode().name(),
                liveTrack.getPublicationStatus().name(),
                targetAccessMode == ScreenTrackAccessMode.PUBLIC,
                null,
                new ScreenHlsTrackTransitionPort.TransitionOutcome(
                        true,
                        "COMPLETED",
                        dest,
                        rec.targetPackageUuid(),
                        rec.sourcePackageId(),
                        rec.targetBasePrefix(),
                        true,
                        targetAccessMode == ScreenTrackAccessMode.PUBLIC,
                        false,
                        null,
                        "Idempotent transition validated against live Screen and Media state."
                )
        );
    }

    private ScreenTrackTransitionRecord recoverExpiredStagedCopyToBlocked(
            ScreenTrackTransitionRecord rec,
            ScreenEntryAudioTrack liveTrack,
            Instant now
    ) {
        Optional<ScreenTrackTransitionRecord> claimedOpt = transitionJournalPort.tryClaimExpiredStagedCopyForRecovery(
                rec.transitionId(),
                instanceOwnerId,
                now.plus(DEFAULT_RECONCILE_LEASE),
                now
        );
        if (claimedOpt.isEmpty()) {
            throw blocked(
                    "CONCURRENT_TRANSITION_IN_PROGRESS",
                    "PENDING",
                    rec.requestedAccessMode().name(),
                    liveTrack,
                    "NONE",
                    liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Concurrent recovery or active lease currently owns expired STAGED_COPY transition."
            );
        }
        ScreenTrackTransitionRecord claimed = claimedOpt.get();
        String targetDest = claimed.targetDestination() != null
                ? claimed.targetDestination()
                : destForMode(claimed.requestedAccessMode());

        OptionalPackageSummary readyTarget = null;
        try {
            readyTarget = hlsTrackTransitionPort.findReadyPackage(
                    claimed.audioMediaAssetId(),
                    claimed.sourceVersionNumber(),
                    targetDest
            );
        } catch (RuntimeException ignored) {
            // Preserve partial diagnostic state safely
        }
        boolean publicExposure = "PUBLIC_HLS".equals(targetDest)
                || hlsTrackTransitionPort.hasAnyPublicPackageExposure(claimed.audioMediaAssetId());

        UUID observedTargetUuid = readyTarget != null && readyTarget.packageUuid() != null
                ? readyTarget.packageUuid()
                : claimed.targetPackageUuid();
        String errorCode;
        String diagnosticNote;
        if (readyTarget != null && "READY".equals(readyTarget.status())) {
            errorCode = "STAGED_COPY_ABANDONED_UNCOMMITTED";
            diagnosticNote = "Expired STAGED_COPY found verified READY target package ["
                    + observedTargetUuid + "] in " + targetDest
                    + " without Screen commit; moved non-destructively to BLOCKED (no DELETE, no auto-publish).";
        } else if ("PUBLIC_HLS".equals(targetDest)) {
            errorCode = "STAGED_COPY_INTERRUPTED_PUBLIC_UNVERIFIED";
            diagnosticNote = "Expired STAGED_COPY toward PUBLIC_HLS has no READY target package ("
                    + (publicExposure ? "possible partial public artifacts remain in PUBLIC_HLS; no DELETE issued"
                    : "copy aborted before completion")
                    + "). Screen track remains " + liveTrack.getAccessMode() + ".";
        } else {
            errorCode = "STAGED_COPY_INTERRUPTED_INCOMPLETE";
            diagnosticNote = "Expired STAGED_COPY toward " + targetDest
                    + " did not reach READY or Screen commit; released cleanly to BLOCKED with zero DELETE.";
        }

        return transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                claimed.transitionId(),
                claimed.ownerInstanceId(),
                claimed.claimGeneration(),
                observedTargetUuid,
                claimed.targetBasePrefix(),
                targetDest,
                errorCode,
                diagnosticNote,
                nowMicros()
        ).orElseThrow(() -> blocked(
                "CONCURRENT_TRANSITION_IN_PROGRESS",
                "PENDING",
                rec.requestedAccessMode().name(),
                liveTrack,
                "NONE",
                liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                "Recovery claim was superseded before BLOCKED evidence persisted."
        ));
    }

    private TrackTransitionResponse reconcileScreenCommittedRecord(
            ScreenTrackTransitionRecord rec,
            ScreenEntryAudioTrack liveTrack,
            Instant now
    ) {
        if (liveTrack.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED) {
            throw blocked(
                    "TRACK_ARCHIVED",
                    "BLOCKED",
                    rec.requestedAccessMode().name(),
                    liveTrack,
                    "NONE",
                    liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Cannot reconcile: audio track has been archived."
            );
        }
        if (liveTrack.getAccessMode() != rec.requestedAccessMode()) {
            throw blocked(
                    "CONCURRENT_STATE_MISMATCH",
                    "BLOCKED",
                    rec.requestedAccessMode().name(),
                    liveTrack,
                    "NONE",
                    liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Cannot reconcile: Screen track access mode does not match SCREEN_COMMITTED journal."
            );
        }
        ActiveAssetVersionInfo activeVer = mediaContractPort.findActiveAssetVersion(rec.audioMediaAssetId(), "AUDIO")
                .orElseThrow(() -> blocked(
                        "SOURCE_ASSET_VERSION_UNAVAILABLE",
                        "BLOCKED",
                        rec.requestedAccessMode().name(),
                        liveTrack,
                        "NONE",
                        liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                        "Cannot reconcile: Audio MediaAsset is unavailable or inactive."
                ));
        if (!rec.audioMediaAssetId().equals(activeVer.assetId())
                || activeVer.currentVersionNumber() != rec.sourceVersionNumber()) {
            throw blocked(
                    "SOURCE_ASSET_VERSION_CHANGED",
                    "BLOCKED",
                    rec.requestedAccessMode().name(),
                    liveTrack,
                    "NONE",
                    liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Cannot reconcile: Audio MediaAsset version changed from v"
                            + rec.sourceVersionNumber() + " to v" + activeVer.currentVersionNumber() + "."
            );
        }

        Optional<ScreenTrackTransitionRecord> claimOpt = transitionJournalPort.tryClaimScreenCommittedForReconciliation(
                rec.transitionId(),
                instanceOwnerId,
                now.plus(DEFAULT_RECONCILE_LEASE),
                now
        );
        if (claimOpt.isEmpty()) {
            var latestOpt = transitionJournalPort.findByIdempotencyKey(rec.idempotencyKey());
            if (latestOpt.isPresent() && latestOpt.get().phase() == TransitionPhase.COMPLETED) {
                ScreenTrackTransitionRecord done = latestOpt.get();
                String doneDest = destForMode(done.requestedAccessMode());
                validateExactReadyTargetPackage(
                        done.requestedAccessMode(),
                        liveTrack.getAccessMode().name(),
                        liveTrack.getPublicationStatus().name(),
                        done.audioMediaAssetId(),
                        done.sourceVersionNumber(),
                        done.targetPackageUuid(),
                        done.targetDestination() != null ? done.targetDestination() : doneDest,
                        done.requestedAccessMode() == ScreenTrackAccessMode.PUBLIC
                );
                return new TrackTransitionResponse(
                        ScreenEntryAudioTrackDTO.fromDomain(liveTrack),
                        "COMPLETED",
                        done.requestedAccessMode().name(),
                        liveTrack.getAccessMode().name(),
                        liveTrack.getPublicationStatus().name(),
                        done.requestedAccessMode() == ScreenTrackAccessMode.PUBLIC,
                        null,
                        new ScreenHlsTrackTransitionPort.TransitionOutcome(
                                true,
                                "COMPLETED",
                                doneDest,
                                done.targetPackageUuid(),
                                done.sourcePackageId(),
                                done.targetBasePrefix(),
                                true,
                                done.requestedAccessMode() == ScreenTrackAccessMode.PUBLIC,
                                false,
                                null,
                                "Transition finalization already completed cleanly."
                        )
                );
            }
            throw blocked(
                    "CONCURRENT_TRANSITION_IN_PROGRESS",
                    "PENDING",
                    rec.requestedAccessMode().name(),
                    liveTrack,
                    "NONE",
                    liveTrack.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Concurrent finalizer currently holds active lease for SCREEN_COMMITTED completion."
            );
        }

        ScreenTrackTransitionRecord claimed = claimOpt.get();
        String claimedOwner = claimed.ownerInstanceId();
        long claimedGen = claimed.claimGeneration();
        String targetDest = claimed.targetDestination() != null
                ? claimed.targetDestination()
                : destForMode(claimed.requestedAccessMode());
        boolean completed = false;
        try {
            // Mandatory exact target READY package revalidation BEFORE post-commit finalization or COMPLETED mark!
            validateExactReadyTargetPackage(
                    claimed.requestedAccessMode(),
                    liveTrack.getAccessMode().name(),
                    liveTrack.getPublicationStatus().name(),
                    claimed.audioMediaAssetId(),
                    claimed.sourceVersionNumber(),
                    claimed.targetPackageUuid(),
                    targetDest,
                    claimed.requestedAccessMode() == ScreenTrackAccessMode.PUBLIC
            );

            // Non-destructive Media post-commit finalizer (preserves reusable global AUDIO_ONLY READY packages)
            if (claimed.sourcePackageId() != null) {
                boolean finalized = hlsTrackTransitionPort.finalizeSourcePackageSupersession(claimed.sourcePackageId(), nowMicros());
                if (!finalized) {
                    throw blocked(
                            "SOURCE_SUPERSESSION_FAILED",
                            "PENDING",
                            claimed.requestedAccessMode().name(),
                            liveTrack,
                            targetDest,
                            claimed.requestedAccessMode() == ScreenTrackAccessMode.PUBLIC,
                            "Media post-commit finalization did not confirm completion; journal stays SCREEN_COMMITTED for retry."
                    );
                }
            }

            // Strictly claim-fenced COMPLETED persistence (rejects expired or superseded claim!)
            try {
                transitionJournalPort.markCompletedIfClaimHeld(
                        claimed.transitionId(),
                        claimedOwner,
                        claimedGen,
                        nowMicros()
                );
            } catch (ScreenTrackConcurrentModificationException ex) {
                throw blocked(
                        "STALE_RECONCILIATION_CLAIM",
                        "PENDING",
                        claimed.requestedAccessMode().name(),
                        liveTrack,
                        targetDest,
                        claimed.requestedAccessMode() == ScreenTrackAccessMode.PUBLIC,
                        ex.getMessage()
                );
            }
            completed = true;

            return new TrackTransitionResponse(
                    ScreenEntryAudioTrackDTO.fromDomain(liveTrack),
                    "COMPLETED",
                    claimed.requestedAccessMode().name(),
                    liveTrack.getAccessMode().name(),
                    liveTrack.getPublicationStatus().name(),
                    claimed.requestedAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    null,
                    new ScreenHlsTrackTransitionPort.TransitionOutcome(
                            true,
                            "COMPLETED",
                            targetDest,
                            claimed.targetPackageUuid(),
                            claimed.sourcePackageId(),
                            claimed.targetBasePrefix(),
                            true,
                            claimed.requestedAccessMode() == ScreenTrackAccessMode.PUBLIC,
                            false,
                            null,
                            "Finalized transition with claim-fenced completion and preserved source package."
                    )
            );
        } finally {
            if (!completed) {
                try {
                    transitionJournalPort.releaseReconciliationLeaseIfClaimHeld(
                            claimed.transitionId(),
                            claimedOwner,
                            claimedGen,
                            nowMicros()
                    );
                } catch (RuntimeException ignored) {
                    // Claim lease remains fenced by claimGeneration & expires naturally
                }
            }
        }
    }

    private void validateExactReadyTargetPackage(
            ScreenTrackAccessMode requestedMode,
            String effectiveModeName,
            String pubStatusName,
            UUID expectedAudioAssetId,
            int expectedAudioVersionNumber,
            UUID expectedTargetPackageUuid,
            String expectedTargetDestination,
            boolean priorPublicUrlsRemainAccessible
    ) {
        String expectedModeDest = destForMode(requestedMode);
        String resolvedDest = expectedTargetDestination != null ? expectedTargetDestination : expectedModeDest;
        if (!expectedModeDest.equals(resolvedDest)) {
            throw new ScreenTrackTransitionBlockedException(
                    "TARGET_PACKAGE_DESTINATION_MISMATCH",
                    "BLOCKED",
                    requestedMode.name(),
                    effectiveModeName,
                    pubStatusName,
                    resolvedDest,
                    priorPublicUrlsRemainAccessible,
                    "Target storage destination [" + resolvedDest + "] does not match requested mode " + requestedMode + "."
            );
        }
        if (expectedTargetPackageUuid == null) {
            throw new ScreenTrackTransitionBlockedException(
                    "TARGET_PACKAGE_UUID_MISSING",
                    "BLOCKED",
                    requestedMode.name(),
                    effectiveModeName,
                    pubStatusName,
                    resolvedDest,
                    priorPublicUrlsRemainAccessible,
                    "Expected target READY package UUID is missing; cannot commit or complete transition."
            );
        }
        OptionalPackageSummary target = hlsTrackTransitionPort.findReadyPackage(
                expectedAudioAssetId,
                expectedAudioVersionNumber,
                resolvedDest
        );
        if (target == null) {
            throw new ScreenTrackTransitionBlockedException(
                    "TARGET_PACKAGE_MISSING",
                    "BLOCKED",
                    requestedMode.name(),
                    effectiveModeName,
                    pubStatusName,
                    resolvedDest,
                    priorPublicUrlsRemainAccessible,
                    "Required READY target HLS package is missing for asset [" + expectedAudioAssetId
                            + "] v" + expectedAudioVersionNumber + " at " + resolvedDest + "."
            );
        }
        if (!"READY".equals(target.status())) {
            throw new ScreenTrackTransitionBlockedException(
                    "TARGET_PACKAGE_NOT_READY",
                    "BLOCKED",
                    requestedMode.name(),
                    effectiveModeName,
                    pubStatusName,
                    resolvedDest,
                    priorPublicUrlsRemainAccessible,
                    "Target HLS package is not READY; observed status=" + target.status() + "."
            );
        }
        if (target.packageUuid() == null || !expectedTargetPackageUuid.equals(target.packageUuid())) {
            throw new ScreenTrackTransitionBlockedException(
                    "TARGET_PACKAGE_IDENTITY_MISMATCH",
                    "BLOCKED",
                    requestedMode.name(),
                    effectiveModeName,
                    pubStatusName,
                    resolvedDest,
                    priorPublicUrlsRemainAccessible,
                    "Target READY HLS package identity mismatch: expected [" + expectedTargetPackageUuid
                            + "] but found [" + target.packageUuid() + "]."
            );
        }
        if (target.assetId() == null || !expectedAudioAssetId.equals(target.assetId())) {
            throw new ScreenTrackTransitionBlockedException(
                    "TARGET_PACKAGE_ASSET_MISMATCH",
                    "BLOCKED",
                    requestedMode.name(),
                    effectiveModeName,
                    pubStatusName,
                    resolvedDest,
                    priorPublicUrlsRemainAccessible,
                    "Target READY HLS package assetId mismatch: expected [" + expectedAudioAssetId
                            + "] but found [" + target.assetId() + "]."
            );
        }
        if (target.sourceVersionNumber() != expectedAudioVersionNumber) {
            throw new ScreenTrackTransitionBlockedException(
                    "TARGET_PACKAGE_VERSION_MISMATCH",
                    "BLOCKED",
                    requestedMode.name(),
                    effectiveModeName,
                    pubStatusName,
                    resolvedDest,
                    priorPublicUrlsRemainAccessible,
                    "Target READY HLS package source version mismatch: expected v" + expectedAudioVersionNumber
                            + " but found v" + target.sourceVersionNumber() + "."
            );
        }
        if (!resolvedDest.equals(target.storageDestination())) {
            throw new ScreenTrackTransitionBlockedException(
                    "TARGET_PACKAGE_DESTINATION_MISMATCH",
                    "BLOCKED",
                    requestedMode.name(),
                    effectiveModeName,
                    pubStatusName,
                    resolvedDest,
                    priorPublicUrlsRemainAccessible,
                    "Target READY HLS package destination mismatch: expected [" + resolvedDest
                            + "] but found [" + target.storageDestination() + "]."
            );
        }
    }

    private CommitResult commitTrackFlipAndJournal(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            UUID entryId,
            UUID trackId,
            ScreenTrackAccessMode targetAccessMode,
            ScreenTrackAccessMode expectedAccessMode,
            ScreenTrackPublicationStatus expectedPublicationStatus,
            long expectedRevocationEpoch,
            long expectedPersistenceVersion,
            UUID expectedAudioAssetId,
            int expectedAudioVersionNumber,
            UUID sourcePackageId,
            UUID targetPackageUuid,
            String targetDestination,
            String targetBasePrefix,
            Instant now
    ) {
        if (transactionTemplate != null) {
            return transactionTemplate.execute(status -> lockFlipAndSave(
                    transitionId, expectedOwnerId, expectedClaimGeneration, entryId, trackId, targetAccessMode,
                    expectedAccessMode, expectedPublicationStatus, expectedRevocationEpoch, expectedPersistenceVersion,
                    expectedAudioAssetId, expectedAudioVersionNumber, sourcePackageId, targetPackageUuid,
                    targetDestination, targetBasePrefix, now
            ));
        }
        return lockFlipAndSave(
                transitionId, expectedOwnerId, expectedClaimGeneration, entryId, trackId, targetAccessMode,
                expectedAccessMode, expectedPublicationStatus, expectedRevocationEpoch, expectedPersistenceVersion,
                expectedAudioAssetId, expectedAudioVersionNumber, sourcePackageId, targetPackageUuid,
                targetDestination, targetBasePrefix, now
        );
    }

    private CommitResult lockFlipAndSave(
            UUID transitionId,
            String expectedOwnerId,
            long expectedClaimGeneration,
            UUID entryId,
            UUID trackId,
            ScreenTrackAccessMode targetAccessMode,
            ScreenTrackAccessMode expectedAccessMode,
            ScreenTrackPublicationStatus expectedPublicationStatus,
            long expectedRevocationEpoch,
            long expectedPersistenceVersion,
            UUID expectedAudioAssetId,
            int expectedAudioVersionNumber,
            UUID sourcePackageId,
            UUID targetPackageUuid,
            String targetDestination,
            String targetBasePrefix,
            Instant now
    ) {
        LockedAudioTrackSnapshot lockedSnapshot = audioTrackRepository.findSnapshotByIdForUpdate(trackId)
                .orElseThrow(() -> new IllegalArgumentException("Audio track not found: " + trackId));
        ScreenEntryAudioTrack locked = lockedSnapshot.track();
        if (!entryId.equals(locked.getScreenEntryId())) {
            throw new IllegalArgumentException("Audio track does not belong to ScreenEntry: " + entryId);
        }
        if (locked.getPublicationStatus() == ScreenTrackPublicationStatus.ARCHIVED) {
            throw blocked(
                    "TRACK_ARCHIVED",
                    "BLOCKED",
                    targetAccessMode.name(),
                    locked,
                    "NONE",
                    locked.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Archived audio track cannot transition visibility."
            );
        }
        if (targetAccessMode == ScreenTrackAccessMode.PUBLIC
                && locked.getPublicationStatus() != ScreenTrackPublicationStatus.PUBLISHED) {
            throw blocked(
                    "TRACK_NOT_PUBLISHED",
                    "BLOCKED",
                    targetAccessMode.name(),
                    locked,
                    targetDestination,
                    "PUBLIC_HLS".equals(targetDestination),
                    "Audio track is no longer PUBLISHED; aborting public access-mode commit."
            );
        }
        if (locked.getAccessMode() != expectedAccessMode
                || locked.getPublicationStatus() != expectedPublicationStatus
                || locked.getRevocationEpoch() != expectedRevocationEpoch
                || !expectedAudioAssetId.equals(locked.getAudioMediaAssetId())
                || lockedSnapshot.persistenceVersion() != expectedPersistenceVersion) {
            throw blocked(
                    "CONCURRENT_STATE_MISMATCH",
                    "BLOCKED",
                    targetAccessMode.name(),
                    locked,
                    destForMode(locked.getAccessMode()),
                    locked.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Track state changed concurrently during storage transition; revalidation failed."
            );
        }

        // MANDATORY final MediaAsset validation: archived, deleted, wrong type, or missing version MUST fail closed!
        ActiveAssetVersionInfo currentMediaVer = mediaContractPort.findActiveAssetVersion(expectedAudioAssetId, "AUDIO")
                .orElseThrow(() -> blocked(
                        "SOURCE_ASSET_VERSION_UNAVAILABLE",
                        "BLOCKED",
                        targetAccessMode.name(),
                        locked,
                        "NONE",
                        locked.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                        "Audio MediaAsset is archived, deleted, wrong type, or has no active version before final commit."
                ));
        if (!expectedAudioAssetId.equals(currentMediaVer.assetId())
                || currentMediaVer.currentVersionNumber() < 1
                || currentMediaVer.currentVersionNumber() != expectedAudioVersionNumber) {
            throw blocked(
                    "SOURCE_ASSET_VERSION_CHANGED",
                    "BLOCKED",
                    targetAccessMode.name(),
                    locked,
                    "NONE",
                    locked.getAccessMode() == ScreenTrackAccessMode.PUBLIC,
                    "Audio MediaAsset active version changed or disappeared during transition (expected v"
                            + expectedAudioVersionNumber + ", found v" + currentMediaVer.currentVersionNumber() + ")."
            );
        }

        // MANDATORY exact READY target package verification BEFORE mutating Screen track or journal!
        validateExactReadyTargetPackage(
                targetAccessMode,
                locked.getAccessMode().name(),
                locked.getPublicationStatus().name(),
                expectedAudioAssetId,
                expectedAudioVersionNumber,
                targetPackageUuid,
                targetDestination,
                locked.getAccessMode() == ScreenTrackAccessMode.PUBLIC || "PUBLIC_HLS".equals(targetDestination)
        );

        locked.changeAccessMode(targetAccessMode, now);
        ScreenEntryAudioTrack savedTrack = audioTrackRepository.saveWithExpectedVersion(locked, expectedPersistenceVersion);
        ScreenTrackTransitionRecord committedRec;
        try {
            committedRec = transitionJournalPort.markScreenCommittedInCurrentTx(
                    transitionId,
                    expectedOwnerId,
                    expectedClaimGeneration,
                    sourcePackageId,
                    targetPackageUuid,
                    targetBasePrefix,
                    now
            );
        } catch (ScreenTrackConcurrentModificationException ex) {
            throw blocked(
                    "STAGED_COPY_LEASE_LOST",
                    "BLOCKED",
                    targetAccessMode.name(),
                    locked,
                    targetDestination,
                    locked.getAccessMode() == ScreenTrackAccessMode.PUBLIC || "PUBLIC_HLS".equals(targetDestination),
                    ex.getMessage()
            );
        }
        return new CommitResult(savedTrack, committedRec);
    }

    private void requireEntryBelongsToTitle(UUID titleId, UUID entryId) {
        titleRepository.findById(titleId).orElseThrow(() -> new ScreenTitleNotFoundException(titleId));
        ScreenEntry entry = entryRepository.findById(entryId).orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (!titleId.equals(entry.getTitleId())) {
            throw new ScreenEntryNotFoundException(entryId);
        }
    }

    private void safeMarkJournalBlockedIfClaimHeld(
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
        if (transitionJournalPort == null || transitionId == null || expectedOwnerId == null) {
            return;
        }
        try {
            transitionJournalPort.markBlockedWithEvidenceIfClaimHeld(
                    transitionId,
                    expectedOwnerId,
                    expectedClaimGeneration,
                    targetPackageUuid,
                    targetBasePrefix,
                    targetDestination,
                    errorCode,
                    recoveryNote,
                    now
            );
        } catch (RuntimeException ignored) {
            // Do not mask primary transition failure
        }
    }

    private static boolean isLeaseActive(ScreenTrackTransitionRecord rec, Instant now) {
        return rec.leaseExpiresAt() != null && !now.isAfter(rec.leaseExpiresAt().truncatedTo(ChronoUnit.MICROS));
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static String errorCodeForCancellation(CancellationCause cause) {
        return switch (cause) {
            case HEARTBEAT_REJECTED, LEASE_DEADLINE_EXCEEDED -> "STAGED_COPY_LEASE_LOST";
            case ATTEMPT_TIMEOUT -> "TRANSITION_ATTEMPT_TIMEOUT";
            case SHUTDOWN_REQUESTED -> "TRANSITION_SHUTDOWN_CANCELLED";
            case EXECUTION_THREAD_INTERRUPTED -> "TRANSITION_INTERRUPTED";
        };
    }

    private static boolean shouldAttemptLocalBlockedEvidence(CancellationCause cause) {
        return cause == CancellationCause.ATTEMPT_TIMEOUT
                || cause == CancellationCause.SHUTDOWN_REQUESTED
                || cause == CancellationCause.EXECUTION_THREAD_INTERRUPTED;
    }

    private static String destForMode(ScreenTrackAccessMode mode) {
        return mode == ScreenTrackAccessMode.PUBLIC ? "PUBLIC_HLS" : "PRIVATE_HLS";
    }

    private static ScreenTrackTransitionBlockedException blocked(
            String errorCode,
            String transitionStatus,
            String requestedMode,
            ScreenEntryAudioTrack track,
            String resolvedDest,
            boolean priorPublicAccessible,
            String message
    ) {
        return new ScreenTrackTransitionBlockedException(
                errorCode,
                transitionStatus,
                requestedMode,
                track.getAccessMode().name(),
                track.getPublicationStatus().name(),
                resolvedDest,
                priorPublicAccessible,
                message
        );
    }

    private record CommitResult(
            ScreenEntryAudioTrack savedTrack,
            ScreenTrackTransitionRecord journalRecord
    ) {
    }

    public record TrackTransitionResponse(
            ScreenEntryAudioTrackDTO track,
            String transitionStatus,
            String requestedAccessMode,
            String effectiveAccessMode,
            String trackPublicationStatus,
            boolean priorPublicUrlsRemainAccessible,
            String errorCode,
            ScreenHlsTrackTransitionPort.TransitionOutcome storageOutcome
    ) {
        public TrackTransitionResponse(
                ScreenEntryAudioTrackDTO track,
                ScreenHlsTrackTransitionPort.TransitionOutcome storageOutcome
        ) {
            this(
                    track,
                    storageOutcome != null && storageOutcome.transitionStatus() != null
                            ? storageOutcome.transitionStatus()
                            : "COMPLETED",
                    track != null && track.accessMode() != null ? track.accessMode().name() : null,
                    track != null && track.accessMode() != null ? track.accessMode().name() : null,
                    track != null && track.publicationStatus() != null ? track.publicationStatus().name() : null,
                    storageOutcome != null && storageOutcome.priorPublicUrlsRemainAccessible(),
                    storageOutcome != null ? storageOutcome.errorCode() : null,
                    storageOutcome
            );
        }
    }
}
