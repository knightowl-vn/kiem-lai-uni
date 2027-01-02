package com.universe.screen.application.ports;

import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingProgressView;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Screen-owned outbound port bridging Screen Admin workflows to Media's incremental HLS
 * rendition publication, availability verification, storage accounting, explicit delivery recovery,
 * active job cancellation, and protected rollback contract without leaking Media internals.
 */
public interface ScreenIncrementalHlsPort {

    boolean isIncrementalRenditionsEnabled();

    IncrementalStatusView getIncrementalRenditionStatus(UUID videoAssetId, boolean verifyRemoteObjects);

    IncrementalJobRequestOutcomeView requestInitialImmutablePublication(
            UUID videoAssetId,
            List<String> selectedRenditions,
            String requestedEncodingProfileOrNull,
            String idempotencyKey
    );

    default IncrementalJobRequestOutcomeView requestInitialImmutablePublication(
            UUID videoAssetId,
            List<String> selectedRenditions,
            String requestedEncodingProfileOrNull,
            String idempotencyKey,
            UUID preallocatedPackagingJobId
    ) {
        return requestInitialImmutablePublication(
                videoAssetId, selectedRenditions, requestedEncodingProfileOrNull, idempotencyKey
        );
    }

    IncrementalJobRequestOutcomeView requestAddMissingRenditions(
            UUID videoAssetId,
            UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersionOrNull,
            List<String> requestedAdditions,
            String idempotencyKey
    );

    IncrementalJobRequestOutcomeView requestExplicitDeliveryRecovery(
            UUID videoAssetId,
            UUID expectedSourceVersionId,
            List<String> targetRenditions,
            String requestedEncodingProfileOrNull,
            String idempotencyKey
    );

    ProtectedRollbackOutcomeView executeProtectedRollback(
            UUID videoAssetId,
            UUID targetRollbackPackageId,
            UUID expectedCurrentActivePackageId
    );

    boolean cancelActiveIncrementalJob(UUID videoAssetId, UUID jobId, String reason);

    record TierReuseEligibilityView(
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

    record ActiveIncrementalJobView(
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
            PackagingProgressView progress,
            Instant createdAt,
            Instant updatedAt,
            String lastError,
            Instant heartbeatAt
    ) {
        public ActiveIncrementalJobView(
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
                PackagingProgressView progress,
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

    record RollbackCandidateView(
            UUID packageId,
            List<String> renditions,
            String encodingProfile,
            int segmentDurationSeconds,
            Instant readyAt,
            Instant createdAt,
            int retainedRenditionRefCount
    ) {
    }

    record RenditionAvailabilityView(
            UUID renditionId,
            String qualityTier,
            String dbStatus,
            String physicalState,
            int missingObjectCount,
            String detail
    ) {
    }

    record DeliveryRecoveryAssessmentView(
            String historicalMetadataState,
            UUID activeVideoPackageId,
            String physicalAvailabilityState,
            String decision,
            boolean safeForZeroCopyReuse,
            boolean eligibleForExplicitDeliveryRebuild,
            boolean sourceReplacementRequired,
            List<RenditionAvailabilityView> renditionDetails,
            int remoteListRequestCount,
            int remoteGetRequestCount,
            String reasonCode,
            String explanation
    ) {
    }

    record RecordedStorageSummaryView(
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

    record IncrementalStatusView(
            UUID videoAssetId,
            UUID sourceVersionId,
            Integer sourceVersionNumber,
            boolean sourceIdentityVerified,
            boolean incrementalFeatureEnabled,
            UUID activeVideoPackageId,
            Long activeVideoPackageVersion,
            String activeStorageLayout,
            String encodingProfile,
            Integer effectiveSegmentDurationSeconds,
            String effectiveX264Preset,
            List<String> currentAvailableTiers,
            List<String> missingStandardTiers,
            List<TierReuseEligibilityView> tierEligibilities,
            ActiveIncrementalJobView activeJob,
            Map<String, Long> estimatedAdditionalBytesByMissingTier,
            String additionalStorageEstimateBasis,
            RecordedStorageSummaryView recordedStorageReport,
            DeliveryRecoveryAssessmentView recoveryAssessment,
            List<RollbackCandidateView> rollbackCandidates,
            String controlledConflictOrRecoveryReason
    ) {
    }

    record IncrementalJobRequestOutcomeView(
            String outcome,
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

    record ProtectedRollbackOutcomeView(
            UUID videoAssetId,
            UUID restoredActivePackageId,
            UUID supersededPreviousPackageId,
            int restoredAudioBindingCount,
            int remoteVerificationListRequests,
            int remoteVerificationGetRequests
    ) {
    }
}
