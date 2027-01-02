package com.universe.media.contracts.interfaces;

import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingProgressDTO;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Minimal Media-owned application contract required by future Admin UI (MS08-VIDEO-OPTIMIZATION05)
 * for incremental HLS rendition management, explicit delivery recovery, and safe rollback.
 *
 * <p>Never exposes arbitrary FFmpeg arguments. All mutating requests are feature-gated by
 * {@code media.hls.incremental-renditions.enabled} (default {@code false}) and validate all
 * identifiers strictly.
 */
public interface MediaHlsIncrementalRenditionContract {

    enum IncrementalRequestOutcome {
        ENQUEUED,
        REUSED_ACTIVE_JOB,
        REPLAYED_BY_IDEMPOTENCY_KEY,
        ALREADY_SATISFIED,
        RECOVERY_REQUIRED
    }

    record TierReuseEligibilityDTO(
            String qualityTier,
            UUID renditionId,
            String dbStatus,
            boolean reusableCandidate,
            Long recordedBytes,
            Integer segmentCount,
            String actualCodecString,
            String actualH264Level,
            String detail
    ) {
    }

    record ActivePackagingJobDTO(
            UUID jobId,
            String jobIntent,
            String status,
            List<String> requestedRenditions,
            String encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            String effectiveX264Preset,
            int attemptCount,
            int maxAttempts,
            boolean cancellable,
            PackagingProgressDTO progress,
            Instant createdAt,
            Instant updatedAt,
            String lastError,
            Instant heartbeatAt
    ) {
        public ActivePackagingJobDTO(
                UUID jobId,
                String jobIntent,
                String status,
                List<String> requestedRenditions,
                String encodingProfile,
                Integer effectiveSegmentDurationSeconds,
                String effectiveX264Preset,
                int attemptCount,
                int maxAttempts,
                boolean cancellable,
                PackagingProgressDTO progress,
                Instant createdAt,
                Instant updatedAt
        ) {
            this(
                    jobId, jobIntent, status, requestedRenditions, encodingProfile,
                    effectiveSegmentDurationSeconds, effectiveX264Preset,
                    attemptCount, maxAttempts, cancellable, progress,
                    createdAt, updatedAt, null, null
            );
        }
    }

    record RollbackCandidateDTO(
            UUID packageId,
            List<String> renditions,
            String encodingProfile,
            int segmentDurationSeconds,
            Instant readyAt,
            Instant createdAt,
            int retainedRenditionRefCount
    ) {
    }

    record RecordedStorageSummaryDTO(
            String metadataBasis,
            boolean liveR2BillingVerified,
            long verifiedUniqueRenditionBytes,
            long logicalPackageReferencedBytes,
            long deduplicatedSavedBytes,
            long rollbackOnlyUniqueRenditionBytes,
            long stagingKnownRenditionBytes,
            long stagingUnknownSizeRenditionCount,
            long missingUnverifiedRenditionBytes,
            long missingUnverifiedRenditionCount,
            long pendingPurgeRenditionBytes,
            long purgedHistoricalRenditionBytes,
            long exclusiveLegacyVideoPackageBytes,
            long sharedRefVideoPackageManifestBytes,
            long legacyCombinedVideoPackageBytes,
            long audioOwnedPackageBytes,
            long totalUniqueRecordedNonPurgedBytes,
            boolean containsUnknownStagingBytes,
            long verifiedRenditionCount,
            long activePackageRefCount,
            long rollbackRefCount,
            long inProgressRefCount
    ) {
    }

    record RenditionAvailabilityDetailDTO(
            UUID renditionId,
            String qualityTier,
            String dbStatus,
            String physicalState,
            List<String> missingRelativePaths,
            String detail
    ) {
    }

    record DeliveryRecoveryAssessmentDTO(
            String historicalMetadataState,
            UUID activeVideoPackageId,
            String physicalAvailabilityState,
            String decision,
            boolean safeForZeroCopyReuse,
            boolean eligibleForExplicitDeliveryRebuild,
            boolean sourceReplacementRequired,
            List<RenditionAvailabilityDetailDTO> renditionDetails,
            int remoteListRequestCount,
            int remoteGetRequestCount,
            String reasonCode,
            String explanation
    ) {
    }

    record IncrementalRenditionStatusDTO(
            UUID videoAssetId,
            UUID sourceVersionId,
            Integer sourceVersionNumber,
            boolean sourceIdentityVerified,
            String sourceContentSha256,
            boolean incrementalFeatureEnabled,
            UUID activeVideoPackageId,
            Long activeVideoPackageVersion,
            String activeStorageLayout,
            String encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            String effectiveX264Preset,
            List<String> currentAvailableTiers,
            List<String> missingStandardTiers,
            List<TierReuseEligibilityDTO> tierEligibilities,
            ActivePackagingJobDTO activeJob,
            Map<String, Long> estimatedAdditionalBytesByMissingTier,
            String additionalStorageEstimateBasis,
            RecordedStorageSummaryDTO recordedStorageReport,
            DeliveryRecoveryAssessmentDTO recoveryAssessment,
            List<RollbackCandidateDTO> rollbackCandidates,
            String controlledConflictOrRecoveryReason
    ) {
    }

    record InitialImmutablePublicationRequest(
            UUID videoAssetId,
            List<String> selectedRenditions,
            String requestedEncodingProfileOrNull,
            String idempotencyKey,
            UUID preallocatedPackagingJobId
    ) {
        public InitialImmutablePublicationRequest(
                UUID videoAssetId,
                List<String> selectedRenditions,
                String requestedEncodingProfileOrNull,
                String idempotencyKey
        ) {
            this(videoAssetId, selectedRenditions, requestedEncodingProfileOrNull, idempotencyKey, null);
        }
    }

    record AddMissingRenditionsRequest(
            UUID videoAssetId,
            UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersionOrNull,
            List<String> requestedAdditions,
            String idempotencyKey
    ) {
    }

    record ExplicitDeliveryRecoveryRequest(
            UUID videoAssetId,
            UUID expectedSourceVersionId,
            List<String> targetRenditions,
            String requestedEncodingProfileOrNull,
            String idempotencyKey
    ) {
    }

    record ProtectedRollbackRequest(
            UUID videoAssetId,
            UUID targetRollbackPackageId,
            UUID expectedCurrentActivePackageId
    ) {
    }

    record IncrementalJobRequestResultDTO(
            IncrementalRequestOutcome outcome,
            UUID jobId,
            String jobIntent,
            String jobStatus,
            UUID videoAssetId,
            int sourceVersionNumber,
            List<String> targetRenditions,
            List<String> encodeOnlyTiers,
            List<String> reuseTiers,
            String detail
    ) {
    }

    record ProtectedRollbackResultDTO(
            UUID videoAssetId,
            UUID restoredActivePackageId,
            UUID supersededPreviousPackageId,
            int restoredAudioBindingCount,
            int remoteVerificationListRequests,
            int remoteVerificationGetRequests
    ) {
    }

    IncrementalRenditionStatusDTO getIncrementalRenditionStatus(UUID videoAssetId, boolean verifyRemoteObjects);

    IncrementalJobRequestResultDTO requestInitialImmutablePublication(InitialImmutablePublicationRequest request);

    IncrementalJobRequestResultDTO requestAddMissingRenditions(AddMissingRenditionsRequest request);

    IncrementalJobRequestResultDTO requestExplicitDeliveryRecovery(ExplicitDeliveryRecoveryRequest request);

    ProtectedRollbackResultDTO executeProtectedRollback(ProtectedRollbackRequest request);

    boolean cancelActiveIncrementalJob(UUID videoAssetId, UUID jobId, String reason);
}
