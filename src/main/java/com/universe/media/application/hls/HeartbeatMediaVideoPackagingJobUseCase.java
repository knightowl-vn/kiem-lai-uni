package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.shared.time.ClockPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Single-row conditional lease heartbeat. Modifies zero FK columns and acquires zero parent locks.
 */
@Service
public class HeartbeatMediaVideoPackagingJobUseCase {

    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final ClockPort clockPort;

    public HeartbeatMediaVideoPackagingJobUseCase(
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            ClockPort clockPort
    ) {
        this.packagingJobRepositoryPort = Objects.requireNonNull(packagingJobRepositoryPort, "MediaVideoPackagingJobRepositoryPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean execute(UUID jobId, String workerId, long leaseGeneration, Duration leaseExtension) {
        return execute(jobId, MediaVideoPackagingMode.LEGACY, workerId, leaseGeneration, leaseExtension);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean execute(
            UUID jobId,
            MediaVideoPackagingMode expectedPackagingMode,
            String workerId,
            long leaseGeneration,
            Duration leaseExtension
    ) {
        Objects.requireNonNull(jobId, "Job ID cannot be null.");
        Objects.requireNonNull(expectedPackagingMode, "expectedPackagingMode cannot be null.");
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        if (workerId.isBlank()) {
            throw new IllegalArgumentException("workerId cannot be blank.");
        }
        Objects.requireNonNull(leaseExtension, "leaseExtension cannot be null.");
        if (leaseExtension.isNegative() || leaseExtension.isZero()) {
            throw new IllegalArgumentException("leaseExtension must be strictly positive.");
        }

        Instant now = clockPort.now();
        int updated = packagingJobRepositoryPort.updateHeartbeatIfLeaseMatches(
                jobId,
                expectedPackagingMode,
                workerId.trim(),
                leaseGeneration,
                now,
                now,
                now.plus(leaseExtension),
                now
        );
        return updated == 1;
    }

    public enum LeaseReconciliationStatus {
        STILL_LIVE,
        STILL_OWNED_EXPIRED_UNRECLAIMED,
        AUTHORITATIVELY_LOST_OR_CANCELLED
    }

    /**
     * Authoritative read-only reconciliation used strictly after a transient DB connectivity
     * outage when a heartbeat renewal returns {@code false}. Distinguishes an expired-but-unreclaimed
     * lease still belonging to the exact same worker/generation from authoritative cancellation,
     * supersession, completion, or reclaim by another worker.
     */
    @Transactional(readOnly = true, propagation = Propagation.REQUIRES_NEW)
    public LeaseReconciliationStatus inspectLeaseReconciliationStatus(
            UUID jobId,
            MediaVideoPackagingMode expectedPackagingMode,
            String workerId,
            long leaseGeneration
    ) {
        Objects.requireNonNull(jobId, "Job ID cannot be null.");
        Objects.requireNonNull(expectedPackagingMode, "expectedPackagingMode cannot be null.");
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId cannot be blank.");
        }
        String normalizedWorkerId = workerId.trim();
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findById(jobId).orElse(null);
        if (job == null) {
            return LeaseReconciliationStatus.AUTHORITATIVELY_LOST_OR_CANCELLED;
        }
        if (job.getStatus() != MediaVideoPackagingJobStatus.LEASED
                || job.getPackagingMode() != expectedPackagingMode
                || job.getLeaseGeneration() != leaseGeneration
                || !normalizedWorkerId.equals(job.getLeaseOwner())) {
            return LeaseReconciliationStatus.AUTHORITATIVELY_LOST_OR_CANCELLED;
        }
        Instant now = clockPort.now();
        if (job.getLeaseExpiresAt() != null && job.getLeaseExpiresAt().isAfter(now)) {
            return LeaseReconciliationStatus.STILL_LIVE;
        }
        return LeaseReconciliationStatus.STILL_OWNED_EXPIRED_UNRECLAIMED;
    }

    /**
     * Fenced conditional lease heartbeat with piggybacked durable progress telemetry in the
     * exact same single-row UPDATE transaction (CP06-A / V107). Returns {@code false} if the
     * lease was expired, reclaimed by a higher generation, cancelled, or completed.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean executeWithProgress(
            UUID jobId,
            MediaVideoPackagingMode expectedPackagingMode,
            String workerId,
            long leaseGeneration,
            Duration leaseExtension,
            HlsPackagingProgressSnapshot progressSnapshot
    ) {
        if (progressSnapshot == null) {
            return execute(jobId, expectedPackagingMode, workerId, leaseGeneration, leaseExtension);
        }
        Objects.requireNonNull(jobId, "Job ID cannot be null.");
        Objects.requireNonNull(expectedPackagingMode, "expectedPackagingMode cannot be null.");
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        if (workerId.isBlank()) {
            throw new IllegalArgumentException("workerId cannot be blank.");
        }
        Objects.requireNonNull(leaseExtension, "leaseExtension cannot be null.");
        if (leaseExtension.isNegative() || leaseExtension.isZero()) {
            throw new IllegalArgumentException("leaseExtension must be strictly positive.");
        }

        Instant now = clockPort.now();
        String boundedJson = progressSnapshot.toBoundedJson();
        int updated = packagingJobRepositoryPort.updateHeartbeatAndProgressIfLeaseMatches(
                jobId,
                expectedPackagingMode,
                workerId.trim(),
                leaseGeneration,
                now,
                now,
                now.plus(leaseExtension),
                progressSnapshot.phase(),
                progressSnapshot.overallPercent(),
                boundedJson,
                now
        );
        return updated == 1;
    }
}
