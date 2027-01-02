package com.universe.media.application.hls;

import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.AudioTrackPackagingTarget;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsPackagingProgressTracker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Canonical non-transactional Hybrid Immutable HLS worker lease processor
 * (consolidated in MS08-VIDEO-LEGACY-RETIREMENT02).
 *
 * <p>Unconditionally executes the canonical Gen 3 {@code SHARED_IMMUTABLE_RENDITIONS}
 * staged atomic video + audio publication lifecycle for {@code INITIAL_OR_FULL},
 * {@code EXPLICIT_DELIVERY_RECOVERY}, and {@code INCREMENTAL_ADD_RENDITIONS} jobs.
 */
public class ProcessClaimedHybridHlsPackagingLeaseUseCase implements ClaimedHlsPackagingLeaseProcessor {

    private static final Logger log = LoggerFactory.getLogger(ProcessClaimedHybridHlsPackagingLeaseUseCase.class);

    private final ResolveMediaVideoSourceSnapshotUseCase resolveVideoSourceSnapshotUseCase;
    private final ResolveMediaAudioSourceSnapshotUseCase resolveAudioSourceSnapshotUseCase;
    private final MediaVideoSourceDownloadPort videoSourceDownloadPort;
    private final MediaAudioSourceDownloadPort audioSourceDownloadPort;
    private final HybridHlsAudioPackagingCoordinator audioPackagingCoordinator;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders;
    private final HlsPackagingRetentionPolicy retentionPolicy;
    private final FailMediaVideoPackagingJobUseCase failMediaVideoPackagingJobUseCase;
    private final StorageProviderId expectedOutputProviderId;
    private final String expectedPublicBucketName;
    private final HlsPackagingArtifactLimits artifactLimits;
    private final IncrementalHlsRenditionCoordinator incrementalRenditionCoordinator;
    private final HlsStorageHealthGate storageHealthGateOrNull;

    public ProcessClaimedHybridHlsPackagingLeaseUseCase(
            ResolveMediaVideoSourceSnapshotUseCase resolveVideoSourceSnapshotUseCase,
            ResolveMediaAudioSourceSnapshotUseCase resolveAudioSourceSnapshotUseCase,
            MediaVideoSourceDownloadPort videoSourceDownloadPort,
            MediaAudioSourceDownloadPort audioSourceDownloadPort,
            HybridHlsAudioPackagingCoordinator audioPackagingCoordinator,
            MediaHlsTrackPackagePort trackPackagePort,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            HlsPackagingRetentionPolicy retentionPolicy,
            FailMediaVideoPackagingJobUseCase failMediaVideoPackagingJobUseCase,
            StorageProviderId expectedOutputProviderId,
            String expectedPublicBucketName,
            HlsPackagingArtifactLimits artifactLimits,
            IncrementalHlsRenditionCoordinator incrementalRenditionCoordinator
    ) {
        this(
                resolveVideoSourceSnapshotUseCase,
                resolveAudioSourceSnapshotUseCase,
                videoSourceDownloadPort,
                audioSourceDownloadPort,
                audioPackagingCoordinator,
                trackPackagePort,
                audioTrackTargetProviders,
                retentionPolicy,
                failMediaVideoPackagingJobUseCase,
                expectedOutputProviderId,
                expectedPublicBucketName,
                artifactLimits,
                incrementalRenditionCoordinator,
                null
        );
    }

    public ProcessClaimedHybridHlsPackagingLeaseUseCase(
            ResolveMediaVideoSourceSnapshotUseCase resolveVideoSourceSnapshotUseCase,
            ResolveMediaAudioSourceSnapshotUseCase resolveAudioSourceSnapshotUseCase,
            MediaVideoSourceDownloadPort videoSourceDownloadPort,
            MediaAudioSourceDownloadPort audioSourceDownloadPort,
            HybridHlsAudioPackagingCoordinator audioPackagingCoordinator,
            MediaHlsTrackPackagePort trackPackagePort,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            HlsPackagingRetentionPolicy retentionPolicy,
            FailMediaVideoPackagingJobUseCase failMediaVideoPackagingJobUseCase,
            StorageProviderId expectedOutputProviderId,
            String expectedPublicBucketName,
            HlsPackagingArtifactLimits artifactLimits,
            IncrementalHlsRenditionCoordinator incrementalRenditionCoordinator,
            HlsStorageHealthGate storageHealthGateOrNull
    ) {
        this.resolveVideoSourceSnapshotUseCase = Objects.requireNonNull(
                resolveVideoSourceSnapshotUseCase, "ResolveMediaVideoSourceSnapshotUseCase cannot be null."
        );
        this.resolveAudioSourceSnapshotUseCase = Objects.requireNonNull(
                resolveAudioSourceSnapshotUseCase, "ResolveMediaAudioSourceSnapshotUseCase cannot be null."
        );
        this.videoSourceDownloadPort = Objects.requireNonNull(
                videoSourceDownloadPort, "MediaVideoSourceDownloadPort cannot be null."
        );
        this.audioSourceDownloadPort = Objects.requireNonNull(
                audioSourceDownloadPort, "MediaAudioSourceDownloadPort cannot be null."
        );
        this.audioPackagingCoordinator = Objects.requireNonNull(
                audioPackagingCoordinator, "HybridHlsAudioPackagingCoordinator cannot be null."
        );
        this.trackPackagePort = Objects.requireNonNull(
                trackPackagePort, "MediaHlsTrackPackagePort cannot be null."
        );
        this.audioTrackTargetProviders = audioTrackTargetProviders != null
                ? List.copyOf(audioTrackTargetProviders)
                : List.of();
        this.retentionPolicy = Objects.requireNonNull(
                retentionPolicy, "HlsPackagingRetentionPolicy cannot be null."
        );
        this.failMediaVideoPackagingJobUseCase = Objects.requireNonNull(
                failMediaVideoPackagingJobUseCase, "FailMediaVideoPackagingJobUseCase cannot be null."
        );
        Objects.requireNonNull(expectedOutputProviderId, "expectedOutputProviderId cannot be null.");
        HlsPackageKeyValidator.validateRequiredProvider(expectedOutputProviderId);
        this.expectedOutputProviderId = expectedOutputProviderId;
        this.expectedPublicBucketName = HlsPackageKeyValidator.validateBucketName(expectedPublicBucketName);
        this.artifactLimits = Objects.requireNonNull(artifactLimits, "HlsPackagingArtifactLimits cannot be null.");
        this.incrementalRenditionCoordinator = Objects.requireNonNull(
                incrementalRenditionCoordinator, "IncrementalHlsRenditionCoordinator cannot be null."
        );
        this.storageHealthGateOrNull = storageHealthGateOrNull;
    }

    @Override
    public HlsPackagingAttemptOutcome process(
            ClaimedVideoPackagingLease lease,
            String workerId,
            HlsPackagingLeaseGuard leaseGuard
    ) {
        Objects.requireNonNull(lease, "ClaimedVideoPackagingLease cannot be null.");
        if (workerId == null || workerId.isBlank()) {
            throw new IllegalArgumentException("workerId cannot be blank.");
        }
        Objects.requireNonNull(leaseGuard, "HlsPackagingLeaseGuard cannot be null.");

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "ProcessClaimedHybridHlsPackagingLeaseUseCase.process must execute strictly outside any active "
                            + "database transaction (job [" + lease.jobId() + "])."
            );
        }

        String normalizedWorkerId = workerId.trim();
        String leaseToken = normalizedWorkerId + ":" + lease.jobId() + ":g" + lease.leaseGeneration();
        DownloadedSourceScope activeSourceScope = null;
        boolean jobCommitted = false;
        Throwable accumulatedCleanupFailure = null;
        IncrementalHlsRenditionCoordinator.StagedVideoCandidateOutcome stagedVideoOutcome = null;
        List<CompleteVerifiedIncrementalHlsPublicationUseCase.StagedAudioCandidate> stagedAudioCandidates = new ArrayList<>();

        try {
            if (lease.packagingMode() != MediaVideoPackagingMode.HYBRID) {
                throw new StalePackagingLeaseException(
                        "Canonical HLS lease processor cannot execute non-HYBRID job [" + lease.jobId()
                                + "] (mode=" + lease.packagingMode() + ")."
                );
            }
            validateClaimedLeaseDestinationAndIdentity(lease);

            // Stage 1: Resolve authoritative local-first video source snapshot
            leaseGuard.ensureActive();
            MediaVideoSourceSnapshot videoSnapshot = resolveVideoSourceSnapshotUseCase.resolve(lease);
            validateResolvedVideoSnapshotMatchesLease(lease, videoSnapshot);

            leaseGuard.ensureActive();
            HlsRequestedRenditions requestedRenditions =
                    HlsRequestedRenditions.fromCanonicalCsvOrNull(lease.requestedRenditions());
            List<String> requestedTierLabels = requestedRenditions != null
                    ? requestedRenditions.tiers().stream().map(com.universe.media.domain.HlsVideoRenditionTier::id).toList()
                    : List.of();
            HlsPackagingProgressTracker progressTracker =
                    new HlsPackagingProgressTracker(requestedTierLabels, leaseGuard::updateProgress);

            // Fail-fast R2 write/read/delete capability preflight strictly outside DB tx BEFORE expensive FFmpeg work
            progressTracker.markCheckingStorage();
            incrementalRenditionCoordinator.verifyStorageReadinessForJob(
                    () -> leaseGuard.isCancelled() || !leaseGuard.isLeaseConsideredLive(),
                    HlsStorageDestination.PUBLIC_HLS,
                    HlsStorageDestination.PRIVATE_HLS
            );
            if (storageHealthGateOrNull != null) {
                storageHealthGateOrNull.recordSuccess();
            }
            incrementalRenditionCoordinator.deleteObsoleteSourceVersionCheckpoints(
                    lease.assetId(), lease.sourceVersionId()
            );

            leaseGuard.ensureActive();
            progressTracker.markProbingSource();

            TrackPackageRecord videoPkg;
            DownloadedSourceScope.VerifiedPhysicalFileEvidence attemptVerifiedVideoFileEvidence = null;
            HlsPackagingJobIntent jobIntent = lease.effectiveJobIntent();
            if (jobIntent == HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS) {
                activeSourceScope = videoSourceDownloadPort.downloadVerifiedSource(videoSnapshot);
                validateDownloadedSourceScope(videoSnapshot, activeSourceScope);
                attemptVerifiedVideoFileEvidence = activeSourceScope.physicalFileEvidence().orElse(null);

                leaseGuard.ensureActive();
                HybridHlsAudioPackagingCoordinator.LeaseFencingCheck incLeaseCheck = buildLeaseFencingCheck(
                        leaseGuard,
                        () -> retentionPolicy.isVideoLeaseStillAuthoritativelyHeld(
                                lease.assetId(),
                                lease.jobId(),
                                normalizedWorkerId,
                                lease.leaseGeneration(),
                                lease.sourceVersionNumber()
                        )
                );
                final DownloadedSourceScope incScopeRef = activeSourceScope;
                HybridHlsAudioPackagingCoordinator.SourceStabilityCheck incStabilityCheck =
                        incScopeRef.requiresPostEncodeStabilityCheck()
                                ? incScopeRef::verifySourceUnchanged
                                : HybridHlsAudioPackagingCoordinator.SourceStabilityCheck.NO_OP;

                List<ResolvedAudioTarget> preAudioTargets = collectAuthoritativeAudioTargets(lease.assetId(), lease.jobId());
                boolean allAudioReadyOnPriorPkg = areAllAudioTargetsBoundToVideoPackage(
                        preAudioTargets, lease.expectedActiveVideoPackageId()
                );

                IncrementalHlsRenditionCoordinator.IncrementalPublicationOutcome outcome =
                        incrementalRenditionCoordinator.publishIncrementalAddition(
                                lease,
                                normalizedWorkerId,
                                incScopeRef.verifiedSha256(),
                                incScopeRef.sourceFile(),
                                incLeaseCheck,
                                incStabilityCheck,
                                progressTracker,
                                allAudioReadyOnPriorPkg,
                                audioTrackTargetProviders
                        );

                accumulatedCleanupFailure = combineFailures(
                        accumulatedCleanupFailure,
                        closeQuietlyRecordingFailure(activeSourceScope, "video source MP4 scope", lease)
                );
                activeSourceScope = null;
                videoPkg = outcome.activationResult().activeVideoPackage();

                if (outcome.activationResult().completedJobOrNull() != null) {
                    jobCommitted = true;
                    incrementalRenditionCoordinator.deleteLocalCheckpointAfterPublication(
                            lease.assetId(), lease.jobId(), lease.sourceVersionId()
                    );
                    notifyConsumersOfJobOutcome(
                            lease.assetId(),
                            lease.jobId(),
                            true,
                            preAudioTargets.stream().anyMatch(ResolvedAudioTarget::optional),
                            preAudioTargets.stream().anyMatch(ResolvedAudioTarget::optional),
                            null,
                            false,
                            null,
                            null
                    );
                    String summary = "Incremental immutable HLS publication verified READY: videoPkg=" + videoPkg.id()
                            + ", encoded=" + outcome.telemetry().encodedTiers()
                            + ", reused=" + outcome.telemetry().reusedTiers()
                            + ", reboundAudioTracks=" + outcome.activationResult().reboundAudioPackageCount();
                    return HlsPackagingAttemptOutcome.successHybrid(
                            lease,
                            outcome.activationResult().completedJobOrNull(),
                            summary,
                            accumulatedCleanupFailure
                    );
                }
            } else {
                // Canonical INITIAL_OR_FULL or EXPLICIT_DELIVERY_RECOVERY:
                // Always stage (or adopt on retry/reclaim) verified PROCESSING video candidate WITHOUT
                // prematurely activating it to READY or superseding any healthy prior package.
                HybridHlsAudioPackagingCoordinator.LeaseFencingCheck videoLeaseCheck = buildLeaseFencingCheck(
                        leaseGuard,
                        () -> retentionPolicy.isVideoLeaseStillAuthoritativelyHeld(
                                lease.assetId(),
                                lease.jobId(),
                                normalizedWorkerId,
                                lease.leaseGeneration(),
                                lease.sourceVersionNumber()
                        )
                );

                // F-08: Safe checkpoint-first retry — when authoritative DB MediaAssetVersion already has a
                // SERVER_COMPUTED SHA-256 and a matching local checkpoint exists on C:, attempt checkpoint
                // adoption first without unnecessarily re-reading/re-hashing the multi-GB MP4 on E:.
                boolean tryCheckpointFirst = videoSnapshot.expectedContentHash() != null
                        && videoSnapshot.contentHashStatus() == com.universe.media.domain.ContentHashStatus.SERVER_COMPUTED
                        && incrementalRenditionCoordinator.hasAdoptableLocalCheckpointForInitialJob(
                                lease, videoSnapshot.expectedContentHash()
                        );
                if (tryCheckpointFirst) {
                    try {
                        stagedVideoOutcome = incrementalRenditionCoordinator.stageOrAdoptInitialImmutableVideoOnly(
                                lease,
                                normalizedWorkerId,
                                videoSnapshot.expectedContentHash(),
                                null,
                                videoLeaseCheck,
                                HybridHlsAudioPackagingCoordinator.SourceStabilityCheck.NO_OP,
                                progressTracker,
                                audioTrackTargetProviders
                        );
                    } catch (IncrementalHlsRenditionCoordinator.LocalCheckpointFallbackToSourceRequiredException fallbackEx) {
                        log.info("Checkpoint-first retry for job [{}] fell back to source MP4 verification: {}",
                                lease.jobId(), fallbackEx.getMessage());
                        stagedVideoOutcome = null;
                    }
                }

                if (stagedVideoOutcome == null) {
                    activeSourceScope = videoSourceDownloadPort.downloadVerifiedSource(videoSnapshot);
                    validateDownloadedSourceScope(videoSnapshot, activeSourceScope);
                    attemptVerifiedVideoFileEvidence = activeSourceScope.physicalFileEvidence().orElse(null);

                    leaseGuard.ensureActive();
                    final DownloadedSourceScope videoScopeRef = activeSourceScope;
                    HybridHlsAudioPackagingCoordinator.SourceStabilityCheck videoStabilityCheck =
                            videoScopeRef.requiresPostEncodeStabilityCheck()
                                    ? videoScopeRef::verifySourceUnchanged
                                    : HybridHlsAudioPackagingCoordinator.SourceStabilityCheck.NO_OP;

                    stagedVideoOutcome = incrementalRenditionCoordinator.stageOrAdoptInitialImmutableVideoOnly(
                            lease,
                            normalizedWorkerId,
                            videoScopeRef.verifiedSha256(),
                            videoScopeRef.sourceFile(),
                            videoLeaseCheck,
                            videoStabilityCheck,
                            progressTracker,
                            audioTrackTargetProviders
                    );
                    accumulatedCleanupFailure = combineFailures(
                            accumulatedCleanupFailure,
                            closeQuietlyRecordingFailure(activeSourceScope, "video source MP4 scope", lease)
                    );
                    activeSourceScope = null;
                }
                videoPkg = stagedVideoOutcome.processingVideoPackage();
            }

            // Stage 2: Discover authoritative non-archived audio track targets and stage/verify AUDIO_ONLY packages
            leaseGuard.ensureActive();
            progressTracker.markProcessingAudio();
            List<ResolvedAudioTarget> audioTargets = collectAuthoritativeAudioTargets(lease.assetId(), lease.jobId());
            int packagedOrReusedAudioCount = 0;
            boolean hasOptionalDub = false;
            boolean optionalDubReady = false;
            String optionalDubFailureReason = null;

            Double referenceDuration = (videoPkg.durationSeconds() != null
                    && Double.isFinite(videoPkg.durationSeconds())
                    && videoPkg.durationSeconds() > 0.0)
                    ? videoPkg.durationSeconds()
                    : null;

            for (ResolvedAudioTarget target : audioTargets) {
                if (target.optional()) {
                    hasOptionalDub = true;
                }
                leaseGuard.ensureActive();
                try {
                    MediaAudioSourceSnapshot audioSnapshot = resolveAudioSourceSnapshotUseCase.resolveCurrentForDestination(
                            target.audioAssetId(),
                            target.destination()
                    );

                    if (stagedVideoOutcome != null) {
                        final UUID stagedTargetVideoPkgId = videoPkg.id();
                        Optional<TrackPackageRecord> resumableAudioOpt = trackPackagePort
                                .findProcessingPackagesByAssetAndSourceVersion(
                                        audioSnapshot.assetId(),
                                        audioSnapshot.sourceVersionId(),
                                        HlsPackageMode.AUDIO_ONLY,
                                        target.destination()
                                ).stream()
                                .filter(p -> stagedTargetVideoPkgId.equals(p.targetVideoPackageId())
                                        && p.verifiedAt() != null
                                        && p.entryManifestSha256() != null
                                        && p.segmentDurationSeconds() == lease.segmentDurationSeconds())
                                .findFirst();
                        if (resumableAudioOpt.isPresent()) {
                            TrackPackageRecord resumableAudio = resumableAudioOpt.get();
                            if (incrementalRenditionCoordinator.verifyStagedAudioRemoteManifest(resumableAudio)) {
                                stagedAudioCandidates.add(new CompleteVerifiedIncrementalHlsPublicationUseCase.StagedAudioCandidate(
                                        resumableAudio.id(),
                                        audioSnapshot.assetId(),
                                        audioSnapshot.sourceVersionId(),
                                        audioSnapshot.sourceVersionNumber(),
                                        target.destination(),
                                        resumableAudio
                                ));
                                packagedOrReusedAudioCount++;
                                if (target.optional()) {
                                    optionalDubReady = true;
                                }
                                continue;
                            }
                            incrementalRenditionCoordinator.abandonStagedAudioCandidate(
                                    audioSnapshot.assetId(),
                                    resumableAudio.id(),
                                    "Staged audio candidate manifest missing or mismatched on retry."
                            );
                        }
                    } else {
                        // Incremental addition follow-up where video is already READY and a missing audio track is added
                        Optional<TrackPackageRecord> existingAudioOpt = trackPackagePort.findReadyPackage(
                                audioSnapshot.assetId(),
                                audioSnapshot.sourceVersionNumber(),
                                HlsPackageMode.AUDIO_ONLY,
                                target.destination()
                        );
                        if (existingAudioOpt.isPresent()
                                && HlsPackagingRetentionPolicy.isCompatibleReadyAudioPackage(
                                        existingAudioOpt.get(),
                                        audioSnapshot.assetId(),
                                        audioSnapshot.sourceVersionId(),
                                        audioSnapshot.sourceVersionNumber(),
                                        target.destination(),
                                        videoPkg.id())) {
                            packagedOrReusedAudioCount++;
                            if (target.optional()) {
                                optionalDubReady = true;
                            }
                            continue;
                        }
                    }

                    leaseGuard.ensureActive();
                    activeSourceScope = audioSourceDownloadPort.downloadVerifiedAudioSource(
                            audioSnapshot,
                            attemptVerifiedVideoFileEvidence
                    );
                    validateDownloadedSourceScope(audioSnapshot.toDownloadMetadataSnapshot(), activeSourceScope);

                    leaseGuard.ensureActive();
                    HybridHlsAudioPackagingCoordinator.LeaseFencingCheck audioLeaseCheck = buildLeaseFencingCheck(
                            leaseGuard,
                            () -> retentionPolicy.isAudioLeaseAndSourceStillAuthoritativelyHeld(
                                    lease.assetId(),
                                    lease.jobId(),
                                    normalizedWorkerId,
                                    lease.leaseGeneration(),
                                    lease.sourceVersionNumber(),
                                    audioSnapshot.assetId(),
                                    audioSnapshot.sourceVersionNumber(),
                                    target.destination()
                            )
                    );

                    final UUID targetVideoPackageId = videoPkg.id();
                    final DownloadedSourceScope audioScopeRef = activeSourceScope;
                    final AtomicBoolean audioPostEncodeVerified = new AtomicBoolean(false);
                    final boolean stageAsProcessingCandidate = stagedVideoOutcome != null;
                    HybridHlsAudioPackagingCoordinator.ReadyTrackPackagePublisher audioPublisher = candidate -> {
                        if (audioScopeRef.requiresPostEncodeStabilityCheck() && !audioPostEncodeVerified.get()) {
                            audioScopeRef.verifySourceUnchanged();
                            audioPostEncodeVerified.set(true);
                        }
                        if (stageAsProcessingCandidate) {
                            return incrementalRenditionCoordinator.stageVerifiedCandidateAudioPackage(
                                    lease,
                                    normalizedWorkerId,
                                    targetVideoPackageId,
                                    audioSnapshot,
                                    target.destination(),
                                    candidate,
                                    audioTrackTargetProviders
                            );
                        }
                        return retentionPolicy.publishVerifiedAudioOnlyReadyPackage(
                                lease.assetId(),
                                lease.jobId(),
                                lease.packageId(),
                                normalizedWorkerId,
                                lease.leaseGeneration(),
                                lease.sourceVersionNumber(),
                                targetVideoPackageId,
                                audioSnapshot.assetId(),
                                audioSnapshot.sourceVersionId(),
                                audioSnapshot.sourceVersionNumber(),
                                target.destination(),
                                candidate,
                                audioTrackTargetProviders
                        );
                    };

                    HybridHlsAudioPackagingCoordinator.SourceStabilityCheck audioStabilityCheck =
                            audioScopeRef.requiresPostEncodeStabilityCheck()
                                    ? () -> {
                                        audioScopeRef.verifySourceUnchanged();
                                        audioPostEncodeVerified.set(true);
                                    }
                                    : HybridHlsAudioPackagingCoordinator.SourceStabilityCheck.NO_OP;

                    TrackPackageRecord audioPkg = audioPackagingCoordinator.packageAudioOnlyTrack(
                            audioSnapshot.assetId(),
                            audioSnapshot.sourceVersionId(),
                            audioSnapshot.sourceVersionNumber(),
                            audioScopeRef.sourceFile(),
                            target.destination(),
                            targetVideoPackageId,
                            0,
                            referenceDuration,
                            HlsLadderPlanner.DEFAULT_MAX_DURATION_DRIFT_SECONDS,
                            lease.segmentDurationSeconds(),
                            leaseToken,
                            audioLeaseCheck,
                            leaseGuard.uploadLifecycleObserver(),
                            audioPublisher,
                            audioStabilityCheck
                    );

                    if (!videoPkg.id().equals(audioPkg.targetVideoPackageId())) {
                        throw new IllegalStateException(
                                "Packaged AUDIO_ONLY record [" + audioPkg.id()
                                        + "] targetVideoPackageId mismatch: expected=" + videoPkg.id()
                                        + ", actual=" + audioPkg.targetVideoPackageId()
                        );
                    }
                    if (stageAsProcessingCandidate) {
                        stagedAudioCandidates.add(new CompleteVerifiedIncrementalHlsPublicationUseCase.StagedAudioCandidate(
                                audioPkg.id(),
                                audioSnapshot.assetId(),
                                audioSnapshot.sourceVersionId(),
                                audioSnapshot.sourceVersionNumber(),
                                target.destination(),
                                audioPkg
                        ));
                    }

                    accumulatedCleanupFailure = combineFailures(
                            accumulatedCleanupFailure,
                            closeQuietlyRecordingFailure(activeSourceScope, "audio source scope", lease)
                    );
                    activeSourceScope = null;
                    packagedOrReusedAudioCount++;
                    if (target.optional()) {
                        optionalDubReady = true;
                    }
                } catch (RuntimeException optionalFailure) {
                    Throwable dubCloseErr = closeQuietlyRecordingFailure(activeSourceScope, "optional audio source scope", lease);
                    activeSourceScope = null;
                    accumulatedCleanupFailure = combineFailures(accumulatedCleanupFailure, dubCloseErr);
                    if (!canIsolateOptionalAudioFailure(target, optionalFailure, leaseGuard)) {
                        throw optionalFailure;
                    }
                    optionalDubReady = false;
                    optionalDubFailureReason = optionalFailure.getMessage() != null && !optionalFailure.getMessage().isBlank()
                            ? optionalFailure.getMessage()
                            : optionalFailure.getClass().getSimpleName();
                    log.warn("Isolated optional PRIVATE audio packaging failure for hybrid job [{}], audioAsset [{}]: {}",
                            lease.jobId(), target.audioAssetId(), optionalDubFailureReason);
                }
            }

            // Stage 3: Single atomic video+audio+job cutover (staged path) or incremental job completion
            leaseGuard.ensureActive();
            progressTracker.markFinalizing();
            MediaVideoPackagingJob completedJob;
            if (stagedVideoOutcome != null) {
                HybridHlsAudioPackagingCoordinator.LeaseFencingCheck activationLeaseCheck = token ->
                        !leaseGuard.isCancelled() && leaseGuard.isLeaseConsideredLive();
                CompleteVerifiedIncrementalHlsPublicationUseCase.ActivationResult activation =
                        incrementalRenditionCoordinator.activateStagedVideoAndAudioAtomically(
                                lease,
                                normalizedWorkerId,
                                stagedVideoOutcome,
                                stagedAudioCandidates,
                                audioTrackTargetProviders,
                                leaseToken,
                                activationLeaseCheck
                        );
                videoPkg = activation.activeVideoPackage();
                completedJob = activation.completedJobOrNull();
            } else {
                completedJob = incrementalRenditionCoordinator.completeIncrementalJobAfterAudioReady(
                        lease,
                        normalizedWorkerId,
                        videoPkg.id(),
                        audioTrackTargetProviders
                );
            }
            jobCommitted = true;
            incrementalRenditionCoordinator.deleteLocalCheckpointAfterPublication(
                    lease.assetId(), lease.jobId(), lease.sourceVersionId()
            );

            notifyConsumersOfJobOutcome(
                    lease.assetId(),
                    lease.jobId(),
                    true,
                    hasOptionalDub,
                    optionalDubReady,
                    optionalDubFailureReason,
                    false,
                    null,
                    null
            );

            String summary = "Canonical immutable HLS packaging verified READY: videoPkg=" + videoPkg.id()
                    + ", audioTracks=" + packagedOrReusedAudioCount
                    + (hasOptionalDub && !optionalDubReady ? ", optionalDub=FAILED" : "");
            return HlsPackagingAttemptOutcome.successHybrid(
                    lease,
                    completedJob,
                    summary,
                    accumulatedCleanupFailure
            );
        } catch (RuntimeException failure) {
            Throwable closeErr = closeQuietlyRecordingFailure(activeSourceScope, "active source scope", lease);
            activeSourceScope = null;
            Throwable combinedCleanup = combineFailures(accumulatedCleanupFailure, closeErr);

            if (jobCommitted) {
                log.warn("Post-SUCCEEDED failure during local scope cleanup for hybrid job [{}]: {}",
                        lease.jobId(), failure.getMessage());
                throw failure;
            }

            if (isStaleOrCancelledFailure(failure, leaseGuard)) {
                return HlsPackagingAttemptOutcome.staleOrCancelled(
                        lease,
                        "STALE_OR_CANCELLED",
                        failure.getMessage() != null ? failure.getMessage() : "Packaging lease cancelled or stale.",
                        combinedCleanup
                );
            }

            HlsPackagingFailureClassifier.Classification classification =
                    HlsPackagingFailureClassifier.classify(failure, lease.attemptNumber(), artifactLimits);
            if (storageHealthGateOrNull != null) {
                if (HlsPackagingFailureClassifier.CATEGORY_STORAGE_AUTH_OR_CONFIG.equals(classification.category())) {
                    storageHealthGateOrNull.recordAuthorizationFailure(classification.errorReason());
                } else if (failure instanceof com.universe.media.application.exceptions.StorageException) {
                    storageHealthGateOrNull.recordTransientOutage(classification.errorReason());
                }
            }
            if (classification.outcomeStatus() == HlsPackagingOutcomeStatus.STALE_OR_CANCELLED) {
                return HlsPackagingAttemptOutcome.staleOrCancelled(
                        lease,
                        classification.category(),
                        classification.errorReason(),
                        combinedCleanup
                );
            }

            try {
                com.universe.media.domain.HlsPackagingProgressSnapshot finalProgress =
                        leaseGuard.latestProgress().orElse(null);
                MediaVideoPackagingJob updatedJob = failMediaVideoPackagingJobUseCase.execute(
                        lease.assetId(),
                        lease.jobId(),
                        normalizedWorkerId,
                        lease.leaseGeneration(),
                        MediaVideoPackagingMode.HYBRID,
                        classification.disposition(),
                        classification.errorReason(),
                        classification.retryBackoff(),
                        finalProgress
                );
                boolean retainForCredentialRetry =
                        HlsPackagingFailureClassifier.CATEGORY_STORAGE_AUTH_OR_CONFIG.equals(classification.category());
                if (updatedJob.getStatus() == MediaVideoPackagingJobStatus.FAILED) {
                    if (!retainForCredentialRetry) {
                        if (stagedVideoOutcome != null) {
                            incrementalRenditionCoordinator.abandonCandidatesOnPermanentJobFailure(
                                    lease.assetId(),
                                    stagedVideoOutcome.processingVideoPackage().id(),
                                    stagedVideoOutcome.reservationToken(),
                                    stagedAudioCandidates,
                                    classification.errorReason()
                            );
                        }
                        try {
                            incrementalRenditionCoordinator.abandonAllJobOwnedProcessingCandidates(
                                    lease.assetId(), lease.jobId(), classification.errorReason()
                            );
                        } catch (RuntimeException cleanupEx) {
                            log.warn("Could not abandon remaining job-owned PROCESSING candidates for job [{}]: {}",
                                    lease.jobId(), cleanupEx.getMessage());
                        }
                        if (failure instanceof UnsupportedHlsSourceMediaException) {
                            incrementalRenditionCoordinator.deleteLocalCheckpointAfterPublication(
                                    lease.assetId(), lease.jobId()
                            );
                        }
                    } else {
                        log.info("Retaining verified local HLS encode checkpoint and staging candidate metadata for job [{}] after storage auth/config error so owner retry skips re-encoding.",
                                lease.jobId());
                    }
                    notifyConsumersOfJobOutcome(
                            lease.assetId(),
                            lease.jobId(),
                            false,
                            false,
                            false,
                            null,
                            true,
                            classification.category(),
                            classification.errorReason()
                    );
                }
                return HlsPackagingAttemptOutcome.failure(
                        classification.outcomeStatus(),
                        lease,
                        updatedJob,
                        classification.category(),
                        classification.errorReason(),
                        combinedCleanup
                );
            } catch (StalePackagingLeaseException staleEx) {
                return HlsPackagingAttemptOutcome.staleOrCancelled(
                        lease,
                        "STALE_OR_CANCELLED",
                        staleEx.getMessage(),
                        combinedCleanup
                );
            }
        } finally {
            closeQuietlyRecordingFailure(activeSourceScope, "active source scope", lease);
        }
    }

    private boolean areAllAudioTargetsBoundToVideoPackage(
            List<ResolvedAudioTarget> audioTargets,
            UUID expectedVideoPackageId
    ) {
        if (expectedVideoPackageId == null) {
            return false;
        }
        for (ResolvedAudioTarget target : audioTargets) {
            try {
                MediaAudioSourceSnapshot snap = resolveAudioSourceSnapshotUseCase.resolveCurrentForDestination(
                        target.audioAssetId(),
                        target.destination()
                );
                Optional<TrackPackageRecord> audioOpt = trackPackagePort.findReadyPackage(
                        snap.assetId(),
                        snap.sourceVersionNumber(),
                        HlsPackageMode.AUDIO_ONLY,
                        target.destination()
                );
                if (audioOpt.isEmpty() || !HlsPackagingRetentionPolicy.isCompatibleReadyAudioPackage(
                        audioOpt.get(),
                        snap.assetId(),
                        snap.sourceVersionId(),
                        snap.sourceVersionNumber(),
                        target.destination(),
                        expectedVideoPackageId)) {
                    return false;
                }
            } catch (RuntimeException ex) {
                return false;
            }
        }
        return true;
    }

    private List<ResolvedAudioTarget> collectAuthoritativeAudioTargets(UUID videoAssetId, UUID jobId) {
        Map<String, ResolvedAudioTarget> deduplicated = new LinkedHashMap<>();
        for (MediaHlsAudioTrackTargetProvider provider : audioTrackTargetProviders) {
            List<AudioTrackPackagingTarget> targets = provider.findAudioTrackTargetsForJob(videoAssetId, jobId, null);
            if (targets == null) {
                continue;
            }
            for (AudioTrackPackagingTarget target : targets) {
                if (target == null) {
                    continue;
                }
                HlsStorageDestination dest = resolveDestinationForAccessMode(target.accessMode());
                String dedupKey = target.audioMediaAssetId() + ":" + dest.name();
                deduplicated.putIfAbsent(dedupKey, new ResolvedAudioTarget(target.audioMediaAssetId(), dest, target.optional()));
            }
        }
        List<ResolvedAudioTarget> ordered = new ArrayList<>(deduplicated.values());
        ordered.sort(Comparator.comparingInt(t -> t.destination() == HlsStorageDestination.PUBLIC_HLS ? 0 : 1));
        return List.copyOf(ordered);
    }

    private boolean canIsolateOptionalAudioFailure(
            ResolvedAudioTarget target,
            RuntimeException failure,
            HlsPackagingLeaseGuard leaseGuard
    ) {
        if (!target.optional() || target.destination() != HlsStorageDestination.PRIVATE_HLS) {
            return false;
        }
        if (isStaleOrCancelledFailure(failure, leaseGuard)) {
            return false;
        }
        if (failure instanceof org.springframework.transaction.TransactionException
                || failure instanceof org.springframework.dao.DataAccessException) {
            return false;
        }
        return true;
    }

    private void notifyConsumersOfJobOutcome(
            UUID videoAssetId,
            UUID jobId,
            boolean videoAndRequiredAudioReady,
            boolean hasOptionalDub,
            boolean optionalDubReady,
            String optionalDubFailureReason,
            boolean jobPermanentlyFailed,
            String failureCode,
            String failureReason
    ) {
        for (MediaHlsAudioTrackTargetProvider provider : audioTrackTargetProviders) {
            if (provider == null) {
                continue;
            }
            try {
                provider.onHybridJobPackagingOutcome(
                        videoAssetId,
                        jobId,
                        videoAndRequiredAudioReady,
                        hasOptionalDub,
                        optionalDubReady,
                        optionalDubFailureReason,
                        jobPermanentlyFailed,
                        failureCode,
                        failureReason
                );
            } catch (RuntimeException callbackEx) {
                log.warn("Consumer packaging outcome notification failed for video [{}] job [{}]: {}",
                        videoAssetId, jobId, callbackEx.getMessage());
            }
        }
    }

    public static HlsStorageDestination resolveDestinationForAccessMode(String accessMode) {
        String normalized = MediaHlsAudioTrackTargetProvider.normalizeAccessMode(accessMode);
        if ("PRIVATE".equals(normalized)) {
            return HlsStorageDestination.PRIVATE_HLS;
        }
        if ("PUBLIC".equals(normalized)) {
            return HlsStorageDestination.PUBLIC_HLS;
        }
        throw new IllegalArgumentException("Unsupported logical audio track accessMode: " + accessMode);
    }

    private static HybridHlsAudioPackagingCoordinator.LeaseFencingCheck buildLeaseFencingCheck(
            HlsPackagingLeaseGuard leaseGuard,
            BooleanSupplier authoritativeDbCheck
    ) {
        return new HybridHlsAudioPackagingCoordinator.LeaseFencingCheck() {
            @Override
            public boolean isLeaseStillHeld(String token) {
                return !leaseGuard.isCancelled()
                        && leaseGuard.isLeaseConsideredLive()
                        && authoritativeDbCheck.getAsBoolean();
            }

            @Override
            public boolean isLocalComputationCancelled(String token) {
                return leaseGuard.isCancelled()
                        || (!leaseGuard.isLeaseConsideredLive() && !leaseGuard.isLocalComputationAllowed());
            }

            @Override
            public boolean isRemoteUploadCancelled(String token) {
                return leaseGuard.isCancelled() || !leaseGuard.isLeaseConsideredLive();
            }
        };
    }

    private boolean isStaleOrCancelledFailure(RuntimeException failure, HlsPackagingLeaseGuard leaseGuard) {
        if (failure instanceof StalePackagingLeaseException
                || failure instanceof HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException
                || leaseGuard.isCancelled()
                || !leaseGuard.isLeaseConsideredLive()) {
            return true;
        }
        Throwable cursor = failure.getCause();
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            if (cursor instanceof StalePackagingLeaseException
                    || cursor instanceof HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private void validateClaimedLeaseDestinationAndIdentity(ClaimedVideoPackagingLease lease) {
        try {
            if (lease.storageProviderId() != null && !expectedOutputProviderId.equals(lease.storageProviderId())) {
                throw new IllegalArgumentException(
                        "Claimed storageProviderId mismatch: expected='" + expectedOutputProviderId.value()
                                + "', claimed='" + lease.storageProviderId().value() + "'."
                );
            }
            if (lease.storageBucketName() != null) {
                HlsPackageKeyValidator.validateTrustedDestination(
                        expectedOutputProviderId,
                        lease.storageBucketName(),
                        expectedPublicBucketName
                );
            }
            if (lease.basePrefix() != null && lease.packageUuid() != null && lease.masterManifestKey() != null) {
                HlsPackageKeyValidator.ParsedCanonicalPrefix parsed =
                        HlsPackageKeyValidator.validatePrefixMatchesIdentity(
                                lease.assetId(),
                                lease.sourceVersionNumber(),
                                lease.packageUuid(),
                                lease.basePrefix()
                        );
                if (!parsed.masterManifestKey().equals(lease.masterManifestKey())) {
                    throw new IllegalArgumentException(
                            "Claimed masterManifestKey mismatch: expected='" + parsed.masterManifestKey().value()
                                    + "', claimed='" + lease.masterManifestKey().value() + "'."
                    );
                }
            }
        } catch (IllegalArgumentException e) {
            throw new HlsPackagingOperationalException(e.getMessage(), e);
        }
    }

    private void validateResolvedVideoSnapshotMatchesLease(
            ClaimedVideoPackagingLease lease,
            MediaVideoSourceSnapshot snapshot
    ) {
        if (snapshot == null) {
            throw new IllegalStateException("ResolveMediaVideoSourceSnapshotUseCase returned null snapshot.");
        }
        if (!lease.assetId().equals(snapshot.assetId())
                || !lease.sourceVersionId().equals(snapshot.sourceVersionId())
                || lease.sourceVersionNumber() != snapshot.sourceVersionNumber()) {
            throw new IllegalStateException(
                    "Resolved source snapshot identity does not match claimed lease for asset ["
                            + lease.assetId() + "]."
            );
        }
    }

    private void validateDownloadedSourceScope(
            MediaVideoSourceSnapshot snapshot,
            DownloadedSourceScope sourceScope
    ) {
        if (sourceScope == null || sourceScope.isClosed() || sourceScope.sourceFile() == null) {
            throw new IllegalStateException("Source download port returned null, closed, or fileless scope.");
        }
        MediaVideoSourceSnapshot returnedSnapshot = sourceScope.snapshot();
        if (returnedSnapshot == null
                || !snapshot.assetId().equals(returnedSnapshot.assetId())
                || !snapshot.sourceVersionId().equals(returnedSnapshot.sourceVersionId())
                || snapshot.sourceVersionNumber() != returnedSnapshot.sourceVersionNumber()) {
            throw new IllegalStateException("Downloaded source scope identity mismatch against requested snapshot.");
        }
        if (sourceScope.verifiedSizeBytes() != snapshot.expectedSizeBytes()) {
            throw new IllegalStateException(
                    "Downloaded source byte count (" + sourceScope.verifiedSizeBytes()
                            + ") mismatches expected snapshot size (" + snapshot.expectedSizeBytes() + ")."
            );
        }
        if (!snapshot.expectedContentHash().equals(sourceScope.verifiedSha256())) {
            throw new IllegalStateException("Downloaded source digest mismatches expected snapshot SHA-256.");
        }
    }

    private Throwable closeQuietlyRecordingFailure(
            AutoCloseable resource,
            String label,
            ClaimedVideoPackagingLease lease
    ) {
        if (resource == null) {
            return null;
        }
        try {
            resource.close();
            return null;
        } catch (Throwable ex) {
            if (ex instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            log.warn("Failed closing {} for hybrid job [{}]: {}",
                    label, lease.jobId(), ex.getMessage());
            return ex;
        }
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

    private record ResolvedAudioTarget(UUID audioAssetId, HlsStorageDestination destination, boolean optional) {
    }
}
