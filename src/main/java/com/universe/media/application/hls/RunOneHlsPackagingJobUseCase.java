package com.universe.media.application.hls;

import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Passive, bounded, run-once orchestrator coordinating:
 * Resource Admission -> DB Job Claim -> Heartbeat Supervision -> B1 Non-Tx Worker Core ->
 * Physical Drain & Cleanup (MS-08 HLS-2B3B2).
 *
 * <p><strong>Dormancy & Operational Boundary Notice:</strong>
 * This class never creates a background scheduler or polling loop and performs zero work on
 * construction. Production live R2 execution and periodic scheduling remain disabled unless
 * explicitly activated and wired in future checkpoints.
 */
public class RunOneHlsPackagingJobUseCase {

    private static final Logger log = LoggerFactory.getLogger(RunOneHlsPackagingJobUseCase.class);

    private static final class ActiveAttempt {
        final ClaimedVideoPackagingLease lease;
        final SupervisedHlsPackagingLeaseGuard leaseGuard;
        final HlsPackagingHeartbeatSupervisor supervisor;
        final CountDownLatch allPhysicalDrainedLatch = new CountDownLatch(1);
        final Object stateMonitor = new Object();
        final AtomicBoolean b1Finished = new AtomicBoolean(false);
        final AtomicInteger activePhysicalWorkCount = new AtomicInteger(1); // initial unit = owned B1 worker thread
        final AtomicReference<HlsPackagingAttemptOutcome> coreOutcome = new AtomicReference<>();
        final AtomicReference<Throwable> unexpectedError = new AtomicReference<>();
        final AtomicReference<Throwable> cleanupError = new AtomicReference<>();
        private final HlsWorkerAdmissionPort.AdmissionLease admissionLease;
        private final Set<ActiveAttempt> activeAttempts;

        ActiveAttempt(
                ClaimedVideoPackagingLease lease,
                SupervisedHlsPackagingLeaseGuard leaseGuard,
                HlsPackagingHeartbeatSupervisor supervisor,
                HlsWorkerAdmissionPort.AdmissionLease admissionLease,
                Set<ActiveAttempt> activeAttempts
        ) {
            this.lease = lease;
            this.leaseGuard = leaseGuard;
            this.supervisor = supervisor;
            this.admissionLease = admissionLease;
            this.activeAttempts = activeAttempts;
        }

        void notifyStateChanged() {
            synchronized (stateMonitor) {
                stateMonitor.notifyAll();
            }
        }

        HlsPackagingLeaseGuard.PhysicalWorkToken registerChildPhysicalWork(String label) {
            while (true) {
                int current = activePhysicalWorkCount.get();
                if (current <= 0) {
                    throw new IllegalStateException(
                            "Attempt physical ownership already drained; cannot attach work [" + label + "]."
                    );
                }
                if (activePhysicalWorkCount.compareAndSet(current, current + 1)) {
                    AtomicBoolean released = new AtomicBoolean(false);
                    return () -> {
                        if (released.compareAndSet(false, true)) {
                            releaseOnePhysicalWorkUnit();
                        }
                    };
                }
            }
        }

        void markB1FinishedAndReleaseThreadUnit() {
            b1Finished.set(true);
            releaseOnePhysicalWorkUnit();
        }

        private void releaseOnePhysicalWorkUnit() {
            int remaining = activePhysicalWorkCount.decrementAndGet();
            if (remaining == 0) {
                try {
                    admissionLease.release();
                } finally {
                    activeAttempts.remove(this);
                    allPhysicalDrainedLatch.countDown();
                    notifyStateChanged();
                }
            } else {
                notifyStateChanged();
            }
        }
    }

    private final HlsWorkerAdmissionPort admissionPort;
    private final ClaimMediaVideoPackagingJobUseCase claimJobUseCase;
    private final HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase;
    private final ClaimedHlsPackagingLeaseProcessor processLeaseUseCase;
    private final HlsWorkerRuntimePolicy policy;
    private final ClockPort clockPort;
    private final LongSupplier nanoTimeSupplier;
    private final HlsPackagingHeartbeatSupervisor.SchedulerFactory schedulerFactory;
    private final ThreadPoolExecutor workerExecutor;
    private volatile HlsStorageHealthGate storageHealthGateOrNull;
    private volatile HlsStorageHealthGate.StorageReadinessProbe storageRecoveryProbeOrNull;

    private final AtomicBoolean shutdownRequested = new AtomicBoolean(false);
    private final Set<ActiveAttempt> activeAttempts = ConcurrentHashMap.newKeySet();
    private final Object submissionLock = new Object();

    public RunOneHlsPackagingJobUseCase(
            HlsWorkerAdmissionPort admissionPort,
            ClaimMediaVideoPackagingJobUseCase claimJobUseCase,
            HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase,
            ClaimedHlsPackagingLeaseProcessor processLeaseUseCase,
            HlsWorkerRuntimePolicy policy,
            ClockPort clockPort
    ) {
        this(
                admissionPort,
                claimJobUseCase,
                heartbeatUseCase,
                processLeaseUseCase,
                policy,
                clockPort,
                System::nanoTime,
                null
        );
    }

    RunOneHlsPackagingJobUseCase(
            HlsWorkerAdmissionPort admissionPort,
            ClaimMediaVideoPackagingJobUseCase claimJobUseCase,
            HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase,
            ClaimedHlsPackagingLeaseProcessor processLeaseUseCase,
            HlsWorkerRuntimePolicy policy,
            ClockPort clockPort,
            LongSupplier nanoTimeSupplier
    ) {
        this(
                admissionPort,
                claimJobUseCase,
                heartbeatUseCase,
                processLeaseUseCase,
                policy,
                clockPort,
                nanoTimeSupplier,
                null
        );
    }

    RunOneHlsPackagingJobUseCase(
            HlsWorkerAdmissionPort admissionPort,
            ClaimMediaVideoPackagingJobUseCase claimJobUseCase,
            HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase,
            ClaimedHlsPackagingLeaseProcessor processLeaseUseCase,
            HlsWorkerRuntimePolicy policy,
            ClockPort clockPort,
            LongSupplier nanoTimeSupplier,
            HlsPackagingHeartbeatSupervisor.SchedulerFactory schedulerFactory
    ) {
        this.admissionPort = Objects.requireNonNull(admissionPort, "HlsWorkerAdmissionPort cannot be null.");
        this.claimJobUseCase = Objects.requireNonNull(claimJobUseCase, "ClaimMediaVideoPackagingJobUseCase cannot be null.");
        this.heartbeatUseCase = Objects.requireNonNull(heartbeatUseCase, "HeartbeatMediaVideoPackagingJobUseCase cannot be null.");
        this.processLeaseUseCase = Objects.requireNonNull(processLeaseUseCase, "ClaimedHlsPackagingLeaseProcessor cannot be null.");
        this.policy = Objects.requireNonNull(policy, "HlsWorkerRuntimePolicy cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        this.nanoTimeSupplier = Objects.requireNonNull(nanoTimeSupplier, "nanoTimeSupplier cannot be null.");
        this.schedulerFactory = schedulerFactory;
        this.workerExecutor = createBoundedWorkerPool(policy.maxConcurrentJobs());
    }

    /**
     * Attaches an optional bounded R2 storage-health gate (F-06). When OPEN, {@link #runOnce()}
     * returns {@link HlsWorkerRuntimeStatus#OPERATIONAL_BLOCKED} before claiming new jobs so
     * queued episodes are preserved in {@code PENDING} across shared R2 outages or 401/403 errors.
     */
    public void setStorageHealthGate(HlsStorageHealthGate storageHealthGate) {
        this.storageHealthGateOrNull = storageHealthGate;
    }

    /**
     * Attaches an optional bounded storage readiness probe invoked strictly when recovering from
     * an expired OPEN storage-health cooldown BEFORE claiming another queued episode.
     */
    public void setStorageRecoveryProbe(HlsStorageHealthGate.StorageReadinessProbe storageRecoveryProbe) {
        this.storageRecoveryProbeOrNull = storageRecoveryProbe;
    }

    public HlsWorkerRunOutcome runOnce() {
        long runStartNanos = nanoTimeSupplier.getAsLong();
        if (shutdownRequested.get()) {
            return HlsWorkerRunOutcome.preClaimShutdown(policy.workerId(), elapsedSince(runStartNanos));
        }

        HlsStorageHealthGate healthGate = this.storageHealthGateOrNull;
        if (healthGate != null) {
            Optional<String> blocked = healthGate.checkGateOrProbeRecovery(this.storageRecoveryProbeOrNull);
            if (blocked.isPresent()) {
                return HlsWorkerRunOutcome.operationalBlocked(
                        policy.workerId(),
                        "STORAGE_HEALTH_GATE",
                        blocked.get(),
                        elapsedSince(runStartNanos)
                );
            }
        }

        HlsWorkerAdmissionPort.AdmissionDecision admission = admissionPort.tryAcquire();
        if (!admission.admitted()) {
            return HlsWorkerRunOutcome.admissionRejected(
                    policy.workerId(),
                    admission.reasonCode() + ": " + admission.detailMessage(),
                    elapsedSince(runStartNanos)
            );
        }

        HlsWorkerAdmissionPort.AdmissionLease admissionLease = admission.lease();
        boolean ownershipTransferred = false;
        try {
            if (shutdownRequested.get()) {
                return HlsWorkerRunOutcome.preClaimShutdown(policy.workerId(), elapsedSince(runStartNanos));
            }

            final Optional<ClaimedVideoPackagingLease> claimedOpt;
            try {
                if (policy.sourceLocalityFilter().isRestricted()) {
                    claimedOpt = claimJobUseCase.claimNext(
                            policy.workerId(),
                            policy.leaseDuration(),
                            policy.outputProviderId(),
                            policy.outputBucketName(),
                            policy.segmentDurationSeconds(),
                            policy.packagingMode(),
                            policy.sourceLocalityFilter()
                    );
                } else {
                    claimedOpt = policy.packagingMode() == MediaVideoPackagingMode.LEGACY
                            ? claimJobUseCase.claimNext(
                                    policy.workerId(),
                                    policy.leaseDuration(),
                                    policy.outputProviderId(),
                                    policy.outputBucketName(),
                                    policy.segmentDurationSeconds()
                            )
                            : claimJobUseCase.claimNext(
                                    policy.workerId(),
                                    policy.leaseDuration(),
                                    policy.outputProviderId(),
                                    policy.outputBucketName(),
                                    policy.segmentDurationSeconds(),
                                    policy.packagingMode()
                            );
                }
            } catch (Throwable claimEx) {
                log.warn("HLS worker [{}] failed claiming packaging job: {}", policy.workerId(), claimEx.getMessage());
                return HlsWorkerRunOutcome.claimOrRuntimeError(
                        policy.workerId(),
                        "CLAIM",
                        "Job claim failed: " + claimEx.getMessage(),
                        elapsedSince(runStartNanos)
                );
            }

            if (claimedOpt.isEmpty()) {
                return HlsWorkerRunOutcome.idle(policy.workerId(), elapsedSince(runStartNanos));
            }

            ClaimedVideoPackagingLease lease = claimedOpt.get();
            if (lease.packagingMode() != policy.packagingMode()) {
                return HlsWorkerRunOutcome.claimOrRuntimeError(
                        policy.workerId(),
                        "MODE_MISMATCH",
                        "Claimed job [" + lease.jobId() + "] mode " + lease.packagingMode()
                                + " does not match worker mode " + policy.packagingMode() + ".",
                        elapsedSince(runStartNanos)
                );
            }
            if (shutdownRequested.get()) {
                return new HlsWorkerRunOutcome(
                        HlsWorkerRuntimeStatus.SHUTDOWN_REQUESTED,
                        policy.workerId(),
                        lease.jobId(),
                        lease.assetId(),
                        lease.packageId(),
                        lease.leaseGeneration(),
                        lease.attemptNumber(),
                        "POST_CLAIM_PRE_EXECUTION",
                        0,
                        0,
                        "Worker shutdown requested before starting execution.",
                        elapsedSince(runStartNanos),
                        true,
                        null,
                        null
                );
            }

            AtomicReference<ActiveAttempt> attemptRef = new AtomicReference<>();
            SupervisedHlsPackagingLeaseGuard leaseGuard = new SupervisedHlsPackagingLeaseGuard(
                    lease.jobId(),
                    policy.workerId(),
                    lease.leaseGeneration(),
                    lease.leaseExpiresAt(),
                    policy.leaseSafetyMargin(),
                    clockPort,
                    () -> {
                        ActiveAttempt a = attemptRef.get();
                        if (a != null) {
                            a.notifyStateChanged();
                        }
                    },
                    label -> {
                        ActiveAttempt a = attemptRef.get();
                        if (a == null) {
                            throw new IllegalStateException("ActiveAttempt not initialized for physical work [" + label + "].");
                        }
                        return a.registerChildPhysicalWork(label);
                    },
                    policy.offlineComputationGrace()
            );
            HlsPackagingHeartbeatSupervisor supervisor = schedulerFactory != null
                    ? new HlsPackagingHeartbeatSupervisor(
                            lease,
                            policy.workerId(),
                            leaseGuard,
                            heartbeatUseCase,
                            policy,
                            clockPort,
                            nanoTimeSupplier,
                            schedulerFactory
                    )
                    : new HlsPackagingHeartbeatSupervisor(
                            lease,
                            policy.workerId(),
                            leaseGuard,
                            heartbeatUseCase,
                            policy,
                            clockPort,
                            nanoTimeSupplier
                    );
            ActiveAttempt attempt = new ActiveAttempt(lease, leaseGuard, supervisor, admissionLease, activeAttempts);
            attemptRef.set(attempt);
            try {
                synchronized (submissionLock) {
                    if (shutdownRequested.get()) {
                        return postClaimShutdownOutcome(lease, runStartNanos);
                    }
                    activeAttempts.add(attempt);
                    try {
                        workerExecutor.execute(() -> executeOnOwnedWorkerThread(attempt));
                        ownershipTransferred = true;
                    } catch (Throwable inner) {
                        activeAttempts.remove(attempt);
                        throw inner;
                    }
                }
            } catch (Throwable submitFailure) {
                log.warn("HLS worker [{}] failed submitting physical execution for job [{}]: {}",
                        policy.workerId(), lease.jobId(), submitFailure.getMessage());
                return new HlsWorkerRunOutcome(
                        HlsWorkerRuntimeStatus.CLAIM_OR_RUNTIME_ERROR,
                        policy.workerId(),
                        lease.jobId(),
                        lease.assetId(),
                        lease.packageId(),
                        lease.leaseGeneration(),
                        lease.attemptNumber(),
                        "SUBMIT_EXECUTION",
                        0,
                        0,
                        "Failed submitting execution task: " + submitFailure.getMessage(),
                        elapsedSince(runStartNanos),
                        true,
                        null,
                        null
                );
            }

            boolean terminated = awaitAttemptTermination(attempt, runStartNanos);
            return buildOutcomeAfterWait(attempt, terminated, runStartNanos);
        } finally {
            if (!ownershipTransferred) {
                admissionLease.release();
            }
        }
    }

    /**
     * Requests idempotent graceful shutdown, actively cancelling/interrupting any live attempt
     * and waiting up to {@code policy.shutdownGrace()} for physical task termination.
     */
    public HlsWorkerShutdownResult shutdown() {
        long startNanos = nanoTimeSupplier.getAsLong();
        synchronized (submissionLock) {
            shutdownRequested.set(true);
            workerExecutor.shutdown();
            for (ActiveAttempt attempt : activeAttempts) {
                attempt.leaseGuard.cancelAndInterrupt(
                        SupervisedHlsPackagingLeaseGuard.CancellationCause.SHUTDOWN_REQUESTED,
                        "Worker shutdown requested."
                );
            }
        }

        long graceNanos = policy.shutdownGrace().toNanos();
        long deadlineNanos = addNanosSaturating(startNanos, graceNanos);

        boolean interrupted = false;
        for (ActiveAttempt attempt : activeAttempts) {
            long remainingNanos = Math.max(0L, deadlineNanos - nanoTimeSupplier.getAsLong());
            try {
                if (remainingNanos > 0L) {
                    attempt.allPhysicalDrainedLatch.await(remainingNanos, TimeUnit.NANOSECONDS);
                }
            } catch (InterruptedException ie) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }

        int remainingActive = activeAttempts.size();
        if (remainingActive == 0) {
            try {
                workerExecutor.awaitTermination(250L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
        return new HlsWorkerShutdownResult(remainingActive == 0, remainingActive, elapsedSince(startNanos));
    }

    private HlsWorkerRunOutcome postClaimShutdownOutcome(ClaimedVideoPackagingLease lease, long runStartNanos) {
        return new HlsWorkerRunOutcome(
                HlsWorkerRuntimeStatus.SHUTDOWN_REQUESTED,
                policy.workerId(),
                lease.jobId(),
                lease.assetId(),
                lease.packageId(),
                lease.leaseGeneration(),
                lease.attemptNumber(),
                "POST_CLAIM_PRE_EXECUTION",
                0,
                0,
                "Worker shutdown requested before starting execution.",
                elapsedSince(runStartNanos),
                true,
                null,
                null
        );
    }

    public boolean isShutdownRequested() {
        return shutdownRequested.get();
    }

    public int activePhysicalAttemptCount() {
        return activeAttempts.size();
    }

    public String workerId() {
        return policy.workerId();
    }

    private void executeOnOwnedWorkerThread(ActiveAttempt attempt) {
        try {
            attempt.leaseGuard.bindExecutionThread(Thread.currentThread());
            attempt.supervisor.start();
            if (shutdownRequested.get()) {
                attempt.leaseGuard.cancelAndInterrupt(
                        SupervisedHlsPackagingLeaseGuard.CancellationCause.SHUTDOWN_REQUESTED,
                        "Worker shutdown requested prior to stage execution."
                );
            }
            HlsPackagingAttemptOutcome outcome =
                    processLeaseUseCase.process(attempt.lease, policy.workerId(), attempt.leaseGuard);
            attempt.coreOutcome.set(outcome);
        } catch (Throwable t) {
            attempt.unexpectedError.set(t);
        } finally {
            try {
                try {
                    attempt.leaseGuard.markTerminalOutcomeReached();
                } finally {
                    // Clear any leftover worker-thread interrupt after detaching executionThread before thread reuse
                    Thread.interrupted();
                }
                attempt.supervisor.stop();
            } catch (Throwable cleanupEx) {
                attempt.cleanupError.compareAndSet(null, cleanupEx);
                log.warn("Unexpected error stopping HLS heartbeat supervisor for job [{}]: {}",
                        attempt.lease.jobId(), cleanupEx.getMessage(), cleanupEx);
            } finally {
                attempt.markB1FinishedAndReleaseThreadUnit();
            }
        }
    }

    private boolean awaitAttemptTermination(ActiveAttempt attempt, long runStartNanos) {
        Duration effectiveAttemptBudget = policy.resolveMaxAttemptDuration(attempt.lease.encodingProfile());
        long attemptDeadlineNanos = addNanosSaturating(runStartNanos, effectiveAttemptBudget.toNanos());
        long pollStepNanos = TimeUnit.MILLISECONDS.toNanos(50L);
        boolean callerInterrupted = false;

        try {
            while (true) {
                if (attempt.allPhysicalDrainedLatch.getCount() == 0L) {
                    return true;
                }
                boolean guardCancelled = attempt.leaseGuard.isCancelled();
                boolean guardNonLive = !attempt.leaseGuard.isLocalComputationAllowed();
                if (guardNonLive && !guardCancelled) {
                    attempt.leaseGuard.cancelAndInterrupt(
                            SupervisedHlsPackagingLeaseGuard.CancellationCause.LEASE_DEADLINE_EXCEEDED,
                            "Confirmed lease safety deadline (and any bounded offline computation grace) exceeded while awaiting attempt."
                    );
                    guardCancelled = true;
                }
                if (shutdownRequested.get() || guardCancelled || attempt.b1Finished.get()) {
                    break;
                }
                long nowNanos = nanoTimeSupplier.getAsLong();
                long remainingBudgetNanos = attemptDeadlineNanos - nowNanos;
                if (remainingBudgetNanos <= 0L) {
                    attempt.leaseGuard.cancelAndInterrupt(
                            SupervisedHlsPackagingLeaseGuard.CancellationCause.ATTEMPT_TIMEOUT,
                            "Attempt wall-clock budget (" + effectiveAttemptBudget + ") exceeded."
                    );
                    break;
                }
                long waitStepMillis = Math.max(
                        1L,
                        TimeUnit.NANOSECONDS.toMillis(Math.min(pollStepNanos, remainingBudgetNanos))
                );
                synchronized (attempt.stateMonitor) {
                    if (attempt.allPhysicalDrainedLatch.getCount() == 0L
                            || shutdownRequested.get()
                            || attempt.leaseGuard.isCancelled()
                            || !attempt.leaseGuard.isLocalComputationAllowed()
                            || attempt.b1Finished.get()) {
                        continue;
                    }
                    try {
                        attempt.stateMonitor.wait(waitStepMillis);
                    } catch (InterruptedException ie) {
                        callerInterrupted = true;
                        attempt.leaseGuard.cancelAndInterrupt(
                                SupervisedHlsPackagingLeaseGuard.CancellationCause.SHUTDOWN_REQUESTED,
                                "Coordinator caller interrupted while awaiting attempt."
                        );
                        break;
                    }
                }
            }

            // Bounded drain grace after cancellation/timeout/shutdown or B1 return with detached upload work
            long graceDeadline = addNanosSaturating(nanoTimeSupplier.getAsLong(), policy.shutdownGrace().toNanos());
            while (attempt.allPhysicalDrainedLatch.getCount() > 0L) {
                long remainingGrace = graceDeadline - nanoTimeSupplier.getAsLong();
                if (remainingGrace <= 0L) {
                    return false;
                }
                try {
                    if (attempt.allPhysicalDrainedLatch.await(remainingGrace, TimeUnit.NANOSECONDS)) {
                        return true;
                    }
                } catch (InterruptedException ie) {
                    callerInterrupted = true;
                    attempt.leaseGuard.cancelAndInterrupt(
                            SupervisedHlsPackagingLeaseGuard.CancellationCause.SHUTDOWN_REQUESTED,
                            "Coordinator caller interrupted during bounded physical drain."
                    );
                }
            }
            return true;
        } finally {
            if (callerInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private HlsWorkerRunOutcome buildOutcomeAfterWait(
            ActiveAttempt attempt,
            boolean safelyDrained,
            long runStartNanos
    ) {
        Duration elapsed = elapsedSince(runStartNanos);
        ClaimedVideoPackagingLease lease = attempt.lease;
        int hbOk = attempt.supervisor.heartbeatSuccessCount();
        int hbFail = attempt.supervisor.heartbeatFailureCount();

        if (!safelyDrained) {
            boolean b1Done = attempt.b1Finished.get();
            boolean hbActive = !attempt.supervisor.isSchedulerTerminated();
            String stage;
            String drainDetail;
            if (!b1Done) {
                stage = "DRAIN_TIMEOUT";
                drainDetail = "Physical worker thread did not terminate within shutdownGrace (" + policy.shutdownGrace() + ").";
            } else if (hbActive) {
                stage = "HEARTBEAT_DRAIN_TIMEOUT";
                drainDetail = "Heartbeat supervisor thread remained physically active beyond shutdownGrace (" + policy.shutdownGrace() + ").";
            } else {
                stage = "DETACHED_UPLOAD_DRAIN_TIMEOUT";
                drainDetail = "Detached storage upload workers remained active beyond shutdownGrace (" + policy.shutdownGrace() + ").";
            }
            HlsPackagingAttemptOutcome existingCore = attempt.coreOutcome.get();
            Throwable combinedCleanup = combineFailures(
                    existingCore != null ? existingCore.cleanupFailure() : null,
                    attempt.cleanupError.get()
            );
            String combinedReason = attempt.leaseGuard.cancellationReason()
                    .map(r -> r + " [" + drainDetail + "]")
                    .orElse(drainDetail);
            return new HlsWorkerRunOutcome(
                    HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED,
                    policy.workerId(),
                    lease.jobId(),
                    lease.assetId(),
                    lease.packageId(),
                    lease.leaseGeneration(),
                    lease.attemptNumber(),
                    stage,
                    hbOk,
                    hbFail,
                    combinedReason,
                    elapsed,
                    false,
                    existingCore,
                    combinedCleanup
            );
        }

        HlsPackagingAttemptOutcome coreOutcome = attempt.coreOutcome.get();
        Throwable unexpected = attempt.unexpectedError.get();
        Throwable cleanupEx = attempt.cleanupError.get();
        if (unexpected == null && coreOutcome == null && cleanupEx != null) {
            unexpected = cleanupEx;
        }
        if (unexpected != null) {
            return new HlsWorkerRunOutcome(
                    HlsWorkerRuntimeStatus.CLAIM_OR_RUNTIME_ERROR,
                    policy.workerId(),
                    lease.jobId(),
                    lease.assetId(),
                    lease.packageId(),
                    lease.leaseGeneration(),
                    lease.attemptNumber(),
                    "SUPERVISION_EXECUTION",
                    hbOk,
                    hbFail,
                    unexpected.getMessage() != null ? unexpected.getMessage() : unexpected.getClass().getSimpleName(),
                    elapsed,
                    true,
                    null,
                    unexpected
            );
        }

        if (coreOutcome == null) {
            return new HlsWorkerRunOutcome(
                    HlsWorkerRuntimeStatus.STALE_OR_CANCELLED,
                    policy.workerId(),
                    lease.jobId(),
                    lease.assetId(),
                    lease.packageId(),
                    lease.leaseGeneration(),
                    lease.attemptNumber(),
                    "SUPERVISION_EXECUTION",
                    hbOk,
                    hbFail,
                    attempt.leaseGuard.cancellationReason().orElse("Cancelled cleanly."),
                    elapsed,
                    true,
                    null,
                    cleanupEx
            );
        }

        HlsWorkerRuntimeStatus mappedStatus = mapOutcomeStatus(coreOutcome, attempt.leaseGuard);
        String reason = coreOutcome.diagnosticMessage() != null
                ? coreOutcome.diagnosticMessage()
                : attempt.leaseGuard.cancellationReason().orElse(null);

        return new HlsWorkerRunOutcome(
                mappedStatus,
                policy.workerId(),
                lease.jobId(),
                lease.assetId(),
                lease.packageId(),
                lease.leaseGeneration(),
                lease.attemptNumber(),
                "COMPLETE",
                hbOk,
                hbFail,
                reason,
                elapsed,
                true,
                coreOutcome,
                combineFailures(coreOutcome.cleanupFailure(), cleanupEx)
        );
    }

    private static Throwable combineFailures(Throwable primary, Throwable secondary) {
        if (primary == null) {
            return secondary;
        }
        if (secondary != null && primary != secondary) {
            primary.addSuppressed(secondary);
        }
        return primary;
    }

    private static HlsWorkerRuntimeStatus mapOutcomeStatus(
            HlsPackagingAttemptOutcome coreOutcome,
            SupervisedHlsPackagingLeaseGuard leaseGuard
    ) {
        if (coreOutcome.status() == HlsPackagingOutcomeStatus.SUCCESS) {
            return HlsWorkerRuntimeStatus.SUCCESS;
        }
        return switch (coreOutcome.status()) {
            case TRANSIENT_FAILURE -> HlsWorkerRuntimeStatus.TRANSIENT_FAILURE;
            case PERMANENT_FAILURE -> HlsWorkerRuntimeStatus.PERMANENT_FAILURE;
            case OPERATIONAL_BLOCKED -> HlsWorkerRuntimeStatus.OPERATIONAL_BLOCKED;
            case STALE_OR_CANCELLED -> {
                SupervisedHlsPackagingLeaseGuard.CancellationCause cause = leaseGuard.cancellationCause().orElse(null);
                if (cause == SupervisedHlsPackagingLeaseGuard.CancellationCause.ATTEMPT_TIMEOUT) {
                    yield HlsWorkerRuntimeStatus.ATTEMPT_TIMED_OUT;
                }
                if (cause == SupervisedHlsPackagingLeaseGuard.CancellationCause.SHUTDOWN_REQUESTED) {
                    yield HlsWorkerRuntimeStatus.SHUTDOWN_REQUESTED;
                }
                yield HlsWorkerRuntimeStatus.STALE_OR_CANCELLED;
            }
            case SUCCESS -> HlsWorkerRuntimeStatus.SUCCESS;
        };
    }

    private Duration elapsedSince(long startNanos) {
        long delta = Math.max(0L, nanoTimeSupplier.getAsLong() - startNanos);
        return Duration.ofNanos(delta);
    }

    private static long addNanosSaturating(long base, long delta) {
        if (delta <= 0L) {
            return base;
        }
        long sum = base + delta;
        if (((base ^ sum) & (delta ^ sum)) < 0L) {
            return Long.MAX_VALUE;
        }
        return sum;
    }

    private static ThreadPoolExecutor createBoundedWorkerPool(int maxConcurrentJobs) {
        AtomicInteger seq = new AtomicInteger(0);
        ThreadFactory factory = runnable -> {
            Thread t = new Thread(runnable, "hls-pkg-worker-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        // Bounded workQueue (capacity = maxConcurrentJobs) eliminates the microsecond handoff race
        // where a finishing worker thread releases its admission permit and counts down
        // allPhysicalDrainedLatch just before returning from Runnable.run() into getTask().
        // Concurrency remains strictly capped at maxConcurrentJobs by admissionPort + core/max pool size.
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                maxConcurrentJobs,
                maxConcurrentJobs,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(maxConcurrentJobs),
                factory,
                new ThreadPoolExecutor.AbortPolicy()
        );
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }
}
