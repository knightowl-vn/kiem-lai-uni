package com.universe.media.application.hls;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;

/**
 * Bounded structured diagnostic summary of one controlled run-once worker invocation (MS-08 HLS-2B3B2).
 * Never stores secrets, signed URLs, credentials, or raw request/response bodies.
 */
public record HlsWorkerRunOutcome(
        HlsWorkerRuntimeStatus status,
        String workerId,
        UUID jobId,
        UUID assetId,
        UUID packageId,
        long leaseGeneration,
        int attemptNumber,
        String stage,
        int heartbeatSuccessCount,
        int heartbeatFailureCount,
        String diagnosticReason,
        Duration elapsedDuration,
        boolean safelyDrained,
        HlsPackagingAttemptOutcome coreOutcome,
        Throwable cleanupFailure
) {

    public static final int MAX_REASON_LENGTH = 1000;

    public HlsWorkerRunOutcome {
        Objects.requireNonNull(status, "status cannot be null.");
        workerId = HlsWorkerIdentity.validate(workerId);
        if (leaseGeneration < 0L) {
            throw new IllegalArgumentException("leaseGeneration cannot be negative.");
        }
        if (attemptNumber < 0) {
            throw new IllegalArgumentException("attemptNumber cannot be negative.");
        }
        if (stage == null || stage.isBlank()) {
            throw new IllegalArgumentException("stage cannot be blank.");
        }
        Objects.requireNonNull(elapsedDuration, "elapsedDuration cannot be null.");
        if (elapsedDuration.isNegative()) {
            elapsedDuration = Duration.ZERO;
        }
        diagnosticReason = boundDiagnostic(diagnosticReason);
    }

    public static HlsWorkerRunOutcome idle(String workerId, Duration elapsed) {
        return new HlsWorkerRunOutcome(
                HlsWorkerRuntimeStatus.IDLE,
                workerId,
                null,
                null,
                null,
                0L,
                0,
                "CLAIM",
                0,
                0,
                "No claimable HLS packaging job available.",
                elapsed,
                true,
                null,
                null
        );
    }

    public static HlsWorkerRunOutcome admissionRejected(String workerId, String reason, Duration elapsed) {
        return new HlsWorkerRunOutcome(
                HlsWorkerRuntimeStatus.ADMISSION_REJECTED,
                workerId,
                null,
                null,
                null,
                0L,
                0,
                "ADMISSION",
                0,
                0,
                reason,
                elapsed,
                true,
                null,
                null
        );
    }

    public static HlsWorkerRunOutcome preClaimShutdown(String workerId, Duration elapsed) {
        return new HlsWorkerRunOutcome(
                HlsWorkerRuntimeStatus.SHUTDOWN_REQUESTED,
                workerId,
                null,
                null,
                null,
                0L,
                0,
                "PRE_CLAIM",
                0,
                0,
                "Worker runtime shutdown requested prior to claiming work.",
                elapsed,
                true,
                null,
                null
        );
    }

    public static HlsWorkerRunOutcome operationalBlocked(String workerId, String stage, String reason, Duration elapsed) {
        return new HlsWorkerRunOutcome(
                HlsWorkerRuntimeStatus.OPERATIONAL_BLOCKED,
                workerId,
                null,
                null,
                null,
                0L,
                0,
                stage,
                0,
                0,
                reason,
                elapsed,
                true,
                null,
                null
        );
    }

    public static HlsWorkerRunOutcome claimOrRuntimeError(
            String workerId,
            String stage,
            String reason,
            Duration elapsed
    ) {
        return new HlsWorkerRunOutcome(
                HlsWorkerRuntimeStatus.CLAIM_OR_RUNTIME_ERROR,
                workerId,
                null,
                null,
                null,
                0L,
                0,
                stage,
                0,
                0,
                reason,
                elapsed,
                true,
                null,
                null
        );
    }

    private static String boundDiagnostic(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > MAX_REASON_LENGTH ? trimmed.substring(0, MAX_REASON_LENGTH) : trimmed;
    }
}
