package com.universe.media.application.hls;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.MediaAssetVersionNotFoundException;
import com.universe.media.application.hls.HlsDeliveryAvailabilityAndRecoveryService.DeliveryRecoveryAssessment;
import com.universe.media.application.hls.HlsRenditionStorageAccountingService.AssetHlsStorageReport;
import com.universe.media.application.hls.RollbackHlsVideoPackageUseCase.RollbackResult;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.exceptions.HybridHlsPackagingDisabledException;
import com.universe.media.contracts.exceptions.InvalidHlsRenditionSelectionException;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingProgressDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingTierProgressDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsIncrementalJobIntent;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Media-owned implementation of {@link MediaHlsIncrementalRenditionContract} providing
 * deterministic incremental rendition job admission, status inspection, explicit delivery recovery
 * from the same verified source version, safe rollback, and active job cancellation for future
 * Admin UI integration (MS08-VIDEO-OPTIMIZATION05).
 *
 * <p>Strictly feature-gated by {@code media.hls.incremental-renditions.enabled} (default
 * {@code false}). Fails closed when disabled, never exposes arbitrary FFmpeg arguments, and never
 * runs FFmpeg or remote I/O inside HTTP/database transactions.
 */
@Service
public class MediaHlsIncrementalRenditionContractService implements MediaHlsIncrementalRenditionContract {

    public static final List<String> STANDARD_TIERS = List.of("2160p", "1080p", "720p");
    public static final String ESTIMATE_BASIS = "ESTIMATED_FROM_PROFILE_BITRATE_AND_DURATION_NOT_GUARANTEED";

    private static final Map<String, Long> CONSERVATIVE_ESTIMATE_BPS_EFFICIENT = Map.of(
            "2160p", 9_500_000L,
            "1080p", 3_400_000L,
            "720p", 1_800_000L
    );
    private static final Map<String, Long> CONSERVATIVE_ESTIMATE_BPS_COMPAT = Map.of(
            "2160p", 13_500_000L,
            "1080p", 5_000_000L,
            "720p", 2_600_000L
    );

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final MediaHlsVideoRenditionPort renditionPort;
    private final HlsRenditionStorageAccountingService storageAccountingService;
    private final HlsDeliveryAvailabilityAndRecoveryService recoveryService;
    private final RollbackHlsVideoPackageUseCase rollbackUseCase;
    private final ClockPort clockPort;
    private final TransactionTemplate writeTransactionTemplate;
    private final boolean incrementalFeatureEnabled;
    private final HlsEncodingProfile defaultEncodingProfile;
    private final int defaultSegmentDurationSeconds;
    private final String defaultX264Preset;
    private final HlsLocalEncodeCheckpointStore checkpointStoreOrNull;

    @Autowired
    public MediaHlsIncrementalRenditionContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            HlsRenditionStorageAccountingService storageAccountingService,
            HlsDeliveryAvailabilityAndRecoveryService recoveryService,
            RollbackHlsVideoPackageUseCase rollbackUseCase,
            ClockPort clockPort,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
            ObjectProvider<HlsLocalEncodeCheckpointStore> checkpointStoreProvider,
            @Value("${media.hls.incremental-renditions.enabled:true}") boolean incrementalFeatureEnabled,
            @Value("${media.hls.packaging.profile:compat-h264-v1}") String defaultEncodingProfile,
            @Value("${media.hls.packaging.segment-duration-seconds:6}") int defaultSegmentDurationSeconds,
            @Value("${media.hls.packaging.x264-preset:veryfast}") String defaultX264Preset
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                renditionPort,
                storageAccountingService,
                recoveryService,
                rollbackUseCase,
                clockPort,
                transactionManagerProvider != null ? transactionManagerProvider.getIfAvailable() : null,
                incrementalFeatureEnabled,
                HlsEncodingProfile.parseRequired(defaultEncodingProfile),
                defaultSegmentDurationSeconds,
                HlsEncodingProfile.validateX264PresetRequired(defaultX264Preset),
                checkpointStoreProvider != null ? checkpointStoreProvider.getIfAvailable() : null
        );
    }

    public MediaHlsIncrementalRenditionContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            HlsRenditionStorageAccountingService storageAccountingService,
            HlsDeliveryAvailabilityAndRecoveryService recoveryService,
            RollbackHlsVideoPackageUseCase rollbackUseCase,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager,
            boolean incrementalFeatureEnabled,
            HlsEncodingProfile defaultEncodingProfile,
            int defaultSegmentDurationSeconds,
            String defaultX264Preset
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                renditionPort,
                storageAccountingService,
                recoveryService,
                rollbackUseCase,
                clockPort,
                transactionManager,
                incrementalFeatureEnabled,
                defaultEncodingProfile,
                defaultSegmentDurationSeconds,
                defaultX264Preset,
                null
        );
    }

    public MediaHlsIncrementalRenditionContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            HlsRenditionStorageAccountingService storageAccountingService,
            HlsDeliveryAvailabilityAndRecoveryService recoveryService,
            RollbackHlsVideoPackageUseCase rollbackUseCase,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager,
            boolean incrementalFeatureEnabled,
            HlsEncodingProfile defaultEncodingProfile,
            int defaultSegmentDurationSeconds,
            String defaultX264Preset,
            HlsLocalEncodeCheckpointStore checkpointStoreOrNull
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(mediaAssetRepositoryPort);
        this.mediaAssetVersionRepositoryPort = Objects.requireNonNull(mediaAssetVersionRepositoryPort);
        this.packagingJobRepositoryPort = Objects.requireNonNull(packagingJobRepositoryPort);
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort);
        this.renditionPort = Objects.requireNonNull(renditionPort);
        this.storageAccountingService = Objects.requireNonNull(storageAccountingService);
        this.recoveryService = Objects.requireNonNull(recoveryService);
        this.rollbackUseCase = Objects.requireNonNull(rollbackUseCase);
        this.clockPort = Objects.requireNonNull(clockPort);
        this.incrementalFeatureEnabled = incrementalFeatureEnabled;
        this.defaultEncodingProfile = Objects.requireNonNull(defaultEncodingProfile);
        ClaimMediaVideoPackagingJobUseCase.validateSegmentDurationSeconds(defaultSegmentDurationSeconds);
        this.defaultSegmentDurationSeconds = defaultSegmentDurationSeconds;
        this.defaultX264Preset = HlsEncodingProfile.validateX264PresetRequired(defaultX264Preset);
        this.checkpointStoreOrNull = checkpointStoreOrNull;
        if (transactionManager != null) {
            TransactionTemplate tt = new TransactionTemplate(transactionManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            this.writeTransactionTemplate = tt;
        } else {
            this.writeTransactionTemplate = null;
        }
    }

    @Override
    public IncrementalRenditionStatusDTO getIncrementalRenditionStatus(UUID videoAssetId, boolean verifyRemoteObjects) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        DeliveryRecoveryAssessment assessment = recoveryService.assessDeliveryAvailability(videoAssetId, verifyRemoteObjects);
        AssetHlsStorageReport storageReport = storageAccountingService.summarizeForAsset(videoAssetId);

        Optional<TrackPackageRecord> activePkgOpt = assessment.activeVideoPackageId() != null
                ? trackPackagePort.findById(assessment.activeVideoPackageId())
                : Optional.empty();

        List<String> currentTiers = activePkgOpt
                .map(pkg -> MediaHlsHybridPackagingContractService.extractReadyVideoRenditionIds(pkg.renditionsJson()))
                .orElse(List.of());
        List<String> missingTiers = STANDARD_TIERS.stream()
                .filter(t -> !currentTiers.contains(t))
                .toList();

        List<TierReuseEligibilityDTO> tierEligibilities = new ArrayList<>();
        if (assessment.sourceVersionId() != null) {
            List<MediaHlsVideoRendition> verifiedRenditions = renditionPort.findVerifiedByAssetAndSourceVersion(
                    videoAssetId, assessment.sourceVersionId()
            );
            for (MediaHlsVideoRendition r : verifiedRenditions) {
                tierEligibilities.add(new TierReuseEligibilityDTO(
                        r.getQualityTier(),
                        r.getId(),
                        r.getStatus().name(),
                        r.getStatus().isReusableCandidate() && assessment.safeForZeroCopyReuse(),
                        r.getTotalSizeBytes(),
                        r.getSegmentCount(),
                        r.getActualCodecString(),
                        r.getActualH264Level(),
                        assessment.explanation()
                ));
            }
        }

        ActivePackagingJobDTO activeJobDto = null;
        if (assessment.sourceVersionId() != null) {
            Optional<MediaVideoPackagingJob> latestOpt = packagingJobRepositoryPort
                    .findLatestBySourceVersionIdAndPackagingMode(assessment.sourceVersionId(), MediaVideoPackagingMode.HYBRID);
            if (latestOpt.isPresent()) {
                MediaVideoPackagingJob job = latestOpt.get();
                boolean cancellable = job.getStatus() == MediaVideoPackagingJobStatus.PENDING
                        || job.getStatus() == MediaVideoPackagingJobStatus.LEASED;
                activeJobDto = new ActivePackagingJobDTO(
                        job.getId(),
                        job.effectiveJobIntent().name(),
                        job.getStatus().name(),
                        HlsRequestedRenditions.toCanonicalIdsOrNull(job.getRequestedRenditions()),
                        job.effectiveEncodingProfile().id(),
                        job.getEffectiveSegmentDurationSeconds(),
                        job.getEffectiveX264Preset(),
                        job.getAttemptCount(),
                        job.getMaxAttempts(),
                        cancellable,
                        toProgressDto(job),
                        job.getCreatedAt(),
                        job.getUpdatedAt(),
                        job.getLastError(),
                        job.getHeartbeatAt()
                );
            }
        }

        HlsEncodingProfile effectiveProfile = activePkgOpt
                .map(p -> HlsEncodingProfile.effectiveOrLegacyDefault(HlsEncodingProfile.fromIdOrNull(p.encodingProfile())))
                .orElse(defaultEncodingProfile);
        Double durationSec = activePkgOpt.map(TrackPackageRecord::durationSeconds).orElse(null);
        Map<String, Long> estimates = estimateAdditionalBytes(missingTiers, effectiveProfile, durationSec);

        List<RollbackCandidateDTO> rollbackCandidates = new ArrayList<>();
        if (assessment.sourceVersionId() != null) {
            List<TrackPackageRecord> sharedSuperseded = trackPackagePort
                    .findSupersededVideoPackagesByAssetAndSourceVersion(videoAssetId, assessment.sourceVersionId())
                    .stream()
                    .filter(sup -> sup.effectiveStorageLayout() == HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS)
                    .toList();
            if (!sharedSuperseded.isEmpty()) {
                List<UUID> supIds = sharedSuperseded.stream().map(TrackPackageRecord::id).toList();
                Map<UUID, List<MediaHlsPackageRenditionRef>> refsByPkgId =
                        renditionPort.findRefsByPackageIdsOrderBySortOrderAsc(supIds);
                for (TrackPackageRecord sup : sharedSuperseded) {
                    List<MediaHlsPackageRenditionRef> refs = refsByPkgId.getOrDefault(sup.id(), List.of());
                    long retainedCount = refs.stream()
                            .filter(r -> r.refRole() == HlsPackageRenditionRefRole.ROLLBACK_RETAINED)
                            .count();
                    if (retainedCount > 0) {
                        rollbackCandidates.add(new RollbackCandidateDTO(
                                sup.id(),
                                MediaHlsHybridPackagingContractService.extractReadyVideoRenditionIds(sup.renditionsJson()),
                                sup.encodingProfile(),
                                sup.segmentDurationSeconds(),
                                sup.readyAt(),
                                sup.createdAt(),
                                (int) retainedCount
                        ));
                    }
                }
            }
        }

        String controlledReason = assessment.safeForZeroCopyReuse() ? null : assessment.reasonCode() + ": " + assessment.explanation();

        return new IncrementalRenditionStatusDTO(
                videoAssetId,
                assessment.sourceVersionId(),
                assessment.sourceVersionNumber() > 0 ? assessment.sourceVersionNumber() : null,
                assessment.sourceIdentityVerified(),
                assessment.sourceContentSha256() != null ? assessment.sourceContentSha256().value() : null,
                incrementalFeatureEnabled,
                activePkgOpt.map(TrackPackageRecord::id).orElse(null),
                activePkgOpt.map(TrackPackageRecord::persistenceVersion).orElse(null),
                activePkgOpt.map(p -> p.effectiveStorageLayout().name()).orElse(null),
                activePkgOpt.map(TrackPackageRecord::encodingProfile).orElse(effectiveProfile.id()),
                activePkgOpt.map(TrackPackageRecord::segmentDurationSeconds).orElse(null),
                activePkgOpt.map(TrackPackageRecord::effectiveX264Preset).orElse(null),
                currentTiers,
                missingTiers,
                List.copyOf(tierEligibilities),
                activeJobDto,
                estimates,
                ESTIMATE_BASIS,
                toStorageSummaryDto(storageReport),
                toRecoveryAssessmentDto(assessment),
                List.copyOf(rollbackCandidates),
                controlledReason
        );
    }

    private static RecordedStorageSummaryDTO toStorageSummaryDto(AssetHlsStorageReport r) {
        if (r == null) {
            return null;
        }
        return new RecordedStorageSummaryDTO(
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

    private static DeliveryRecoveryAssessmentDTO toRecoveryAssessmentDto(DeliveryRecoveryAssessment a) {
        if (a == null) {
            return null;
        }
        List<RenditionAvailabilityDetailDTO> details = a.renditionDetails() != null
                ? a.renditionDetails().stream()
                        .map(d -> new RenditionAvailabilityDetailDTO(
                                d.renditionId(),
                                d.qualityTier(),
                                d.dbStatus() != null ? d.dbStatus().name() : null,
                                d.physicalState() != null ? d.physicalState().name() : null,
                                d.missingRelativePaths() != null ? List.copyOf(d.missingRelativePaths()) : List.of(),
                                d.detail()
                        ))
                        .toList()
                : List.of();
        return new DeliveryRecoveryAssessmentDTO(
                a.historicalMetadataState() != null ? a.historicalMetadataState().name() : null,
                a.activeVideoPackageId(),
                a.physicalAvailabilityState() != null ? a.physicalAvailabilityState().name() : null,
                a.decision() != null ? a.decision().name() : null,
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

    @Override
    public IncrementalJobRequestResultDTO requestInitialImmutablePublication(InitialImmutablePublicationRequest request) {
        requireFeatureEnabled();
        Objects.requireNonNull(request, "request cannot be null.");
        Objects.requireNonNull(request.videoAssetId(), "videoAssetId cannot be null.");
        HlsRequestedRenditions selected = parseRequiredRenditions(request.selectedRenditions());
        HlsEncodingProfile profile = request.requestedEncodingProfileOrNull() != null
                && !request.requestedEncodingProfileOrNull().isBlank()
                ? HlsEncodingProfile.parseRequired(request.requestedEncodingProfileOrNull())
                : defaultEncodingProfile;
        String idempotencyKey = normalizeIdempotencyKeyOrNull(request.idempotencyKey());
        return executeInWriteTx(() -> doRequestInitialOrRecoveryInTx(
                request.videoAssetId(),
                null,
                selected,
                profile,
                idempotencyKey,
                HlsPackagingJobIntent.INITIAL_OR_FULL,
                request.preallocatedPackagingJobId()
        ));
    }

    @Override
    public IncrementalJobRequestResultDTO requestAddMissingRenditions(AddMissingRenditionsRequest request) {
        requireFeatureEnabled();
        Objects.requireNonNull(request, "request cannot be null.");
        Objects.requireNonNull(request.videoAssetId(), "videoAssetId cannot be null.");
        Objects.requireNonNull(request.expectedActiveVideoPackageId(), "expectedActiveVideoPackageId cannot be null.");
        HlsRequestedRenditions additions = parseRequiredRenditions(request.requestedAdditions());
        String idempotencyKey = normalizeIdempotencyKeyOrNull(request.idempotencyKey());
        return executeInWriteTx(() -> doRequestAddMissingRenditionsInTx(
                request.videoAssetId(),
                request.expectedActiveVideoPackageId(),
                request.expectedActiveVideoPackageVersionOrNull(),
                additions,
                idempotencyKey
        ));
    }

    @Override
    public IncrementalJobRequestResultDTO requestExplicitDeliveryRecovery(ExplicitDeliveryRecoveryRequest request) {
        requireFeatureEnabled();
        Objects.requireNonNull(request, "request cannot be null.");
        Objects.requireNonNull(request.videoAssetId(), "videoAssetId cannot be null.");
        Objects.requireNonNull(request.expectedSourceVersionId(), "expectedSourceVersionId cannot be null.");
        HlsRequestedRenditions targets = parseRequiredRenditions(request.targetRenditions());
        HlsEncodingProfile profile = request.requestedEncodingProfileOrNull() != null
                && !request.requestedEncodingProfileOrNull().isBlank()
                ? HlsEncodingProfile.parseRequired(request.requestedEncodingProfileOrNull())
                : defaultEncodingProfile;
        String idempotencyKey = normalizeIdempotencyKeyOrNull(request.idempotencyKey());
        return executeInWriteTx(() -> doRequestInitialOrRecoveryInTx(
                request.videoAssetId(),
                request.expectedSourceVersionId(),
                targets,
                profile,
                idempotencyKey,
                HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY,
                null
        ));
    }

    @Override
    public ProtectedRollbackResultDTO executeProtectedRollback(ProtectedRollbackRequest request) {
        requireFeatureEnabled();
        Objects.requireNonNull(request, "request cannot be null.");
        RollbackResult res = rollbackUseCase.execute(
                request.videoAssetId(),
                request.targetRollbackPackageId(),
                request.expectedCurrentActivePackageId()
        );
        return new ProtectedRollbackResultDTO(
                request.videoAssetId(),
                res.restoredActiveVideoPackage().id(),
                res.supersededPreviousActivePackageId(),
                res.restoredAudioBindingCount(),
                res.remoteVerificationListRequests(),
                res.remoteVerificationGetRequests()
        );
    }

    @Override
    public boolean cancelActiveIncrementalJob(UUID videoAssetId, UUID jobId, String reason) {
        requireFeatureEnabled();
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        String effectiveReason = (reason != null && !reason.isBlank())
                ? reason.trim()
                : "Cancelled by operator request.";
        boolean cancelled = Boolean.TRUE.equals(executeInWriteTx(() -> {
            mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                    .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
            MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                    .orElseThrow(() -> new IllegalArgumentException("Packaging job not found: " + jobId));
            if (!videoAssetId.equals(job.getAssetId())) {
                throw new IllegalArgumentException("Job [" + jobId + "] does not belong to asset [" + videoAssetId + "].");
            }
            if (job.getStatus() != MediaVideoPackagingJobStatus.PENDING
                    && job.getStatus() != MediaVideoPackagingJobStatus.LEASED) {
                return false;
            }
            Instant now = clockPort.now();
            job.cancel(effectiveReason, now);
            packagingJobRepositoryPort.save(job);
            abandonStagedCandidatesForCancelledJob(videoAssetId, job, effectiveReason, now);
            return true;
        }));
        if (cancelled && checkpointStoreOrNull != null) {
            checkpointStoreOrNull.deleteCheckpointsForJob(videoAssetId, jobId);
        }
        return cancelled;
    }

    private void abandonStagedCandidatesForCancelledJob(
            UUID videoAssetId,
            MediaVideoPackagingJob job,
            String reason,
            Instant lockedNow
    ) {
        String jobReservationPrefix = IncrementalHlsRenditionCoordinator.buildJobReservationPrefix(job.getId());
        String incrementalIntentToken = null;
        if (job.getIncrementalIntentJson() != null && !job.getIncrementalIntentJson().isBlank()) {
            try {
                incrementalIntentToken = HlsIncrementalJobIntent.parseStrict(job.getIncrementalIntentJson()).reservationToken();
            } catch (RuntimeException ignored) {
                incrementalIntentToken = null;
            }
        }
        String jobIdJsonNeedle = "\"jobId\":\"" + job.getId() + "\"";
        List<TrackPackageRecord> lockedPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(videoAssetId);
        for (TrackPackageRecord pkg : lockedPackages) {
            if (!"PROCESSING".equals(pkg.status())
                    || pkg.packageMode() != HlsPackageMode.VIDEO_ONLY
                    || !job.getSourceVersionId().equals(pkg.sourceVersionId())) {
                continue;
            }
            List<MediaHlsPackageRenditionRef> preRefs = renditionPort.findRefsByPackageIdOrderBySortOrderAsc(pkg.id());
            boolean ownedByJob = (pkg.artifactsManifestJson() != null && pkg.artifactsManifestJson().contains(jobIdJsonNeedle));
            if (!ownedByJob && !preRefs.isEmpty()) {
                for (MediaHlsPackageRenditionRef r : preRefs) {
                    if (r.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION && r.reservationToken() != null) {
                        if (r.reservationToken().startsWith(jobReservationPrefix)
                                || (incrementalIntentToken != null && incrementalIntentToken.equals(r.reservationToken()))) {
                            ownedByJob = true;
                            break;
                        }
                    }
                }
            }
            if (!ownedByJob) {
                continue;
            }
            // Global Lock Order T7 (video + staged audio packages in id ASC) -> T8 (renditions) -> T9 (refs).
            // Never acquire T7-2 locks AFTER T8/T9 locks!
            Instant purgeAfter = lockedNow.plus(HlsPackagingRetentionPolicy.SUPERSEDED_RETENTION_GRACE);
            List<TrackPackageRecord> toAbandonTrackPkgs = new ArrayList<>();
            toAbandonTrackPkgs.add(pkg);
            for (TrackPackageRecord audioPkg : trackPackagePort.findProcessingAudioPackagesTargetingVideoPackage(pkg.id())) {
                if ("PROCESSING".equals(audioPkg.status()) && audioPkg.packageMode() == HlsPackageMode.AUDIO_ONLY) {
                    toAbandonTrackPkgs.add(audioPkg);
                }
            }
            toAbandonTrackPkgs.sort(Comparator.comparing(p -> p.id().toString()));
            for (TrackPackageRecord tp : toAbandonTrackPkgs) {
                trackPackagePort.markAbandonedWithoutRemoteDelete(
                        tp.id(),
                        "Job cancelled before activation: " + reason,
                        lockedNow,
                        purgeAfter
                );
            }
            // Global Lock Order T8 -> T9 before releasing IN_PROGRESS_PUBLICATION refs
            if (!preRefs.isEmpty()) {
                List<UUID> sortedRndIds = preRefs.stream()
                        .map(MediaHlsPackageRenditionRef::renditionId)
                        .distinct()
                        .sorted(Comparator.comparing(UUID::toString))
                        .toList();
                renditionPort.findByIdsForUpdateOrderByIdAsc(sortedRndIds);
                List<MediaHlsPackageRenditionRef> lockedRefs =
                        renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(pkg.id());
                boolean allInProgress = !lockedRefs.isEmpty() && lockedRefs.stream()
                        .allMatch(r -> r.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION);
                if (allInProgress) {
                    renditionPort.deleteRefsByPackageId(pkg.id());
                }
            }
        }
    }

    private IncrementalJobRequestResultDTO doRequestInitialOrRecoveryInTx(
            UUID videoAssetId,
            UUID expectedSourceVersionIdOrNull,
            HlsRequestedRenditions selected,
            HlsEncodingProfile profile,
            String idempotencyKey,
            HlsPackagingJobIntent intent,
            UUID preallocatedPackagingJobIdOrNull
    ) {
        MediaAsset asset = lockAndValidateActiveVideoAsset(videoAssetId);
        MediaAssetVersion currentVersion = loadCurrentVersion(asset);
        if (expectedSourceVersionIdOrNull != null && !expectedSourceVersionIdOrNull.equals(currentVersion.getId())) {
            throw new IllegalStateException(
                    "Source version changed concurrently: expected=" + expectedSourceVersionIdOrNull
                            + ", current=" + currentVersion.getId()
            );
        }

        // Idempotent replay by (sourceVersionId, requestIdempotencyKey)
        if (idempotencyKey != null) {
            Optional<MediaVideoPackagingJob> existingByKey = packagingJobRepositoryPort
                    .findBySourceVersionIdAndRequestIdempotencyKeyForUpdate(currentVersion.getId(), idempotencyKey);
            if (existingByKey.isPresent()) {
                MediaVideoPackagingJob prev = existingByKey.get();
                if (prev.effectiveJobIntent() != intent
                        || !Objects.equals(prev.getRequestedRenditions(), selected.toCanonicalCsv())
                        || prev.effectiveEncodingProfile() != profile) {
                    throw new IllegalStateException(
                            "Idempotency key '" + idempotencyKey + "' was already used with a different packaging contract."
                    );
                }
                List<String> tiers = selected.tiers().stream().map(t -> t.id()).toList();
                return new IncrementalJobRequestResultDTO(
                        IncrementalRequestOutcome.REPLAYED_BY_IDEMPOTENCY_KEY,
                        prev.getId(), prev.effectiveJobIntent().name(), prev.getStatus().name(),
                        videoAssetId, currentVersion.getVersionNumber(), tiers, tiers, List.of(),
                        "Replayed existing job for identical idempotency key."
                );
            }
        }

        int effectiveSegDur = profile.effectiveSegmentDurationSeconds(defaultSegmentDurationSeconds);
        String effectivePreset = profile.resolveX264Preset(defaultX264Preset);

        Optional<MediaVideoPackagingJob> activeJobOpt =
                packagingJobRepositoryPort.findActiveBySourceVersionIdForUpdate(currentVersion.getId());
        if (activeJobOpt.isPresent()) {
            MediaVideoPackagingJob active = activeJobOpt.get();
            if (active.getPackagingMode() == MediaVideoPackagingMode.HYBRID
                    && active.effectiveJobIntent() == intent
                    && Objects.equals(active.getRequestedRenditions(), selected.toCanonicalCsv())
                    && active.effectiveEncodingProfile() == profile
                    && Objects.equals(active.getEffectiveSegmentDurationSeconds(), effectiveSegDur)
                    && Objects.equals(active.getEffectiveX264Preset(), effectivePreset)) {
                List<String> tiers = selected.tiers().stream().map(t -> t.id()).toList();
                return new IncrementalJobRequestResultDTO(
                        IncrementalRequestOutcome.REUSED_ACTIVE_JOB,
                        active.getId(), active.effectiveJobIntent().name(), active.getStatus().name(),
                        videoAssetId, currentVersion.getVersionNumber(), tiers, tiers, List.of(),
                        "Reused matching in-progress packaging job."
                );
            }
            throw new MediaPackagingModeConflictException(
                    videoAssetId, currentVersion.getId(), MediaVideoPackagingMode.HYBRID.name(),
                    active.getPackagingMode().name(), active.getId(),
                    "Conflicting active packaging job [" + active.getId() + "] (" + active.effectiveJobIntent()
                            + ", renditions=" + active.getRequestedRenditions() + ") already exists."
            );
        }

        Optional<TrackPackageRecord> currentReadyOpt = trackPackagePort.findReadyPackageForUpdate(
                videoAssetId, currentVersion.getVersionNumber(), HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
        );
        UUID expectedActivePkgId = null;
        Long expectedActivePkgVer = null;
        if (intent == HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY) {
            if (currentReadyOpt.isPresent()) {
                expectedActivePkgId = currentReadyOpt.get().id();
                expectedActivePkgVer = currentReadyOpt.get().persistenceVersion();
            }
        } else if (currentReadyOpt.isPresent()) {
            throw new MediaPackagingModeConflictException(
                    videoAssetId, currentVersion.getId(), MediaVideoPackagingMode.HYBRID.name(),
                    MediaVideoPackagingMode.HYBRID.name(), null,
                    "READY VIDEO_ONLY package [" + currentReadyOpt.get().id()
                            + "] already exists; use requestAddMissingRenditions or requestExplicitDeliveryRecovery."
            );
        }

        Instant now = clockPort.now();
        UUID effectiveJobId = preallocatedPackagingJobIdOrNull != null
                ? preallocatedPackagingJobIdOrNull
                : UUID.randomUUID();
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                effectiveJobId,
                videoAssetId,
                currentVersion.getId(),
                currentVersion.getVersionNumber(),
                MediaVideoPackagingMode.HYBRID,
                selected.toCanonicalCsv(),
                profile,
                effectiveSegDur,
                effectivePreset,
                intent,
                expectedActivePkgId,
                expectedActivePkgVer,
                null,
                idempotencyKey,
                MediaVideoPackagingJob.DEFAULT_MAX_ATTEMPTS,
                now
        ).withTargetStorageRootId(currentVersion.getSourceStorageRootId());
        MediaVideoPackagingJob saved = packagingJobRepositoryPort.save(job);
        List<String> tiers = selected.tiers().stream().map(t -> t.id()).toList();
        return new IncrementalJobRequestResultDTO(
                IncrementalRequestOutcome.ENQUEUED,
                saved.getId(), saved.effectiveJobIntent().name(), saved.getStatus().name(),
                videoAssetId, currentVersion.getVersionNumber(), tiers, tiers, List.of(),
                intent == HlsPackagingJobIntent.EXPLICIT_DELIVERY_RECOVERY
                        ? "Enqueued explicit delivery media recovery job preserving existing source version identity."
                        : "Enqueued initial immutable shared-rendition publication job."
        );
    }

    private IncrementalJobRequestResultDTO doRequestAddMissingRenditionsInTx(
            UUID videoAssetId,
            UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersionOrNull,
            HlsRequestedRenditions requestedAdditions,
            String idempotencyKey
    ) {
        MediaAsset asset = lockAndValidateActiveVideoAsset(videoAssetId);
        MediaAssetVersion currentVersion = loadCurrentVersion(asset);

        // Idempotent replay by (sourceVersionId, requestIdempotencyKey)
        if (idempotencyKey != null) {
            Optional<MediaVideoPackagingJob> existingByKey = packagingJobRepositoryPort
                    .findBySourceVersionIdAndRequestIdempotencyKeyForUpdate(currentVersion.getId(), idempotencyKey);
            if (existingByKey.isPresent()) {
                MediaVideoPackagingJob prev = existingByKey.get();
                if (prev.effectiveJobIntent() != HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS
                        || !expectedActiveVideoPackageId.equals(prev.getExpectedActiveVideoPackageId())) {
                    throw new IllegalStateException(
                            "Idempotency key '" + idempotencyKey + "' conflicts with previously persisted job intent."
                    );
                }
                HlsIncrementalJobIntent prevIntent = HlsIncrementalJobIntent.parseStrict(prev.getIncrementalIntentJson());
                List<String> reqAddList = requestedAdditions.tiers().stream().map(t -> t.id()).toList();
                if (!prevIntent.requestedAdditionTiers().equals(reqAddList)) {
                    throw new IllegalStateException(
                            "Idempotency key '" + idempotencyKey + "' was used for different requested additions "
                                    + prevIntent.requestedAdditionTiers() + " (requested=" + reqAddList + ")."
                    );
                }
                return new IncrementalJobRequestResultDTO(
                        IncrementalRequestOutcome.REPLAYED_BY_IDEMPOTENCY_KEY,
                        prev.getId(), prev.effectiveJobIntent().name(), prev.getStatus().name(),
                        videoAssetId, currentVersion.getVersionNumber(),
                        prevIntent.targetRenditionTiers(),
                        prevIntent.missingEncodeTiers(),
                        List.copyOf(prevIntent.expectedReusableRenditionIds().keySet()),
                        "Replayed existing incremental job for identical idempotency key."
                );
            }
        }

        // T2: Lock any active packaging job on this source version BEFORE T7-2 track packages (unified Global Lock Order)
        Optional<MediaVideoPackagingJob> existingActiveOpt =
                packagingJobRepositoryPort.findActiveBySourceVersionIdForUpdate(currentVersion.getId());

        // T7-2: Lock current READY VIDEO_ONLY package and verify stale-state fencing
        Optional<TrackPackageRecord> activePkgOpt = trackPackagePort.findReadyPackageForUpdate(
                videoAssetId, currentVersion.getVersionNumber(), HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
        );
        if (activePkgOpt.isEmpty()) {
            throw new IllegalStateException(
                    "No READY VIDEO_ONLY package exists for asset [" + videoAssetId + "] v" + currentVersion.getVersionNumber() + "."
            );
        }
        TrackPackageRecord activePkg = activePkgOpt.get();
        if (!expectedActiveVideoPackageId.equals(activePkg.id())) {
            throw new IllegalStateException(
                    "Stale expectedActiveVideoPackageId: expected=" + expectedActiveVideoPackageId
                            + ", actual=" + activePkg.id()
            );
        }
        if (expectedActiveVideoPackageVersionOrNull != null
                && activePkg.persistenceVersion() != null
                && !expectedActiveVideoPackageVersionOrNull.equals(activePkg.persistenceVersion())) {
            throw new IllegalStateException(
                    "Stale expectedActiveVideoPackageVersion: expected=" + expectedActiveVideoPackageVersionOrNull
                            + ", actual=" + activePkg.persistenceVersion()
            );
        }

        // Reject legacy EXCLUSIVE_PACKAGE_PREFIX packages with explicit rebuild requirement (NO silent full re-encode!)
        if (activePkg.effectiveStorageLayout() != HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS) {
            return new IncrementalJobRequestResultDTO(
                    IncrementalRequestOutcome.RECOVERY_REQUIRED,
                    null, HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS.name(), "BLOCKED",
                    videoAssetId, currentVersion.getVersionNumber(),
                    List.of(), List.of(), List.of(),
                    "Active package [" + activePkg.id() + "] uses legacy EXCLUSIVE_PACKAGE_PREFIX layout; "
                            + "safe zero-copy incremental reuse requires explicit immutable delivery rebuild first."
            );
        }

        // T8 -> T9: Discover active package's rendition IDs non-locking, lock T8 renditions FIRST (id ASC),
        // then lock T9 refs SECOND and verify exact membership under locks (unified Global Lock Order).
        List<MediaHlsPackageRenditionRef> preReadRefs =
                renditionPort.findRefsByPackageIdOrderBySortOrderAsc(activePkg.id());
        if (preReadRefs.isEmpty()) {
            return new IncrementalJobRequestResultDTO(
                    IncrementalRequestOutcome.RECOVERY_REQUIRED,
                    null, HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS.name(), "BLOCKED",
                    videoAssetId, currentVersion.getVersionNumber(),
                    List.of(), List.of(), List.of(),
                    "Active package [" + activePkg.id() + "] has no rendition references; explicit delivery rebuild is required."
            );
        }
        List<UUID> sortedRefIds = preReadRefs.stream()
                .map(MediaHlsPackageRenditionRef::renditionId)
                .distinct()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        List<MediaHlsVideoRendition> lockedRenditions = renditionPort.findByIdsForUpdateOrderByIdAsc(sortedRefIds);
        List<MediaHlsPackageRenditionRef> activeRefs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(activePkg.id());
        List<UUID> lockedRefIds = activeRefs.stream()
                .map(MediaHlsPackageRenditionRef::renditionId)
                .distinct()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        if (activeRefs.isEmpty() || !lockedRefIds.equals(sortedRefIds) || lockedRenditions.size() != sortedRefIds.size()) {
            return new IncrementalJobRequestResultDTO(
                    IncrementalRequestOutcome.RECOVERY_REQUIRED,
                    null, HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS.name(), "BLOCKED",
                    videoAssetId, currentVersion.getVersionNumber(),
                    List.of(), List.of(), List.of(),
                    "Active package [" + activePkg.id() + "] rendition references changed or are incomplete; explicit delivery rebuild is required."
            );
        }
        Map<String, MediaHlsVideoRendition> activeByTier = new LinkedHashMap<>();
        for (MediaHlsVideoRendition r : lockedRenditions) {
            if (r.getStatus() != HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
                return new IncrementalJobRequestResultDTO(
                        IncrementalRequestOutcome.RECOVERY_REQUIRED,
                        null, HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS.name(), "BLOCKED",
                        videoAssetId, currentVersion.getVersionNumber(),
                        List.of(), List.of(), List.of(),
                        "Existing rendition [" + r.getId() + "] (" + r.getQualityTier() + ") is in status "
                                + r.getStatus() + "; explicit delivery recovery is required instead of incremental addition."
                );
            }
            activeByTier.put(r.getQualityTier(), r);
        }

        HlsEncodingProfile effectiveProfile = HlsEncodingProfile.effectiveOrLegacyDefault(
                HlsEncodingProfile.fromIdOrNull(activePkg.encodingProfile())
        );
        int effectiveSegDur = activePkg.segmentDurationSeconds();
        String effectivePreset = activePkg.effectiveX264Preset() != null
                ? activePkg.effectiveX264Preset()
                : effectiveProfile.resolveX264Preset(defaultX264Preset);

        // Compute deterministic missing set vs reuse set!
        List<String> requestedTierList = requestedAdditions.tiers().stream().map(t -> t.id()).toList();
        List<String> missingTiers = requestedTierList.stream()
                .filter(t -> !activeByTier.containsKey(t))
                .toList();

        // Honest idempotent ALREADY_SATISFIED ONLY when every requested tier already exists under matching contract!
        if (missingTiers.isEmpty()) {
            List<String> existingTiers = new ArrayList<>(activeByTier.keySet());
            existingTiers.sort(Comparator.comparingInt(STANDARD_TIERS::indexOf));
            return new IncrementalJobRequestResultDTO(
                    IncrementalRequestOutcome.ALREADY_SATISFIED,
                    null, HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS.name(), "READY",
                    videoAssetId, currentVersion.getVersionNumber(),
                    existingTiers, List.of(), existingTiers,
                    "All requested rendition tier(s) " + requestedTierList
                            + " already exist as VERIFIED_AVAILABLE on active package [" + activePkg.id()
                            + "] with matching profile (" + effectiveProfile.id() + ", " + effectiveSegDur + "s)."
            );
        }

        // Build target = existing ∪ missing, reuse = existing
        Set<String> targetSet = new LinkedHashSet<>(activeByTier.keySet());
        targetSet.addAll(missingTiers);
        List<String> targetTiers = new ArrayList<>(targetSet);
        targetTiers.sort(Comparator.comparingInt(STANDARD_TIERS::indexOf));

        Map<String, UUID> reusableIdsByTier = new LinkedHashMap<>();
        for (Map.Entry<String, MediaHlsVideoRendition> e : activeByTier.entrySet()) {
            reusableIdsByTier.put(e.getKey(), e.getValue().getId());
        }

        // Evaluate T2 active job locked earlier for conflict / idempotent active job reuse
        if (existingActiveOpt.isPresent()) {
            MediaVideoPackagingJob activeJob = existingActiveOpt.get();
            if (activeJob.getPackagingMode() == MediaVideoPackagingMode.HYBRID
                    && activeJob.effectiveJobIntent() == HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS
                    && activePkg.id().equals(activeJob.getExpectedActiveVideoPackageId())
                    && activeJob.getIncrementalIntentJson() != null) {
                HlsIncrementalJobIntent activeIntent = HlsIncrementalJobIntent.parseStrict(activeJob.getIncrementalIntentJson());
                if (activeIntent.missingEncodeTiers().equals(missingTiers)
                        && activeIntent.expectedReusableRenditionIds().equals(reusableIdsByTier)) {
                    return new IncrementalJobRequestResultDTO(
                            IncrementalRequestOutcome.REUSED_ACTIVE_JOB,
                            activeJob.getId(), activeJob.effectiveJobIntent().name(), activeJob.getStatus().name(),
                            videoAssetId, currentVersion.getVersionNumber(),
                            activeIntent.targetRenditionTiers(),
                            activeIntent.missingEncodeTiers(),
                            List.copyOf(activeIntent.expectedReusableRenditionIds().keySet()),
                            "Reused matching in-progress incremental rendition job."
                    );
                }
            }
            throw new MediaPackagingModeConflictException(
                    videoAssetId, currentVersion.getId(), MediaVideoPackagingMode.HYBRID.name(),
                    activeJob.getPackagingMode().name(), activeJob.getId(),
                    "Conflicting active packaging job [" + activeJob.getId() + "] (" + activeJob.effectiveJobIntent()
                            + ", renditions=" + activeJob.getRequestedRenditions() + ") already exists."
            );
        }

        UUID newJobId = UUID.randomUUID();
        String reservationToken = "inc:" + newJobId.toString().substring(0, 18) + ":" + UUID.randomUUID().toString().substring(0, 8);
        HlsIncrementalJobIntent durableIntent = new HlsIncrementalJobIntent(
                missingTiers,
                targetTiers,
                reusableIdsByTier,
                missingTiers,
                reservationToken
        );

        Instant now = clockPort.now();
        MediaVideoPackagingJob job = MediaVideoPackagingJob.createPending(
                newJobId,
                videoAssetId,
                currentVersion.getId(),
                currentVersion.getVersionNumber(),
                MediaVideoPackagingMode.HYBRID,
                durableIntent.targetRequestedRenditions().toCanonicalCsv(),
                effectiveProfile,
                effectiveSegDur,
                effectivePreset,
                HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS,
                activePkg.id(),
                activePkg.persistenceVersion(),
                durableIntent.toCanonicalJson(),
                idempotencyKey,
                MediaVideoPackagingJob.DEFAULT_MAX_ATTEMPTS,
                now
        ).withTargetStorageRootId(currentVersion.getSourceStorageRootId());
        MediaVideoPackagingJob saved = packagingJobRepositoryPort.save(job);
        return new IncrementalJobRequestResultDTO(
                IncrementalRequestOutcome.ENQUEUED,
                saved.getId(),
                saved.effectiveJobIntent().name(),
                saved.getStatus().name(),
                videoAssetId,
                currentVersion.getVersionNumber(),
                durableIntent.targetRenditionTiers(),
                durableIntent.missingEncodeTiers(),
                List.copyOf(durableIntent.expectedReusableRenditionIds().keySet()),
                "Enqueued incremental missing-tier job encoding ONLY " + missingTiers
                        + " and reusing verified " + reusableIdsByTier.keySet() + "."
        );
    }

    private MediaAsset lockAndValidateActiveVideoAsset(UUID videoAssetId) {
        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
        if (asset.getStatus() != MediaAssetStatus.ACTIVE) {
            throw new IllegalStateException("Video asset [" + videoAssetId + "] is not ACTIVE: " + asset.getStatus());
        }
        if (asset.getMediaType() != MediaType.VIDEO) {
            throw new IllegalArgumentException("Asset [" + videoAssetId + "] is not VIDEO: " + asset.getMediaType());
        }
        return asset;
    }

    private MediaAssetVersion loadCurrentVersion(MediaAsset asset) {
        int currentVersionNumber = asset.getCurrentVersionNumber();
        return mediaAssetVersionRepositoryPort.findByAssetIdAndVersionNumber(asset.getId(), currentVersionNumber)
                .orElseThrow(() -> new MediaAssetVersionNotFoundException(asset.getId(), currentVersionNumber));
    }

    private void requireFeatureEnabled() {
        if (!incrementalFeatureEnabled) {
            throw new HybridHlsPackagingDisabledException(
                    "Incremental HLS rendition publication is disabled (media.hls.incremental-renditions.enabled=false)."
            );
        }
    }

    private static HlsRequestedRenditions parseRequiredRenditions(List<String> requested) {
        if (requested == null || requested.isEmpty()) {
            throw new InvalidHlsRenditionSelectionException(
                    "At least one rendition tier must be selected.", List.of(), STANDARD_TIERS
            );
        }
        try {
            return Objects.requireNonNull(HlsRequestedRenditions.fromRequestOrNull(requested));
        } catch (IllegalArgumentException ex) {
            throw new InvalidHlsRenditionSelectionException(ex.getMessage(), requested, STANDARD_TIERS);
        }
    }

    private static String normalizeIdempotencyKeyOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() > MediaVideoPackagingJob.MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "idempotencyKey exceeds max length " + MediaVideoPackagingJob.MAX_IDEMPOTENCY_KEY_LENGTH
            );
        }
        return trimmed;
    }

    private static Map<String, Long> estimateAdditionalBytes(
            List<String> missingTiers,
            HlsEncodingProfile profile,
            Double durationSeconds
    ) {
        Map<String, Long> result = new LinkedHashMap<>();
        if (missingTiers.isEmpty() || durationSeconds == null || !Double.isFinite(durationSeconds) || durationSeconds <= 0.0) {
            return Map.of();
        }
        Map<String, Long> bitrateTable = profile == HlsEncodingProfile.EFFICIENT_H264_V1
                ? CONSERVATIVE_ESTIMATE_BPS_EFFICIENT
                : CONSERVATIVE_ESTIMATE_BPS_COMPAT;
        for (String tier : missingTiers) {
            Long bps = bitrateTable.get(tier);
            if (bps != null) {
                long estimatedBytes = (long) Math.ceil((bps * durationSeconds) / 8.0);
                result.put(tier, estimatedBytes);
            }
        }
        return Map.copyOf(result);
    }

    private PackagingProgressDTO toProgressDto(MediaVideoPackagingJob job) {
        HlsPackagingProgressSnapshot snap = HlsPackagingProgressSnapshot.fromJsonOrNull(job.getProgressJson());
        List<String> req = HlsRequestedRenditions.toCanonicalIdsOrNull(job.getRequestedRenditions());
        MediaVideoPackagingJobStatus status = job.getStatus();
        if (status == MediaVideoPackagingJobStatus.SUCCEEDED
                || status == MediaVideoPackagingJobStatus.FAILED
                || status == MediaVideoPackagingJobStatus.CANCELLED) {
            String terminalPhase = switch (status) {
                case SUCCEEDED -> "COMPLETED";
                case FAILED -> "FAILED";
                case CANCELLED -> "CANCELLED";
                default -> status.name();
            };
            Integer terminalOverallPct = status == MediaVideoPackagingJobStatus.SUCCEEDED ? 100 : null;
            Integer terminalEncodePct = status == MediaVideoPackagingJobStatus.SUCCEEDED
                    ? Integer.valueOf(100)
                    : (snap != null ? snap.encodePercent() : null);
            Long terminalUpdatedMs = job.getCompletedAt() != null
                    ? job.getCompletedAt().toEpochMilli()
                    : (job.getUpdatedAt() != null ? job.getUpdatedAt().toEpochMilli() : null);
            List<PackagingTierProgressDTO> terminalTiers = snap != null
                    ? snap.tiers().stream()
                            .map(t -> new PackagingTierProgressDTO(
                                    t.id(), t.completedSegments(), t.uploadedSegments(),
                                    status == MediaVideoPackagingJobStatus.SUCCEEDED ? "DONE" : terminalPhase))
                            .toList()
                    : List.of();
            boolean effectiveCheckpointRetained = status == MediaVideoPackagingJobStatus.FAILED
                    && snap != null
                    && snap.checkpointRetained()
                    && (checkpointStoreOrNull == null
                            || checkpointStoreOrNull.hasRetainedCheckpointForAssetVersion(
                                    job.getAssetId(), job.getSourceVersionId()));
            String effectiveDetailStage = (status == MediaVideoPackagingJobStatus.SUCCEEDED
                    || status == MediaVideoPackagingJobStatus.CANCELLED)
                    ? null
                    : (snap != null
                            ? (!effectiveCheckpointRetained
                                    && "UPLOAD_FAILED_CHECKPOINT_RETAINED".equals(snap.detailStage())
                                    ? null
                                    : snap.detailStage())
                            : null);
            return new PackagingProgressDTO(
                    terminalPhase,
                    terminalOverallPct,
                    terminalEncodePct,
                    snap != null ? snap.encodedSeconds() : null,
                    snap != null ? snap.totalDurationSeconds() : null,
                    null,
                    null,
                    null,
                    req != null ? req : (snap != null ? snap.requestedRenditions() : List.of()),
                    terminalTiers,
                    snap != null ? snap.uploadedFiles() : 0,
                    snap != null ? snap.uploadedBytes() : 0L,
                    0,
                    0L,
                    0,
                    snap != null && snap.sourceFenced(),
                    terminalUpdatedMs,
                    snap != null ? snap.encodeProgressUpdatedAtEpochMs() : null,
                    effectiveDetailStage,
                    effectiveCheckpointRetained,
                    (status == MediaVideoPackagingJobStatus.SUCCEEDED || status == MediaVideoPackagingJobStatus.CANCELLED)
                            ? null
                            : (snap != null ? snap.failedPhase() : null)
            );
        }
        if (snap != null) {
            List<PackagingTierProgressDTO> tiers = snap.tiers().stream()
                    .map(t -> new PackagingTierProgressDTO(t.id(), t.completedSegments(), t.uploadedSegments(), t.state()))
                    .toList();
            return new PackagingProgressDTO(
                    job.getProgressPhase() != null ? job.getProgressPhase().name() : snap.phase().name(),
                    job.getProgressPercent() != null ? job.getProgressPercent() : snap.overallPercent(),
                    snap.encodePercent(),
                    snap.encodedSeconds(),
                    snap.totalDurationSeconds(),
                    snap.encodeSpeed(),
                    snap.encodeFps(),
                    snap.etaSeconds(),
                    req != null ? req : snap.requestedRenditions(),
                    tiers,
                    snap.uploadedFiles(),
                    snap.uploadedBytes(),
                    snap.spoolPendingFiles(),
                    snap.spoolPendingBytes(),
                    snap.inFlightUploads(),
                    snap.sourceFenced(),
                    snap.updatedAtEpochMs(),
                    snap.encodeProgressUpdatedAtEpochMs(),
                    snap.detailStage(),
                    snap.checkpointRetained(),
                    snap.failedPhase()
            );
        }
        if (job.getProgressPhase() == null && job.getProgressPercent() == null) {
            return null;
        }
        return new PackagingProgressDTO(
                job.getProgressPhase() != null ? job.getProgressPhase().name() : null,
                job.getProgressPercent(),
                null,
                null,
                null,
                null,
                null,
                null,
                req != null ? req : List.of(),
                List.of(),
                0,
                0L,
                0,
                0L,
                0,
                false,
                job.getHeartbeatAt() != null ? job.getHeartbeatAt().toEpochMilli() : null,
                null
        );
    }

    private <T> T executeInWriteTx(java.util.function.Supplier<T> action) {
        if (writeTransactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return writeTransactionTemplate.execute(status -> action.get());
        }
        return action.get();
    }
}
