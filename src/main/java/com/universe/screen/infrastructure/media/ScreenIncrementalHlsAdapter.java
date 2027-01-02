package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.exceptions.HybridHlsPackagingDisabledException;
import com.universe.media.contracts.exceptions.InvalidHlsRenditionSelectionException;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingProgressDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.ActivePackagingJobDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.AddMissingRenditionsRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.DeliveryRecoveryAssessmentDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.ExplicitDeliveryRecoveryRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalJobRequestResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRenditionStatusDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.InitialImmutablePublicationRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.ProtectedRollbackRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.ProtectedRollbackResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.RecordedStorageSummaryDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.RenditionAvailabilityDetailDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.RollbackCandidateDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.TierReuseEligibilityDTO;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsConflictException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsDisabledException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingProgressView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingTierProgressView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort;
import com.universe.shared.exceptions.BaseApplicationException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Component
public class ScreenIncrementalHlsAdapter implements ScreenIncrementalHlsPort {

    private final MediaHlsIncrementalRenditionContract incrementalContract;
    private final boolean incrementalRenditionsEnabled;

    @org.springframework.beans.factory.annotation.Autowired
    public ScreenIncrementalHlsAdapter(
            MediaHlsIncrementalRenditionContract incrementalContract,
            @Value("${media.hls.incremental-renditions.enabled:true}") boolean incrementalRenditionsEnabled
    ) {
        this.incrementalContract = Objects.requireNonNull(
                incrementalContract, "MediaHlsIncrementalRenditionContract cannot be null."
        );
        this.incrementalRenditionsEnabled = incrementalRenditionsEnabled;
    }

    public ScreenIncrementalHlsAdapter(MediaHlsIncrementalRenditionContract incrementalContract) {
        this(incrementalContract, true);
    }

    @Override
    public boolean isIncrementalRenditionsEnabled() {
        return incrementalRenditionsEnabled;
    }

    @Override
    public IncrementalStatusView getIncrementalRenditionStatus(UUID videoAssetId, boolean verifyRemoteObjects) {
        try {
            IncrementalRenditionStatusDTO dto =
                    incrementalContract.getIncrementalRenditionStatus(videoAssetId, verifyRemoteObjects);
            return mapStatus(dto);
        } catch (RuntimeException ex) {
            throw translateException(ex, videoAssetId);
        }
    }

    @Override
    public IncrementalJobRequestOutcomeView requestInitialImmutablePublication(
            UUID videoAssetId,
            List<String> selectedRenditions,
            String requestedEncodingProfileOrNull,
            String idempotencyKey
    ) {
        return requestInitialImmutablePublication(
                videoAssetId, selectedRenditions, requestedEncodingProfileOrNull, idempotencyKey, null
        );
    }

    @Override
    public IncrementalJobRequestOutcomeView requestInitialImmutablePublication(
            UUID videoAssetId,
            List<String> selectedRenditions,
            String requestedEncodingProfileOrNull,
            String idempotencyKey,
            UUID preallocatedPackagingJobId
    ) {
        try {
            IncrementalJobRequestResultDTO res = incrementalContract.requestInitialImmutablePublication(
                    new InitialImmutablePublicationRequest(
                            videoAssetId,
                            selectedRenditions,
                            requestedEncodingProfileOrNull,
                            idempotencyKey,
                            preallocatedPackagingJobId
                    )
            );
            return mapOutcome(res);
        } catch (RuntimeException ex) {
            throw translateException(ex, videoAssetId);
        }
    }

    @Override
    public IncrementalJobRequestOutcomeView requestAddMissingRenditions(
            UUID videoAssetId,
            UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersionOrNull,
            List<String> requestedAdditions,
            String idempotencyKey
    ) {
        try {
            IncrementalJobRequestResultDTO res = incrementalContract.requestAddMissingRenditions(
                    new AddMissingRenditionsRequest(
                            videoAssetId,
                            expectedActiveVideoPackageId,
                            expectedActiveVideoPackageVersionOrNull,
                            requestedAdditions,
                            idempotencyKey
                    )
            );
            return mapOutcome(res);
        } catch (RuntimeException ex) {
            throw translateException(ex, videoAssetId);
        }
    }

    @Override
    public IncrementalJobRequestOutcomeView requestExplicitDeliveryRecovery(
            UUID videoAssetId,
            UUID expectedSourceVersionId,
            List<String> targetRenditions,
            String requestedEncodingProfileOrNull,
            String idempotencyKey
    ) {
        try {
            IncrementalJobRequestResultDTO res = incrementalContract.requestExplicitDeliveryRecovery(
                    new ExplicitDeliveryRecoveryRequest(
                            videoAssetId,
                            expectedSourceVersionId,
                            targetRenditions,
                            requestedEncodingProfileOrNull,
                            idempotencyKey
                    )
            );
            return mapOutcome(res);
        } catch (RuntimeException ex) {
            throw translateException(ex, videoAssetId);
        }
    }

    @Override
    public ProtectedRollbackOutcomeView executeProtectedRollback(
            UUID videoAssetId,
            UUID targetRollbackPackageId,
            UUID expectedCurrentActivePackageId
    ) {
        try {
            ProtectedRollbackResultDTO res = incrementalContract.executeProtectedRollback(
                    new ProtectedRollbackRequest(
                            videoAssetId,
                            targetRollbackPackageId,
                            expectedCurrentActivePackageId
                    )
            );
            return new ProtectedRollbackOutcomeView(
                    res.videoAssetId(),
                    res.restoredActivePackageId(),
                    res.supersededPreviousPackageId(),
                    res.restoredAudioBindingCount(),
                    res.remoteVerificationListRequests(),
                    res.remoteVerificationGetRequests()
            );
        } catch (RuntimeException ex) {
            throw translateException(ex, videoAssetId);
        }
    }

    @Override
    public boolean cancelActiveIncrementalJob(UUID videoAssetId, UUID jobId, String reason) {
        try {
            return incrementalContract.cancelActiveIncrementalJob(videoAssetId, jobId, reason);
        } catch (RuntimeException ex) {
            throw translateException(ex, videoAssetId);
        }
    }

    private RuntimeException translateException(RuntimeException ex, UUID videoAssetId) {
        if (ex instanceof HybridHlsPackagingDisabledException) {
            return new ScreenIncrementalHlsDisabledException(ex.getMessage(), ex);
        }
        if (ex instanceof InvalidHlsRenditionSelectionException invalidEx) {
            return new ScreenInvalidHlsRenditionSelectionException(
                    invalidEx.getMessage(),
                    invalidEx.getRequestedRenditions(),
                    invalidEx.getSupportedRenditions(),
                    invalidEx
            );
        }
        if (ex instanceof MediaPackagingModeConflictException) {
            return new ScreenIncrementalHlsConflictException("ACTIVE_JOB_CONFLICT", ex.getMessage(), ex);
        }
        if (ex instanceof BaseApplicationException appEx) {
            String code = appEx.getErrorCode() != null ? appEx.getErrorCode().trim().toUpperCase(Locale.ROOT) : "";
            if (code.contains("NOT_FOUND")) {
                return new ScreenMediaAssetNotFoundException(videoAssetId);
            }
        }
        if (ex instanceof IllegalStateException) {
            String msg = ex.getMessage() != null ? ex.getMessage() : "Thao tác xung đột với trạng thái gói HLS hiện tại.";
            String lower = msg.toLowerCase(Locale.ROOT);
            String code = "INCREMENTAL_HLS_CONFLICT";
            if (lower.contains("idempotency")) {
                code = "IDEMPOTENCY_CONFLICT";
            } else if (lower.contains("missing") || lower.contains("unavailable") || lower.contains("receipt")) {
                code = "REMOTE_OBJECTS_MISSING";
            } else if (lower.contains("active") && lower.contains("job")) {
                code = "ACTIVE_JOB_CONFLICT";
            } else if (lower.contains("stale") || lower.contains("version") || lower.contains("expected") || lower.contains("concurrent")) {
                code = "STALE_PACKAGE_VERSION";
            }
            return new ScreenIncrementalHlsConflictException(code, msg, ex);
        }
        return ex;
    }

    private static IncrementalJobRequestOutcomeView mapOutcome(IncrementalJobRequestResultDTO res) {
        return new IncrementalJobRequestOutcomeView(
                res.outcome() != null ? res.outcome().name() : null,
                res.jobId(),
                res.jobIntent(),
                res.jobStatus(),
                res.videoAssetId(),
                res.sourceVersionNumber(),
                res.targetRenditions() != null ? List.copyOf(res.targetRenditions()) : List.of(),
                res.encodeOnlyTiers() != null ? List.copyOf(res.encodeOnlyTiers()) : List.of(),
                res.reuseTiers() != null ? List.copyOf(res.reuseTiers()) : List.of(),
                res.detail()
        );
    }

    private static IncrementalStatusView mapStatus(IncrementalRenditionStatusDTO dto) {
        List<TierReuseEligibilityView> tierViews = dto.tierEligibilities() != null
                ? dto.tierEligibilities().stream().map(ScreenIncrementalHlsAdapter::mapTierEligibility).toList()
                : List.of();
        List<RollbackCandidateView> rollbackViews = dto.rollbackCandidates() != null
                ? dto.rollbackCandidates().stream().map(ScreenIncrementalHlsAdapter::mapRollbackCandidate).toList()
                : List.of();

        return new IncrementalStatusView(
                dto.videoAssetId(),
                dto.sourceVersionId(),
                dto.sourceVersionNumber(),
                dto.sourceIdentityVerified(),
                dto.incrementalFeatureEnabled(),
                dto.activeVideoPackageId(),
                dto.activeVideoPackageVersion(),
                dto.activeStorageLayout(),
                dto.encodingProfile(),
                dto.effectiveSegmentDurationSeconds(),
                dto.effectiveX264Preset(),
                dto.currentAvailableTiers() != null ? List.copyOf(dto.currentAvailableTiers()) : List.of(),
                dto.missingStandardTiers() != null ? List.copyOf(dto.missingStandardTiers()) : List.of(),
                tierViews,
                mapActiveJob(dto.activeJob()),
                dto.estimatedAdditionalBytesByMissingTier() != null
                        ? Map.copyOf(dto.estimatedAdditionalBytesByMissingTier())
                        : Map.of(),
                dto.additionalStorageEstimateBasis(),
                mapStorageReport(dto.recordedStorageReport()),
                mapRecoveryAssessment(dto.recoveryAssessment()),
                rollbackViews,
                dto.controlledConflictOrRecoveryReason()
        );
    }

    private static TierReuseEligibilityView mapTierEligibility(TierReuseEligibilityDTO t) {
        return new TierReuseEligibilityView(
                t.qualityTier(),
                t.renditionId(),
                t.dbStatus(),
                t.reusableCandidate(),
                t.recordedBytes(),
                t.segmentCount(),
                t.actualCodecString(),
                t.actualH264Level(),
                t.detail()
        );
    }

    private static ActiveIncrementalJobView mapActiveJob(ActivePackagingJobDTO j) {
        if (j == null) {
            return null;
        }
        return new ActiveIncrementalJobView(
                j.jobId(),
                j.jobIntent(),
                j.status(),
                j.requestedRenditions() != null ? List.copyOf(j.requestedRenditions()) : List.of(),
                j.encodingProfile(),
                j.effectiveSegmentDurationSeconds(),
                j.effectiveX264Preset(),
                j.attemptCount(),
                j.maxAttempts(),
                j.cancellable(),
                mapProgress(j.progress()),
                j.createdAt(),
                j.updatedAt(),
                j.lastError(),
                j.heartbeatAt()
        );
    }

    private static PackagingProgressView mapProgress(PackagingProgressDTO dto) {
        if (dto == null) {
            return null;
        }
        List<PackagingTierProgressView> tiers = dto.tiers() != null
                ? dto.tiers().stream()
                        .map(t -> new PackagingTierProgressView(
                                t.id(),
                                t.completedSegments(),
                                t.uploadedSegments(),
                                t.state()
                        ))
                        .toList()
                : List.of();
        return new PackagingProgressView(
                dto.phase(),
                dto.overallPercent(),
                dto.encodePercent(),
                dto.encodedSeconds(),
                dto.totalDurationSeconds(),
                dto.encodeSpeed(),
                dto.encodeFps(),
                dto.etaSeconds(),
                dto.requestedRenditions() != null ? List.copyOf(dto.requestedRenditions()) : List.of(),
                tiers,
                dto.uploadedFiles(),
                dto.uploadedBytes(),
                dto.spoolPendingFiles(),
                dto.spoolPendingBytes(),
                dto.inFlightUploads(),
                dto.sourceFenced(),
                dto.updatedAtEpochMs(),
                dto.encodeProgressUpdatedAtEpochMs(),
                dto.detailStage(),
                dto.checkpointRetained(),
                dto.failedPhase()
        );
    }

    private static RollbackCandidateView mapRollbackCandidate(RollbackCandidateDTO c) {
        return new RollbackCandidateView(
                c.packageId(),
                c.renditions() != null ? List.copyOf(c.renditions()) : List.of(),
                c.encodingProfile(),
                c.segmentDurationSeconds(),
                c.readyAt(),
                c.createdAt(),
                c.retainedRenditionRefCount()
        );
    }

    private static RecordedStorageSummaryView mapStorageReport(RecordedStorageSummaryDTO r) {
        if (r == null) {
            return null;
        }
        return new RecordedStorageSummaryView(
                r.metadataBasis(),
                r.liveR2BillingVerified(),
                r.verifiedUniqueRenditionBytes(),
                r.logicalPackageReferencedBytes(),
                r.deduplicatedSavedBytes(),
                r.rollbackOnlyUniqueRenditionBytes(),
                r.stagingKnownRenditionBytes(),
                r.stagingUnknownSizeRenditionCount(),
                r.missingUnverifiedRenditionBytes(),
                r.missingUnverifiedRenditionCount(),
                r.pendingPurgeRenditionBytes(),
                r.purgedHistoricalRenditionBytes(),
                r.exclusiveLegacyVideoPackageBytes(),
                r.sharedRefVideoPackageManifestBytes(),
                r.legacyCombinedVideoPackageBytes(),
                r.audioOwnedPackageBytes(),
                r.totalUniqueRecordedNonPurgedBytes(),
                r.containsUnknownStagingBytes(),
                r.verifiedRenditionCount(),
                r.activePackageRefCount(),
                r.rollbackRefCount(),
                r.inProgressRefCount()
        );
    }

    private static DeliveryRecoveryAssessmentView mapRecoveryAssessment(DeliveryRecoveryAssessmentDTO a) {
        if (a == null) {
            return null;
        }
        List<RenditionAvailabilityView> details = a.renditionDetails() != null
                ? a.renditionDetails().stream().map(ScreenIncrementalHlsAdapter::mapRenditionAvailability).toList()
                : List.of();
        return new DeliveryRecoveryAssessmentView(
                a.historicalMetadataState(),
                a.activeVideoPackageId(),
                a.physicalAvailabilityState(),
                a.decision(),
                a.safeForZeroCopyReuse(),
                a.eligibleForExplicitDeliveryRebuild(),
                a.sourceReplacementRequired(),
                details,
                a.remoteListRequestCount(),
                a.remoteGetRequestCount(),
                a.reasonCode(),
                a.explanation()
        );
    }

    private static RenditionAvailabilityView mapRenditionAvailability(RenditionAvailabilityDetailDTO d) {
        return new RenditionAvailabilityView(
                d.renditionId(),
                d.qualityTier(),
                d.dbStatus(),
                d.physicalState(),
                d.missingRelativePaths() != null ? d.missingRelativePaths().size() : 0,
                d.detail()
        );
    }
}
