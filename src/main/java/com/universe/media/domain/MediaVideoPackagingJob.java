package com.universe.media.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Domain entity representing a fenced async HLS packaging job bound to an exact
 * immutable source {@link MediaAssetVersion}.
 */
public final class MediaVideoPackagingJob {

    public static final int DEFAULT_MAX_ATTEMPTS = 3;
    public static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    private final UUID id;
    private final UUID assetId;
    private final UUID sourceVersionId;
    private final int sourceVersionNumber;
    private final MediaVideoPackagingMode packagingMode;
    private String targetStorageRootId;
    private final String requestedRenditions;
    private final HlsEncodingProfile encodingProfile;
    private final Integer effectiveSegmentDurationSeconds;
    private final String effectiveX264Preset;
    private final HlsPackagingJobIntent jobIntent;
    private final UUID expectedActiveVideoPackageId;
    private final Long expectedActiveVideoPackageVersion;
    private final String incrementalIntentJson;
    private final String requestIdempotencyKey;
    private final Instant createdAt;

    private MediaVideoPackagingJobStatus status;
    private long leaseGeneration;
    private UUID currentPackageId;
    private int attemptCount;
    private final int maxAttempts;
    private String leaseOwner;
    private Instant leaseExpiresAt;
    private Instant heartbeatAt;
    private Instant attemptStartedAt;
    private HlsPackagingProgressPhase progressPhase;
    private Integer progressPercent;
    private String progressJson;
    private Instant nextAttemptAt;
    private String lastError;
    private Instant updatedAt;
    private Instant completedAt;
    private Long persistenceVersion;

    private MediaVideoPackagingJob(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            String requestedRenditions,
            HlsEncodingProfile encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            String effectiveX264Preset,
            HlsPackagingJobIntent jobIntent,
            UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersion,
            String incrementalIntentJson,
            String requestIdempotencyKey,
            MediaVideoPackagingJobStatus status,
            long leaseGeneration,
            UUID currentPackageId,
            int attemptCount,
            int maxAttempts,
            String leaseOwner,
            Instant leaseExpiresAt,
            Instant heartbeatAt,
            HlsPackagingProgressPhase progressPhase,
            Integer progressPercent,
            String progressJson,
            Instant nextAttemptAt,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            Long persistenceVersion
    ) {
        this.id = Objects.requireNonNull(id, "Job ID cannot be null.");
        this.assetId = Objects.requireNonNull(assetId, "Asset ID cannot be null.");
        this.sourceVersionId = Objects.requireNonNull(sourceVersionId, "Source version ID cannot be null.");
        if (sourceVersionNumber < 1) {
            throw new IllegalArgumentException("Source version number must be >= 1: " + sourceVersionNumber);
        }
        this.sourceVersionNumber = sourceVersionNumber;
        this.packagingMode = Objects.requireNonNull(packagingMode, "packagingMode cannot be null.");
        HlsRequestedRenditions validatedRenditions = HlsRequestedRenditions.fromCanonicalCsvOrNull(requestedRenditions);
        this.requestedRenditions = validatedRenditions != null ? validatedRenditions.toCanonicalCsv() : null;
        this.encodingProfile = encodingProfile;
        if (effectiveSegmentDurationSeconds != null
                && (effectiveSegmentDurationSeconds < MediaVideoHlsPackage.MIN_SEGMENT_DURATION_SECONDS
                        || effectiveSegmentDurationSeconds > MediaVideoHlsPackage.MAX_SEGMENT_DURATION_SECONDS)) {
            throw new IllegalArgumentException(
                    "effectiveSegmentDurationSeconds must be between "
                            + MediaVideoHlsPackage.MIN_SEGMENT_DURATION_SECONDS + " and "
                            + MediaVideoHlsPackage.MAX_SEGMENT_DURATION_SECONDS + ", got: " + effectiveSegmentDurationSeconds
            );
        }
        this.effectiveSegmentDurationSeconds = effectiveSegmentDurationSeconds;
        this.effectiveX264Preset = HlsEncodingProfile.validateEffectivePresetForProfile(encodingProfile, effectiveX264Preset);
        this.jobIntent = jobIntent;
        this.expectedActiveVideoPackageId = expectedActiveVideoPackageId;
        if (expectedActiveVideoPackageVersion != null && expectedActiveVideoPackageVersion < 0L) {
            throw new IllegalArgumentException(
                    "expectedActiveVideoPackageVersion cannot be negative: " + expectedActiveVideoPackageVersion
            );
        }
        this.expectedActiveVideoPackageVersion = expectedActiveVideoPackageVersion;
        if (incrementalIntentJson != null) {
            if (incrementalIntentJson.length() > HlsIncrementalJobIntent.MAX_JSON_LENGTH) {
                throw new IllegalArgumentException(
                        "incrementalIntentJson exceeds max length " + HlsIncrementalJobIntent.MAX_JSON_LENGTH
                );
            }
            HlsIncrementalJobIntent.parseStrict(incrementalIntentJson);
        }
        this.incrementalIntentJson = incrementalIntentJson;
        if (requestIdempotencyKey != null) {
            String trimmedKey = requestIdempotencyKey.trim();
            if (trimmedKey.isEmpty() || trimmedKey.length() > 128) {
                throw new IllegalArgumentException("requestIdempotencyKey must be 1..128 non-blank characters.");
            }
            this.requestIdempotencyKey = trimmedKey;
        } else {
            this.requestIdempotencyKey = null;
        }
        this.status = Objects.requireNonNull(status, "Job status cannot be null.");
        if (leaseGeneration < 0) {
            throw new IllegalArgumentException("leaseGeneration cannot be negative: " + leaseGeneration);
        }
        this.leaseGeneration = leaseGeneration;
        this.currentPackageId = currentPackageId;
        if (attemptCount < 0) {
            throw new IllegalArgumentException("attemptCount cannot be negative: " + attemptCount);
        }
        this.attemptCount = attemptCount;
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1: " + maxAttempts);
        }
        this.maxAttempts = maxAttempts;
        this.leaseOwner = leaseOwner;
        this.leaseExpiresAt = leaseExpiresAt;
        this.heartbeatAt = heartbeatAt;
        this.progressPhase = progressPhase;
        if (progressPercent != null && (progressPercent < 0 || progressPercent > 100)) {
            throw new IllegalArgumentException("progressPercent must be in [0, 100]: " + progressPercent);
        }
        this.progressPercent = progressPercent;
        if (progressJson != null && progressJson.length() > HlsPackagingProgressSnapshot.MAX_JSON_LENGTH) {
            throw new IllegalArgumentException(
                    "progressJson exceeds max length " + HlsPackagingProgressSnapshot.MAX_JSON_LENGTH
            );
        }
        this.progressJson = progressJson;
        this.nextAttemptAt = Objects.requireNonNull(nextAttemptAt, "nextAttemptAt cannot be null.");
        this.lastError = truncateError(lastError);
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt cannot be null.");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
        if (this.updatedAt.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("updatedAt cannot precede createdAt.");
        }
        this.completedAt = completedAt;
        this.persistenceVersion = persistenceVersion;
    }

    public static MediaVideoPackagingJob createPending(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            int maxAttempts,
            Instant now
    ) {
        return createPending(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                MediaVideoPackagingMode.LEGACY,
                maxAttempts,
                now
        );
    }

    public static MediaVideoPackagingJob createPending(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            int maxAttempts,
            Instant now
    ) {
        return createPending(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                packagingMode,
                null,
                maxAttempts,
                now
        );
    }

    public static MediaVideoPackagingJob createPending(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            String requestedRenditions,
            int maxAttempts,
            Instant now
    ) {
        return createPending(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                packagingMode,
                requestedRenditions,
                null,
                null,
                maxAttempts,
                now
        );
    }

    public static MediaVideoPackagingJob createPending(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            String requestedRenditions,
            HlsEncodingProfile encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            int maxAttempts,
            Instant now
    ) {
        return createPending(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                packagingMode,
                requestedRenditions,
                encodingProfile,
                effectiveSegmentDurationSeconds,
                null,
                maxAttempts,
                now
        );
    }

    public static MediaVideoPackagingJob createPending(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            String requestedRenditions,
            HlsEncodingProfile encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            String effectiveX264Preset,
            int maxAttempts,
            Instant now
    ) {
        return createPending(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                packagingMode,
                requestedRenditions,
                encodingProfile,
                effectiveSegmentDurationSeconds,
                effectiveX264Preset,
                null,
                null,
                null,
                null,
                null,
                maxAttempts,
                now
        );
    }

    public static MediaVideoPackagingJob createPending(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            String requestedRenditions,
            HlsEncodingProfile encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            String effectiveX264Preset,
            HlsPackagingJobIntent jobIntent,
            UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersion,
            String incrementalIntentJson,
            String requestIdempotencyKey,
            int maxAttempts,
            Instant now
    ) {
        return new MediaVideoPackagingJob(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                packagingMode,
                requestedRenditions,
                encodingProfile,
                effectiveSegmentDurationSeconds,
                effectiveX264Preset,
                jobIntent,
                expectedActiveVideoPackageId,
                expectedActiveVideoPackageVersion,
                incrementalIntentJson,
                requestIdempotencyKey,
                MediaVideoPackagingJobStatus.PENDING,
                0L,
                null,
                0,
                maxAttempts,
                null,
                null,
                null,
                HlsPackagingProgressPhase.QUEUED,
                null,
                null,
                now,
                null,
                now,
                now,
                null,
                null
        );
    }

    public static MediaVideoPackagingJob rehydrate(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingJobStatus status,
            long leaseGeneration,
            UUID currentPackageId,
            int attemptCount,
            int maxAttempts,
            String leaseOwner,
            Instant leaseExpiresAt,
            Instant heartbeatAt,
            Instant nextAttemptAt,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            Long persistenceVersion
    ) {
        return rehydrate(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                MediaVideoPackagingMode.LEGACY,
                status,
                leaseGeneration,
                currentPackageId,
                attemptCount,
                maxAttempts,
                leaseOwner,
                leaseExpiresAt,
                heartbeatAt,
                nextAttemptAt,
                lastError,
                createdAt,
                updatedAt,
                completedAt,
                persistenceVersion
        );
    }

    public static MediaVideoPackagingJob rehydrate(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            MediaVideoPackagingJobStatus status,
            long leaseGeneration,
            UUID currentPackageId,
            int attemptCount,
            int maxAttempts,
            String leaseOwner,
            Instant leaseExpiresAt,
            Instant heartbeatAt,
            Instant nextAttemptAt,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            Long persistenceVersion
    ) {
        return rehydrate(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                packagingMode,
                null,
                status,
                leaseGeneration,
                currentPackageId,
                attemptCount,
                maxAttempts,
                leaseOwner,
                leaseExpiresAt,
                heartbeatAt,
                null,
                null,
                null,
                nextAttemptAt,
                lastError,
                createdAt,
                updatedAt,
                completedAt,
                persistenceVersion
        );
    }

    public static MediaVideoPackagingJob rehydrate(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            String requestedRenditions,
            MediaVideoPackagingJobStatus status,
            long leaseGeneration,
            UUID currentPackageId,
            int attemptCount,
            int maxAttempts,
            String leaseOwner,
            Instant leaseExpiresAt,
            Instant heartbeatAt,
            HlsPackagingProgressPhase progressPhase,
            Integer progressPercent,
            String progressJson,
            Instant nextAttemptAt,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            Long persistenceVersion
    ) {
        return rehydrate(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                packagingMode,
                requestedRenditions,
                null,
                null,
                status,
                leaseGeneration,
                currentPackageId,
                attemptCount,
                maxAttempts,
                leaseOwner,
                leaseExpiresAt,
                heartbeatAt,
                progressPhase,
                progressPercent,
                progressJson,
                nextAttemptAt,
                lastError,
                createdAt,
                updatedAt,
                completedAt,
                persistenceVersion
        );
    }

    public static MediaVideoPackagingJob rehydrate(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            String requestedRenditions,
            HlsEncodingProfile encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            MediaVideoPackagingJobStatus status,
            long leaseGeneration,
            UUID currentPackageId,
            int attemptCount,
            int maxAttempts,
            String leaseOwner,
            Instant leaseExpiresAt,
            Instant heartbeatAt,
            HlsPackagingProgressPhase progressPhase,
            Integer progressPercent,
            String progressJson,
            Instant nextAttemptAt,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            Long persistenceVersion
    ) {
        return rehydrate(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                packagingMode,
                requestedRenditions,
                encodingProfile,
                effectiveSegmentDurationSeconds,
                null,
                status,
                leaseGeneration,
                currentPackageId,
                attemptCount,
                maxAttempts,
                leaseOwner,
                leaseExpiresAt,
                heartbeatAt,
                progressPhase,
                progressPercent,
                progressJson,
                nextAttemptAt,
                lastError,
                createdAt,
                updatedAt,
                completedAt,
                persistenceVersion
        );
    }

    public static MediaVideoPackagingJob rehydrate(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            String requestedRenditions,
            HlsEncodingProfile encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            String effectiveX264Preset,
            MediaVideoPackagingJobStatus status,
            long leaseGeneration,
            UUID currentPackageId,
            int attemptCount,
            int maxAttempts,
            String leaseOwner,
            Instant leaseExpiresAt,
            Instant heartbeatAt,
            HlsPackagingProgressPhase progressPhase,
            Integer progressPercent,
            String progressJson,
            Instant nextAttemptAt,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            Long persistenceVersion
    ) {
        return rehydrate(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                packagingMode,
                requestedRenditions,
                encodingProfile,
                effectiveSegmentDurationSeconds,
                effectiveX264Preset,
                null,
                null,
                null,
                null,
                null,
                status,
                leaseGeneration,
                currentPackageId,
                attemptCount,
                maxAttempts,
                leaseOwner,
                leaseExpiresAt,
                heartbeatAt,
                progressPhase,
                progressPercent,
                progressJson,
                nextAttemptAt,
                lastError,
                createdAt,
                updatedAt,
                completedAt,
                persistenceVersion
        );
    }

    public static MediaVideoPackagingJob rehydrate(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            MediaVideoPackagingMode packagingMode,
            String requestedRenditions,
            HlsEncodingProfile encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            String effectiveX264Preset,
            HlsPackagingJobIntent jobIntent,
            UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersion,
            String incrementalIntentJson,
            String requestIdempotencyKey,
            MediaVideoPackagingJobStatus status,
            long leaseGeneration,
            UUID currentPackageId,
            int attemptCount,
            int maxAttempts,
            String leaseOwner,
            Instant leaseExpiresAt,
            Instant heartbeatAt,
            HlsPackagingProgressPhase progressPhase,
            Integer progressPercent,
            String progressJson,
            Instant nextAttemptAt,
            String lastError,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            Long persistenceVersion
    ) {
        return new MediaVideoPackagingJob(
                id,
                assetId,
                sourceVersionId,
                sourceVersionNumber,
                packagingMode,
                requestedRenditions,
                encodingProfile,
                effectiveSegmentDurationSeconds,
                effectiveX264Preset,
                jobIntent,
                expectedActiveVideoPackageId,
                expectedActiveVideoPackageVersion,
                incrementalIntentJson,
                requestIdempotencyKey,
                status,
                leaseGeneration,
                currentPackageId,
                attemptCount,
                maxAttempts,
                leaseOwner,
                leaseExpiresAt,
                heartbeatAt,
                progressPhase,
                progressPercent,
                progressJson,
                nextAttemptAt,
                lastError,
                createdAt,
                updatedAt,
                completedAt,
                persistenceVersion
        );
    }

    public boolean isClaimableAt(Instant now) {
        Objects.requireNonNull(now, "Timestamp cannot be null.");
        if (this.status == MediaVideoPackagingJobStatus.PENDING) {
            return !this.nextAttemptAt.isAfter(now);
        }
        if (this.status == MediaVideoPackagingJobStatus.LEASED) {
            return this.leaseExpiresAt == null || !this.leaseExpiresAt.isAfter(now);
        }
        return false;
    }

    /**
     * Returns true iff this job is currently LEASED and its lease has not reached or passed expiration ({@code leaseExpiresAt > now}).
     */
    public boolean isLeaseActiveAt(Instant now) {
        Objects.requireNonNull(now, "Timestamp cannot be null.");
        return this.status == MediaVideoPackagingJobStatus.LEASED
                && this.leaseExpiresAt != null
                && this.leaseExpiresAt.isAfter(now);
    }

    public boolean hasExhaustedAttempts() {
        return this.attemptCount >= this.maxAttempts;
    }

    /**
     * Claims a PENDING job or reclaims an expired LEASED job, incrementing fencing generation and attempt count.
     */
    public long claimOrReclaimLease(
            String workerId,
            UUID attemptPackageId,
            Duration leaseDuration,
            Instant now
    ) {
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        if (workerId.isBlank() || workerId.trim().length() > 100) {
            throw new IllegalArgumentException("workerId must be 1..100 characters.");
        }
        Objects.requireNonNull(leaseDuration, "leaseDuration cannot be null.");
        if (leaseDuration.isNegative() || leaseDuration.isZero()) {
            throw new IllegalArgumentException("leaseDuration must be strictly positive.");
        }
        Objects.requireNonNull(now, "Timestamp cannot be null.");

        if (!isClaimableAt(now)) {
            throw new IllegalStateException("Packaging job [" + id + "] is not claimable in state " + status);
        }
        if (hasExhaustedAttempts()) {
            throw new IllegalStateException("Packaging job [" + id + "] has exhausted maxAttempts (" + maxAttempts + ").");
        }

        this.leaseGeneration += 1L;
        this.attemptCount += 1;
        this.status = MediaVideoPackagingJobStatus.LEASED;
        this.leaseOwner = workerId.trim();
        this.leaseExpiresAt = now.plus(leaseDuration);
        this.heartbeatAt = now;
        this.attemptStartedAt = now;
        this.currentPackageId = attemptPackageId;
        // Reset any stale progress telemetry from an earlier expired/failed attempt
        this.progressPhase = HlsPackagingProgressPhase.PROBING_SOURCE;
        this.progressPercent = null;
        this.progressJson = null;
        touch(now);
        return this.leaseGeneration;
    }

    /**
     * Exhausts a job permanently when an expired lease cannot be retried further.
     */
    public void markExhaustedFailure(String error, Instant now) {
        Objects.requireNonNull(now, "Timestamp cannot be null.");
        if (!hasExhaustedAttempts()) {
            throw new IllegalStateException("Cannot mark job exhausted before reaching maxAttempts.");
        }
        if (this.status != MediaVideoPackagingJobStatus.LEASED && this.status != MediaVideoPackagingJobStatus.PENDING) {
            throw new IllegalStateException("Only PENDING or LEASED job can transition to FAILED, was: " + status);
        }
        this.status = MediaVideoPackagingJobStatus.FAILED;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.progressPhase = HlsPackagingProgressPhase.FAILED;
        this.progressPercent = null;
        this.lastError = truncateError(error != null && !error.isBlank() ? error : "Exhausted max packaging attempts.");
        touch(now);
    }

    /**
     * Records a transient failure for the active fenced lease, scheduling retry if attempts remain or transitioning to FAILED.
     */
    public void recordAttemptFailure(
            String workerId,
            long expectedLeaseGeneration,
            String error,
            Duration retryBackoff,
            Instant now
    ) {
        recordAttemptFailure(workerId, expectedLeaseGeneration, error, retryBackoff, null, now);
    }

    /**
     * Records a transient failure for the active fenced lease while optionally persisting a
     * truthful final progress snapshot (e.g., {@code UPLOAD_FAILED_CHECKPOINT_RETAINED}) in the
     * same terminal database transaction.
     */
    public void recordAttemptFailure(
            String workerId,
            long expectedLeaseGeneration,
            String error,
            Duration retryBackoff,
            HlsPackagingProgressSnapshot finalProgressSnapshotOrNull,
            Instant now
    ) {
        assertValidActiveLease(workerId, expectedLeaseGeneration, now);
        Objects.requireNonNull(retryBackoff, "retryBackoff cannot be null.");
        clearActiveLeaseAndSetError(error, "Packaging attempt failed.");
        if (this.attemptCount < this.maxAttempts) {
            this.status = MediaVideoPackagingJobStatus.PENDING;
            this.nextAttemptAt = now.plus(retryBackoff);
            this.progressPhase = HlsPackagingProgressPhase.QUEUED;
            this.progressPercent = null;
            this.progressJson = finalProgressSnapshotOrNull != null
                    ? finalProgressSnapshotOrNull.toBoundedJson()
                    : null;
        } else {
            if (finalProgressSnapshotOrNull != null) {
                this.progressJson = finalProgressSnapshotOrNull.toBoundedJson();
            }
            this.status = MediaVideoPackagingJobStatus.FAILED;
            this.progressPhase = HlsPackagingProgressPhase.FAILED;
            this.progressPercent = null;
        }
        touch(now);
    }

    /**
     * Records a deterministic non-retryable permanent failure for the active fenced lease,
     * transitioning the job directly to terminal FAILED regardless of remaining attempts.
     */
    public void recordPermanentFailure(
            String workerId,
            long expectedLeaseGeneration,
            String error,
            Instant now
    ) {
        recordPermanentFailure(workerId, expectedLeaseGeneration, error, null, now);
    }

    /**
     * Records a deterministic non-retryable permanent failure while optionally persisting a
     * truthful final progress snapshot (e.g., {@code UPLOAD_FAILED_CHECKPOINT_RETAINED}) atomically.
     */
    public void recordPermanentFailure(
            String workerId,
            long expectedLeaseGeneration,
            String error,
            HlsPackagingProgressSnapshot finalProgressSnapshotOrNull,
            Instant now
    ) {
        assertValidActiveLease(workerId, expectedLeaseGeneration, now);
        clearActiveLeaseAndSetError(error, "Permanent non-retryable packaging failure.");
        if (finalProgressSnapshotOrNull != null) {
            this.progressJson = finalProgressSnapshotOrNull.toBoundedJson();
        }
        this.status = MediaVideoPackagingJobStatus.FAILED;
        this.progressPhase = HlsPackagingProgressPhase.FAILED;
        this.progressPercent = null;
        touch(now);
    }

    private void clearActiveLeaseAndSetError(String error, String defaultError) {
        this.lastError = truncateError(error != null && !error.isBlank() ? error : defaultError);
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
    }

    /**
     * Completes a fenced LEASED job when its package has been verified READY.
     */
    public void markSucceeded(
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedPackageId,
            Instant now
    ) {
        assertValidActiveLease(workerId, expectedLeaseGeneration, now);
        if (!Objects.equals(expectedPackageId, this.currentPackageId)) {
            throw new IllegalStateException("Package mismatch completing job [" + id + "].");
        }

        this.status = MediaVideoPackagingJobStatus.SUCCEEDED;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.lastError = null;
        this.progressPhase = HlsPackagingProgressPhase.COMPLETED;
        this.progressPercent = 100;
        this.completedAt = now;
        touch(now);
    }

    public void cancel(String reason, Instant now) {
        Objects.requireNonNull(now, "Timestamp cannot be null.");
        if (this.status == MediaVideoPackagingJobStatus.SUCCEEDED || this.status == MediaVideoPackagingJobStatus.CANCELLED) {
            return;
        }
        this.status = MediaVideoPackagingJobStatus.CANCELLED;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.progressPhase = HlsPackagingProgressPhase.CANCELLED;
        this.progressPercent = null;
        if (reason != null && !reason.isBlank()) {
            String trimmedReason = reason.trim();
            if (this.lastError != null && !this.lastError.isBlank() && !this.lastError.contains(trimmedReason)) {
                this.lastError = truncateError(trimmedReason + " | Lỗi lần thử trước: " + this.lastError.trim());
            } else {
                this.lastError = truncateError(trimmedReason);
            }
        }
        touch(now);
    }

    private void assertValidActiveLease(String workerId, long expectedLeaseGeneration, Instant now) {
        assertValidFencedOwner(workerId, expectedLeaseGeneration);
        Objects.requireNonNull(now, "Timestamp cannot be null.");
        if (!isLeaseActiveAt(now)) {
            throw new IllegalStateException(
                    "Lease expired for job [" + id + "] (leaseExpiresAt=" + this.leaseExpiresAt + ", now=" + now + ")."
            );
        }
    }

    private void assertValidFencedOwner(String workerId, long expectedLeaseGeneration) {
        if (this.status != MediaVideoPackagingJobStatus.LEASED) {
            throw new IllegalStateException("Job [" + id + "] is not LEASED (status=" + this.status + ").");
        }
        if (this.leaseGeneration != expectedLeaseGeneration) {
            throw new IllegalStateException(
                    "Stale lease generation for job [" + id + "]: expected " + expectedLeaseGeneration + ", actual " + this.leaseGeneration
            );
        }
        if (workerId == null || !workerId.trim().equals(this.leaseOwner)) {
            throw new IllegalStateException("Worker [" + workerId + "] does not own lease on job [" + id + "].");
        }
    }

    private void touch(Instant now) {
        if (now.isBefore(this.createdAt)) {
            throw new IllegalArgumentException("Timestamp cannot precede createdAt.");
        }
        this.updatedAt = now;
    }

    private static String truncateError(String error) {
        if (error == null) {
            return null;
        }
        String trimmed = error.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed.length() > 1000 ? trimmed.substring(0, 1000) : trimmed;
    }

    public UUID getId() { return id; }
    public UUID getAssetId() { return assetId; }
    public UUID getSourceVersionId() { return sourceVersionId; }
    public int getSourceVersionNumber() { return sourceVersionNumber; }
    public MediaVideoPackagingMode getPackagingMode() { return packagingMode; }
    public String getTargetStorageRootId() { return targetStorageRootId; }
    public MediaVideoPackagingJob withTargetStorageRootId(String storageRootId) {
        this.targetStorageRootId = (storageRootId != null && !storageRootId.isBlank()) ? storageRootId.trim() : null;
        return this;
    }
    public Instant getAttemptStartedAt() { return attemptStartedAt; }
    public MediaVideoPackagingJob withAttemptStartedAt(Instant attemptStartedAt) {
        this.attemptStartedAt = attemptStartedAt;
        return this;
    }
    public String getRequestedRenditions() { return requestedRenditions; }
    public HlsEncodingProfile getEncodingProfile() { return encodingProfile; }
    public HlsEncodingProfile effectiveEncodingProfile() {
        return HlsEncodingProfile.effectiveOrLegacyDefault(encodingProfile);
    }
    public Integer getEffectiveSegmentDurationSeconds() { return effectiveSegmentDurationSeconds; }
    public String getEffectiveX264Preset() { return effectiveX264Preset; }
    public HlsPackagingJobIntent getJobIntent() { return jobIntent; }
    public HlsPackagingJobIntent effectiveJobIntent() {
        return HlsPackagingJobIntent.effectiveOrDefault(jobIntent);
    }
    public UUID getExpectedActiveVideoPackageId() { return expectedActiveVideoPackageId; }
    public Long getExpectedActiveVideoPackageVersion() { return expectedActiveVideoPackageVersion; }
    public String getIncrementalIntentJson() { return incrementalIntentJson; }
    public String getRequestIdempotencyKey() { return requestIdempotencyKey; }
    public MediaVideoPackagingJobStatus getStatus() { return status; }
    public long getLeaseGeneration() { return leaseGeneration; }
    public UUID getCurrentPackageId() { return currentPackageId; }
    public int getAttemptCount() { return attemptCount; }
    public int getMaxAttempts() { return maxAttempts; }
    public String getLeaseOwner() { return leaseOwner; }
    public Instant getLeaseExpiresAt() { return leaseExpiresAt; }
    public Instant getHeartbeatAt() { return heartbeatAt; }
    public HlsPackagingProgressPhase getProgressPhase() { return progressPhase; }
    public Integer getProgressPercent() { return progressPercent; }
    public String getProgressJson() { return progressJson; }
    public Instant getNextAttemptAt() { return nextAttemptAt; }
    public String getLastError() { return lastError; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getCompletedAt() { return completedAt; }
    public Long getPersistenceVersion() { return persistenceVersion; }
}
