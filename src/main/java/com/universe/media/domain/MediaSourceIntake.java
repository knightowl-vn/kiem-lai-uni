package com.universe.media.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure domain aggregate representing one durable asynchronous source-intake item
 * (either an existing Worker-library source or a direct resumable remote upload).
 *
 * <p>Strictly separated from {@link MediaVideoPackagingJob} so transfer and validation
 * states never overload or corrupt the HLS packaging queue state machine.
 */
public final class MediaSourceIntake {

    private final UUID id;
    private final UUID batchId;
    private final String idempotencyKey;
    private final String actorPrincipal;
    private final String consumerModule;
    private final UUID consumerTitleId;
    private final UUID consumerTargetId;
    private final String consumerTargetLabel;
    private final Integer consumerEpisodeNumber;
    private final MediaSourceIntakeMode sourceMode;
    private final String targetWorkerId;
    private final String targetStorageRootId;
    private String sourceRelativePath;
    private final String originalFilename;
    private final long declaredSizeBytes;
    private long uploadedOffsetBytes;
    private final String requestedRenditions;
    private final String encodingProfile;
    private final boolean confirmStagedReplacement;
    private MediaSourceAction sourceAction;

    private MediaSourceIntakeStatus status;
    private String expectedContentSha256;
    private String verifiedSha256;
    private Double probedDurationSeconds;
    private Integer probedWidth;
    private Integer probedHeight;
    private String probedVideoCodec;
    private UUID mediaAssetId;
    private UUID mediaAssetVersionId;
    private UUID packagingJobId;
    private String failureCode;
    private String failureReason;
    private boolean retryEligible;
    private int attemptCount;
    private long leaseGeneration;
    private String leaseOwner;
    private Instant leaseExpiresAt;
    private Instant uploadExpiresAt;
    private final Instant createdAt;
    private Instant updatedAt;
    private Instant completedAt;
    private Long persistenceVersion;

    private MediaSourceIntake(
            UUID id,
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            String consumerModule,
            UUID consumerTitleId,
            UUID consumerTargetId,
            String consumerTargetLabel,
            Integer consumerEpisodeNumber,
            MediaSourceIntakeMode sourceMode,
            String targetWorkerId,
            String targetStorageRootId,
            String sourceRelativePath,
            String originalFilename,
            long declaredSizeBytes,
            long uploadedOffsetBytes,
            String requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement,
            MediaSourceIntakeStatus status,
            String verifiedSha256,
            Double probedDurationSeconds,
            Integer probedWidth,
            Integer probedHeight,
            String probedVideoCodec,
            UUID mediaAssetId,
            UUID mediaAssetVersionId,
            UUID packagingJobId,
            String failureCode,
            String failureReason,
            boolean retryEligible,
            int attemptCount,
            String leaseOwner,
            Instant leaseExpiresAt,
            Instant uploadExpiresAt,
            Instant createdAt,
            Instant updatedAt,
            Instant completedAt,
            Long persistenceVersion
    ) {
        this.id = Objects.requireNonNull(id, "id cannot be null.");
        this.batchId = Objects.requireNonNull(batchId, "batchId cannot be null.");
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.trim().length() > 128) {
            throw new IllegalArgumentException("idempotencyKey must be 1..128 characters.");
        }
        this.idempotencyKey = idempotencyKey.trim();
        this.actorPrincipal = (actorPrincipal != null && !actorPrincipal.isBlank()) ? truncate(actorPrincipal.trim(), 120) : "admin";
        this.consumerModule = (consumerModule != null && !consumerModule.isBlank()) ? truncate(consumerModule.trim(), 32) : "SCREEN";
        this.consumerTitleId = consumerTitleId;
        this.consumerTargetId = consumerTargetId;
        this.consumerTargetLabel = consumerTargetLabel != null ? truncate(consumerTargetLabel.trim(), 200) : null;
        this.consumerEpisodeNumber = consumerEpisodeNumber;
        this.sourceMode = Objects.requireNonNull(sourceMode, "sourceMode cannot be null.");
        this.targetWorkerId = (targetWorkerId != null && !targetWorkerId.isBlank()) ? truncate(targetWorkerId.trim(), 100) : null;
        this.targetStorageRootId = (targetStorageRootId != null && !targetStorageRootId.isBlank())
                ? truncate(targetStorageRootId.trim().toLowerCase(java.util.Locale.ROOT), 64)
                : "primary-library";
        this.sourceRelativePath = (sourceRelativePath != null && !sourceRelativePath.isBlank())
                ? truncate(sourceRelativePath.trim(), 500)
                : null;
        if (originalFilename == null || originalFilename.isBlank()) {
            throw new IllegalArgumentException("originalFilename cannot be blank.");
        }
        this.originalFilename = truncate(originalFilename.trim(), 255);
        if (declaredSizeBytes <= 0L) {
            throw new IllegalArgumentException("declaredSizeBytes must be > 0.");
        }
        this.declaredSizeBytes = declaredSizeBytes;
        if (uploadedOffsetBytes < 0L || uploadedOffsetBytes > declaredSizeBytes) {
            throw new IllegalArgumentException("uploadedOffsetBytes out of bounds [0.." + declaredSizeBytes + "]: " + uploadedOffsetBytes);
        }
        this.uploadedOffsetBytes = uploadedOffsetBytes;
        this.requestedRenditions = (requestedRenditions != null && !requestedRenditions.isBlank())
                ? truncate(requestedRenditions.trim(), 32)
                : null;
        this.encodingProfile = (encodingProfile != null && !encodingProfile.isBlank())
                ? truncate(encodingProfile.trim(), 40)
                : "efficient-h264-v1";
        this.confirmStagedReplacement = confirmStagedReplacement;
        this.sourceAction = confirmStagedReplacement
                ? MediaSourceAction.REPLACE_DIFFERENT_SOURCE
                : MediaSourceAction.INITIAL_ATTACH;
        this.status = Objects.requireNonNull(status, "status cannot be null.");
        this.verifiedSha256 = verifiedSha256;
        this.probedDurationSeconds = probedDurationSeconds;
        this.probedWidth = probedWidth;
        this.probedHeight = probedHeight;
        this.probedVideoCodec = probedVideoCodec;
        this.mediaAssetId = mediaAssetId;
        this.mediaAssetVersionId = mediaAssetVersionId;
        this.packagingJobId = packagingJobId;
        this.failureCode = failureCode;
        this.failureReason = truncate(failureReason, 1000);
        this.retryEligible = retryEligible;
        this.attemptCount = Math.max(0, attemptCount);
        this.leaseGeneration = 0L;
        this.leaseOwner = leaseOwner;
        this.leaseExpiresAt = leaseExpiresAt;
        this.uploadExpiresAt = uploadExpiresAt;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt cannot be null.");
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
        this.completedAt = completedAt;
        this.persistenceVersion = persistenceVersion;
    }

    public static MediaSourceIntake createWorkerLibraryIntake(
            UUID id,
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            String consumerModule,
            UUID consumerTitleId,
            UUID consumerTargetId,
            String consumerTargetLabel,
            Integer consumerEpisodeNumber,
            String targetWorkerId,
            String targetStorageRootId,
            String sourceRelativePath,
            String originalFilename,
            long declaredSizeBytes,
            String requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement,
            Instant now
    ) {
        if (sourceRelativePath == null || sourceRelativePath.isBlank()) {
            throw new IllegalArgumentException("sourceRelativePath is required for WORKER_LIBRARY intake.");
        }
        return new MediaSourceIntake(
                id, batchId, idempotencyKey, actorPrincipal, consumerModule,
                consumerTitleId, consumerTargetId, consumerTargetLabel, consumerEpisodeNumber,
                MediaSourceIntakeMode.WORKER_LIBRARY, targetWorkerId, targetStorageRootId,
                sourceRelativePath, originalFilename, declaredSizeBytes, declaredSizeBytes,
                requestedRenditions, encodingProfile, confirmStagedReplacement,
                MediaSourceIntakeStatus.REQUEST_ACCEPTED,
                null, null, null, null, null, null, null, null,
                null, null, false, 0, null, null, null,
                now, now, null, null
        );
    }

    public static MediaSourceIntake createRemoteUploadIntake(
            UUID id,
            UUID batchId,
            String idempotencyKey,
            String actorPrincipal,
            String consumerModule,
            UUID consumerTitleId,
            UUID consumerTargetId,
            String consumerTargetLabel,
            Integer consumerEpisodeNumber,
            String targetWorkerId,
            String targetStorageRootId,
            String originalFilename,
            long declaredSizeBytes,
            String requestedRenditions,
            String encodingProfile,
            boolean confirmStagedReplacement,
            Instant uploadExpiresAt,
            Instant now
    ) {
        return new MediaSourceIntake(
                id, batchId, idempotencyKey, actorPrincipal, consumerModule,
                consumerTitleId, consumerTargetId, consumerTargetLabel, consumerEpisodeNumber,
                MediaSourceIntakeMode.REMOTE_UPLOAD, targetWorkerId, targetStorageRootId,
                null, originalFilename, declaredSizeBytes, 0L,
                requestedRenditions, encodingProfile, confirmStagedReplacement,
                MediaSourceIntakeStatus.WAITING_FOR_TRANSFER,
                null, null, null, null, null, null, null, null,
                null, null, false, 0, null, null, uploadExpiresAt,
                now, now, null, null
        );
    }

    public static MediaSourceIntake rehydrate(
            UUID id, UUID batchId, String idempotencyKey, String actorPrincipal, String consumerModule,
            UUID consumerTitleId, UUID consumerTargetId, String consumerTargetLabel, Integer consumerEpisodeNumber,
            MediaSourceIntakeMode sourceMode, String targetWorkerId, String targetStorageRootId,
            String sourceRelativePath, String originalFilename, long declaredSizeBytes, long uploadedOffsetBytes,
            String requestedRenditions, String encodingProfile, boolean confirmStagedReplacement,
            MediaSourceIntakeStatus status, String verifiedSha256, Double probedDurationSeconds,
            Integer probedWidth, Integer probedHeight, String probedVideoCodec,
            UUID mediaAssetId, UUID mediaAssetVersionId, UUID packagingJobId,
            String failureCode, String failureReason, boolean retryEligible, int attemptCount,
            String leaseOwner, Instant leaseExpiresAt, Instant uploadExpiresAt,
            Instant createdAt, Instant updatedAt, Instant completedAt, Long persistenceVersion
    ) {
        return new MediaSourceIntake(
                id, batchId, idempotencyKey, actorPrincipal, consumerModule,
                consumerTitleId, consumerTargetId, consumerTargetLabel, consumerEpisodeNumber,
                sourceMode, targetWorkerId, targetStorageRootId, sourceRelativePath, originalFilename,
                declaredSizeBytes, uploadedOffsetBytes, requestedRenditions, encodingProfile, confirmStagedReplacement,
                status, verifiedSha256, probedDurationSeconds, probedWidth, probedHeight, probedVideoCodec,
                mediaAssetId, mediaAssetVersionId, packagingJobId, failureCode, failureReason, retryEligible,
                attemptCount, leaseOwner, leaseExpiresAt, uploadExpiresAt, createdAt, updatedAt, completedAt, persistenceVersion
        );
    }

    public void markReceivingStarted(Instant now) {
        if (sourceMode != MediaSourceIntakeMode.REMOTE_UPLOAD) {
            throw new IllegalStateException("Only REMOTE_UPLOAD intakes accept tus transfers.");
        }
        if (status == MediaSourceIntakeStatus.CANCELLED || status == MediaSourceIntakeStatus.PACKAGING_JOB_CREATED) {
            throw new IllegalStateException("Cannot transfer to terminal intake [" + id + "] in status " + status);
        }
        if (status == MediaSourceIntakeStatus.WAITING_FOR_TRANSFER
                || status == MediaSourceIntakeStatus.INTAKE_FAILED
                || status == MediaSourceIntakeStatus.RECEIVING_SOURCE) {
            this.status = MediaSourceIntakeStatus.RECEIVING_SOURCE;
            this.failureCode = null;
            this.failureReason = null;
            this.updatedAt = now;
        }
    }

    public void advanceUploadedOffset(long newOffsetBytes, Instant now) {
        if (sourceMode != MediaSourceIntakeMode.REMOTE_UPLOAD) {
            throw new IllegalStateException("Only REMOTE_UPLOAD intakes accept byte offsets.");
        }
        if (status == MediaSourceIntakeStatus.CANCELLED || status.isTransferComplete()) {
            throw new IllegalStateException("Intake [" + id + "] cannot accept bytes in status " + status);
        }
        if (newOffsetBytes < this.uploadedOffsetBytes || newOffsetBytes > this.declaredSizeBytes) {
            throw new IllegalArgumentException(
                    "Invalid upload offset transition " + this.uploadedOffsetBytes + " -> " + newOffsetBytes
                            + " (declared=" + this.declaredSizeBytes + ")"
            );
        }
        this.uploadedOffsetBytes = newOffsetBytes;
        this.failureCode = null;
        this.failureReason = null;
        if (newOffsetBytes == this.declaredSizeBytes) {
            this.status = MediaSourceIntakeStatus.SOURCE_RECEIVED;
        } else {
            this.status = MediaSourceIntakeStatus.RECEIVING_SOURCE;
        }
        this.updatedAt = now;
    }

    public void claimForValidation(String workerId, Duration leaseDuration, Instant now) {
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        boolean claimableFresh = status == MediaSourceIntakeStatus.REQUEST_ACCEPTED
                || status == MediaSourceIntakeStatus.SOURCE_RECEIVED;
        boolean claimableExpired = (status == MediaSourceIntakeStatus.VALIDATING_SOURCE
                || status == MediaSourceIntakeStatus.SOURCE_VERIFIED
                || status == MediaSourceIntakeStatus.READY_FOR_PACKAGING)
                && (leaseExpiresAt == null || !leaseExpiresAt.isAfter(now));
        if (!claimableFresh && !claimableExpired) {
            throw new IllegalStateException("Intake [" + id + "] is not claimable for validation in status " + status);
        }
        if (sourceMode == MediaSourceIntakeMode.REMOTE_UPLOAD && uploadedOffsetBytes != declaredSizeBytes) {
            throw new IllegalStateException("Cannot validate incomplete REMOTE_UPLOAD intake [" + id + "].");
        }
        this.status = MediaSourceIntakeStatus.VALIDATING_SOURCE;
        this.leaseOwner = truncate(workerId.trim(), 100);
        this.leaseGeneration += 1L;
        this.leaseExpiresAt = now.plus(leaseDuration);
        this.attemptCount += 1;
        this.failureCode = null;
        this.failureReason = null;
        this.updatedAt = now;
    }

    public boolean isOwnedBy(String expectedLeaseOwner, long expectedLeaseGeneration) {
        if (expectedLeaseOwner == null || expectedLeaseOwner.isBlank() || expectedLeaseGeneration <= 0L) {
            return false;
        }
        return this.leaseGeneration == expectedLeaseGeneration
                && expectedLeaseOwner.trim().equals(this.leaseOwner);
    }

    public boolean renewValidationLease(
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            Duration leaseDuration,
            Instant now
    ) {
        if (!isOwnedBy(expectedLeaseOwner, expectedLeaseGeneration)) {
            return false;
        }
        if (status == MediaSourceIntakeStatus.CANCELLED || status == MediaSourceIntakeStatus.PACKAGING_JOB_CREATED) {
            return false;
        }
        this.leaseExpiresAt = now.plus(leaseDuration);
        this.updatedAt = now;
        return true;
    }

    public void recordExpectedContentSha256(String sha256Hex, Instant now) {
        if (sha256Hex == null || !sha256Hex.trim().toLowerCase().matches("^[0-9a-f]{64}$")) {
            throw new IllegalArgumentException("expectedContentSha256 must be a 64-char hex SHA-256 digest.");
        }
        String normalized = sha256Hex.trim().toLowerCase();
        if (this.expectedContentSha256 == null) {
            this.expectedContentSha256 = normalized;
            this.updatedAt = now;
        } else if (!this.expectedContentSha256.equalsIgnoreCase(normalized)) {
            throw new IllegalStateException("Authoritative content SHA-256 mismatch for intake [" + id + "].");
        }
    }

    public MediaSourceIntake withSourceAction(MediaSourceAction sourceAction) {
        this.sourceAction = sourceAction != null
                ? sourceAction
                : (this.confirmStagedReplacement
                    ? MediaSourceAction.REPLACE_DIFFERENT_SOURCE
                    : MediaSourceAction.INITIAL_ATTACH);
        return this;
    }

    public MediaSourceIntake withRehydratedLeaseAndContentIdentity(long leaseGeneration, String expectedContentSha256) {
        this.leaseGeneration = Math.max(0L, leaseGeneration);
        this.expectedContentSha256 = (expectedContentSha256 != null && expectedContentSha256.trim().length() == 64)
                ? expectedContentSha256.trim().toLowerCase()
                : null;
        return this;
    }

    public boolean markSourceVerifiedIfOwned(
            String finalizedRelativePath,
            String sha256,
            Double durationSeconds,
            Integer width,
            Integer height,
            String videoCodec,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            Instant now
    ) {
        if (status == MediaSourceIntakeStatus.CANCELLED || !isOwnedBy(expectedLeaseOwner, expectedLeaseGeneration)) {
            return false;
        }
        markSourceVerified(finalizedRelativePath, sha256, durationSeconds, width, height, videoCodec, now);
        return true;
    }

    public boolean markReadyForPackagingIfOwned(
            UUID mediaAssetIdOrNull,
            UUID mediaAssetVersionIdOrNull,
            UUID preallocatedPackagingJobId,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            Duration leaseDuration,
            Instant now
    ) {
        Objects.requireNonNull(preallocatedPackagingJobId, "preallocatedPackagingJobId cannot be null.");
        Objects.requireNonNull(leaseDuration, "leaseDuration cannot be null.");
        if (status == MediaSourceIntakeStatus.CANCELLED
                || status == MediaSourceIntakeStatus.PACKAGING_JOB_CREATED
                || !isOwnedBy(expectedLeaseOwner, expectedLeaseGeneration)) {
            return false;
        }
        if (status != MediaSourceIntakeStatus.SOURCE_VERIFIED
                && status != MediaSourceIntakeStatus.READY_FOR_PACKAGING) {
            throw new IllegalStateException(
                    "Source must be SOURCE_VERIFIED before READY_FOR_PACKAGING (was " + status + ")."
            );
        }
        if (mediaAssetIdOrNull != null) {
            this.mediaAssetId = mediaAssetIdOrNull;
        }
        if (mediaAssetVersionIdOrNull != null) {
            this.mediaAssetVersionId = mediaAssetVersionIdOrNull;
        }
        if (this.packagingJobId == null) {
            this.packagingJobId = preallocatedPackagingJobId;
        }
        this.status = MediaSourceIntakeStatus.READY_FOR_PACKAGING;
        this.leaseExpiresAt = now.plus(leaseDuration);
        this.updatedAt = now;
        return true;
    }

    public boolean markPackagingJobCreatedIfOwned(
            UUID mediaAssetId,
            UUID mediaAssetVersionId,
            UUID packagingJobId,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            Instant now
    ) {
        if (status == MediaSourceIntakeStatus.CANCELLED || !isOwnedBy(expectedLeaseOwner, expectedLeaseGeneration)) {
            return false;
        }
        markPackagingJobCreated(mediaAssetId, mediaAssetVersionId, packagingJobId, now);
        return true;
    }

    public boolean markSourceRelocatedOrBoundIfOwned(
            UUID mediaAssetId,
            UUID mediaAssetVersionId,
            UUID optionalPackagingJobId,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            Instant now
    ) {
        if (status == MediaSourceIntakeStatus.CANCELLED || !isOwnedBy(expectedLeaseOwner, expectedLeaseGeneration)) {
            return false;
        }
        if (status != MediaSourceIntakeStatus.SOURCE_VERIFIED
                && status != MediaSourceIntakeStatus.READY_FOR_PACKAGING) {
            throw new IllegalStateException(
                    "Source must pass verification before completing relocation binding (was " + status + ")."
            );
        }
        this.mediaAssetId = Objects.requireNonNull(mediaAssetId, "mediaAssetId cannot be null.");
        this.mediaAssetVersionId = mediaAssetVersionId;
        this.packagingJobId = optionalPackagingJobId;
        this.status = MediaSourceIntakeStatus.PACKAGING_JOB_CREATED;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.failureCode = null;
        this.failureReason = null;
        this.retryEligible = false;
        this.completedAt = now;
        this.updatedAt = now;
        return true;
    }

    public void requeueForRelocationRecovery(Instant now) {
        if (status != MediaSourceIntakeStatus.INTAKE_FAILED) {
            throw new IllegalStateException("Chỉ có thể khôi phục chuyển nguồn từ phiên ở trạng thái Lỗi (INTAKE_FAILED).");
        }
        if (sourceRelativePath == null || sourceRelativePath.isBlank()
                || verifiedSha256 == null || verifiedSha256.length() != 64) {
            throw new IllegalStateException("Phiên tiếp nhận chưa có tệp nguồn đã xác minh SHA-256 trên máy xử lý.");
        }
        this.sourceAction = MediaSourceAction.RELOCATE_SAME_SOURCE;
        this.failureCode = null;
        this.failureReason = null;
        this.retryEligible = false;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.packagingJobId = null;
        this.status = sourceMode == MediaSourceIntakeMode.REMOTE_UPLOAD
                ? MediaSourceIntakeStatus.SOURCE_RECEIVED
                : MediaSourceIntakeStatus.REQUEST_ACCEPTED;
        this.updatedAt = now;
    }

    public boolean markFailedIfOwned(
            String failureCode,
            String failureReason,
            boolean retryEligible,
            String expectedLeaseOwner,
            long expectedLeaseGeneration,
            Instant now
    ) {
        if (status == MediaSourceIntakeStatus.CANCELLED
                || status == MediaSourceIntakeStatus.PACKAGING_JOB_CREATED
                || !isOwnedBy(expectedLeaseOwner, expectedLeaseGeneration)) {
            return false;
        }
        markFailed(failureCode, failureReason, retryEligible, now);
        return true;
    }

    public void markSourceVerified(
            String finalizedRelativePath,
            String sha256,
            Double durationSeconds,
            Integer width,
            Integer height,
            String videoCodec,
            Instant now
    ) {
        if (status != MediaSourceIntakeStatus.VALIDATING_SOURCE) {
            throw new IllegalStateException("Cannot mark SOURCE_VERIFIED from status " + status);
        }
        if (sourceMode == MediaSourceIntakeMode.REMOTE_UPLOAD) {
            if (this.expectedContentSha256 == null || this.expectedContentSha256.length() != 64) {
                throw new IllegalStateException("MISSING_CONTENT_IDENTITY: Remote upload intake [" + id + "] lacks authoritative expectedContentSha256.");
            }
            if (sha256 == null || !this.expectedContentSha256.equalsIgnoreCase(sha256.trim())) {
                throw new IllegalStateException("CONTENT_IDENTITY_MISMATCH: Verified SHA-256 does not match authoritative expectedContentSha256 for intake [" + id + "].");
            }
        }
        if (finalizedRelativePath != null && !finalizedRelativePath.isBlank()) {
            this.sourceRelativePath = truncate(finalizedRelativePath.trim(), 500);
        }
        if (sha256 == null || sha256.length() != 64) {
            throw new IllegalArgumentException("Valid 64-char SHA-256 hash is required for SOURCE_VERIFIED.");
        }
        this.verifiedSha256 = sha256.toLowerCase();
        this.probedDurationSeconds = durationSeconds;
        this.probedWidth = width;
        this.probedHeight = height;
        this.probedVideoCodec = videoCodec != null ? truncate(videoCodec.trim(), 32) : null;
        this.status = MediaSourceIntakeStatus.SOURCE_VERIFIED;
        this.updatedAt = now;
    }

    public void markReadyForPackaging(UUID mediaAssetId, UUID mediaAssetVersionId, Instant now) {
        if (status != MediaSourceIntakeStatus.SOURCE_VERIFIED) {
            throw new IllegalStateException("Source must be SOURCE_VERIFIED before READY_FOR_PACKAGING (was " + status + ").");
        }
        this.mediaAssetId = Objects.requireNonNull(mediaAssetId, "mediaAssetId cannot be null.");
        this.mediaAssetVersionId = mediaAssetVersionId;
        this.status = MediaSourceIntakeStatus.READY_FOR_PACKAGING;
        this.updatedAt = now;
    }

    public void markPackagingJobCreated(UUID mediaAssetId, UUID mediaAssetVersionId, UUID packagingJobId, Instant now) {
        if (status != MediaSourceIntakeStatus.SOURCE_VERIFIED
                && status != MediaSourceIntakeStatus.READY_FOR_PACKAGING) {
            throw new IllegalStateException(
                    "Source must pass verification before PACKAGING_JOB_CREATED (was " + status + ")."
            );
        }
        this.mediaAssetId = Objects.requireNonNull(mediaAssetId, "mediaAssetId cannot be null.");
        this.mediaAssetVersionId = mediaAssetVersionId;
        this.packagingJobId = Objects.requireNonNull(packagingJobId, "packagingJobId cannot be null.");
        this.status = MediaSourceIntakeStatus.PACKAGING_JOB_CREATED;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.failureCode = null;
        this.failureReason = null;
        this.retryEligible = false;
        this.completedAt = now;
        this.updatedAt = now;
    }

    public void markFailed(String failureCode, String failureReason, boolean retryEligible, Instant now) {
        if (status == MediaSourceIntakeStatus.PACKAGING_JOB_CREATED || status == MediaSourceIntakeStatus.CANCELLED) {
            return;
        }
        this.status = MediaSourceIntakeStatus.INTAKE_FAILED;
        this.failureCode = failureCode != null ? truncate(failureCode.trim(), 64) : "INTAKE_FAILED";
        this.failureReason = truncate(failureReason, 1000);
        this.retryEligible = retryEligible;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.updatedAt = now;
    }

    public void requeueForRetry(Instant now) {
        if (status != MediaSourceIntakeStatus.INTAKE_FAILED || !retryEligible) {
            throw new IllegalStateException("Intake [" + id + "] is not eligible for retry.");
        }
        this.failureCode = null;
        this.failureReason = null;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.packagingJobId = null;
        if (sourceMode == MediaSourceIntakeMode.REMOTE_UPLOAD && uploadedOffsetBytes < declaredSizeBytes) {
            this.status = MediaSourceIntakeStatus.WAITING_FOR_TRANSFER;
        } else if (sourceMode == MediaSourceIntakeMode.REMOTE_UPLOAD) {
            this.status = MediaSourceIntakeStatus.SOURCE_RECEIVED;
        } else {
            this.status = MediaSourceIntakeStatus.REQUEST_ACCEPTED;
        }
        this.updatedAt = now;
    }

    public void cancel(String reason, Instant now) {
        if (status == MediaSourceIntakeStatus.PACKAGING_JOB_CREATED || status == MediaSourceIntakeStatus.CANCELLED) {
            return;
        }
        this.status = MediaSourceIntakeStatus.CANCELLED;
        this.failureCode = "CANCELLED";
        this.failureReason = truncate(reason, 1000);
        this.retryEligible = false;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.completedAt = now;
        this.updatedAt = now;
    }

    /**
     * Archives/dismisses an obsolete terminal {@code INTAKE_FAILED} record without touching
     * physical media files, MediaAssets, versions, HLS packages, or packaging jobs.
     */
    public void archiveFailed(String reason, Instant now) {
        if (status == MediaSourceIntakeStatus.CANCELLED
                && ("ARCHIVED_BY_ADMIN".equals(failureCode) || "RESOLVED_BY_NEWER_INTAKE".equals(failureCode))) {
            return;
        }
        if (status != MediaSourceIntakeStatus.INTAKE_FAILED) {
            throw new IllegalStateException("Chỉ có thể lưu trữ phiên tiếp nhận đang ở trạng thái Lỗi nguồn.");
        }
        this.status = MediaSourceIntakeStatus.CANCELLED;
        this.failureCode = "ARCHIVED_BY_ADMIN";
        this.failureReason = truncate(
                reason != null && !reason.isBlank() ? reason : "Đã lưu trữ bởi quản trị viên.",
                1000
        );
        this.retryEligible = false;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.completedAt = now;
        this.updatedAt = now;
    }

    /**
     * Atomically marks a historical {@code INTAKE_FAILED} row as superseded by a newer
     * verified &amp; completed intake for the exact same consumer target.
     */
    public void markSupersededByNewerIntake(UUID supersedingIntakeId, Instant now) {
        Objects.requireNonNull(supersedingIntakeId, "supersedingIntakeId cannot be null.");
        if (status == MediaSourceIntakeStatus.CANCELLED && "RESOLVED_BY_NEWER_INTAKE".equals(failureCode)) {
            return;
        }
        if (status != MediaSourceIntakeStatus.INTAKE_FAILED) {
            return;
        }
        this.status = MediaSourceIntakeStatus.CANCELLED;
        this.failureCode = "RESOLVED_BY_NEWER_INTAKE";
        this.failureReason = truncate("Đã giải quyết bởi phiên tiếp nhận mới hơn (" + supersedingIntakeId + ")", 1000);
        this.retryEligible = false;
        this.leaseOwner = null;
        this.leaseExpiresAt = null;
        this.completedAt = now;
        this.updatedAt = now;
    }

    private static String truncate(String raw, int max) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        return trimmed.length() > max ? trimmed.substring(0, max) : trimmed;
    }

    public UUID getId() { return id; }
    public UUID getBatchId() { return batchId; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public String getActorPrincipal() { return actorPrincipal; }
    public String getConsumerModule() { return consumerModule; }
    public UUID getConsumerTitleId() { return consumerTitleId; }
    public UUID getConsumerTargetId() { return consumerTargetId; }
    public String getConsumerTargetLabel() { return consumerTargetLabel; }
    public Integer getConsumerEpisodeNumber() { return consumerEpisodeNumber; }
    public MediaSourceIntakeMode getSourceMode() { return sourceMode; }
    public String getTargetWorkerId() { return targetWorkerId; }
    public String getTargetStorageRootId() { return targetStorageRootId; }
    public String getSourceRelativePath() { return sourceRelativePath; }
    public String getOriginalFilename() { return originalFilename; }
    public long getDeclaredSizeBytes() { return declaredSizeBytes; }
    public long getUploadedOffsetBytes() { return uploadedOffsetBytes; }
    public String getRequestedRenditions() { return requestedRenditions; }
    public String getEncodingProfile() { return encodingProfile; }
    public boolean isConfirmStagedReplacement() { return confirmStagedReplacement; }
    public MediaSourceAction getSourceAction() { return sourceAction != null ? sourceAction : MediaSourceAction.INITIAL_ATTACH; }
    public MediaSourceIntakeStatus getStatus() { return status; }
    public String getExpectedContentSha256() { return expectedContentSha256; }
    public String getVerifiedSha256() { return verifiedSha256; }
    public Double getProbedDurationSeconds() { return probedDurationSeconds; }
    public Integer getProbedWidth() { return probedWidth; }
    public Integer getProbedHeight() { return probedHeight; }
    public String getProbedVideoCodec() { return probedVideoCodec; }
    public UUID getMediaAssetId() { return mediaAssetId; }
    public UUID getMediaAssetVersionId() { return mediaAssetVersionId; }
    public UUID getPackagingJobId() { return packagingJobId; }
    public String getFailureCode() { return failureCode; }
    public String getFailureReason() { return failureReason; }
    public boolean isRetryEligible() { return retryEligible; }
    public int getAttemptCount() { return attemptCount; }
    public long getLeaseGeneration() { return leaseGeneration; }
    public String getLeaseOwner() { return leaseOwner; }
    public Instant getLeaseExpiresAt() { return leaseExpiresAt; }
    public Instant getUploadExpiresAt() { return uploadExpiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getCompletedAt() { return completedAt; }
    public Long getPersistenceVersion() { return persistenceVersion; }
}
