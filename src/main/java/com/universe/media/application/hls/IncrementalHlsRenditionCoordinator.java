package com.universe.media.application.hls;

import com.universe.media.application.exceptions.HlsStorageAuthorizationException;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase.ActivationResult;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase.AudioDependencyLockSetChangedException;
import com.universe.media.application.hls.HlsMasterManifestComposer.VideoVariant;
import com.universe.media.application.hls.HlsRenditionOwnershipService.RenditionAttachmentSpec;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService.ReceiptProductionResult;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService.ReceiptProductionStatus;
import com.universe.media.application.ports.storage.HlsArtifactType;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort.HlsStorageCapabilityProbeResult;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RenditionObjectToUpload;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsIncrementalJobIntent;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy;
import com.universe.media.domain.HlsRenditionReusePolicy.MediaTimelineProof;
import com.universe.media.domain.HlsRenditionReusePolicy.RemoteVerificationReceipt;
import com.universe.media.domain.HlsRenditionReusePolicy.ReuseEvaluation;
import com.universe.media.domain.HlsRenditionReusePolicy.ReuseTarget;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaHlsVideoRendition.VerifiedRenditionEvidence;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.StorageKey;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore.AdoptedLocalCheckpoint;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore.CheckpointKeyInput;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore.CheckpointRenditionSpec;
import com.universe.media.infrastructure.hls.HlsLocalEncodeCheckpointStore.SealedCheckpointHandle;
import com.universe.media.infrastructure.hls.HlsMediaTimelineEvidenceExtractor;
import com.universe.media.infrastructure.hls.HlsMediaTimelineEvidenceExtractor.ExtractedRenditionMetadata;
import com.universe.media.infrastructure.hls.HlsPackagingProgressTracker;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine;
import com.universe.media.infrastructure.hls.LocalFfmpegHlsPackagingEngine.LocalHlsPackagingResult;
import com.universe.media.infrastructure.storage.r2hls.R2HlsDualDestinationStorageAdapter;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * Non-transactional orchestrator for:
 * <ol>
 *     <li>Initial immutable shared-rendition {@code VIDEO_ONLY} publication (allocating dedicated
 *     canonical {@code hls/r/...} or {@code objects/hls/renditions/...} prefixes from day 1).</li>
 *     <li>Incremental missing-tier-only HLS encoding, zero-copy video rendition reuse, bounded
 *     remote verification receipt production, multi-prefix master manifest composition, and
 *     fenced atomic package cutover with safe audio rebinding (MS08-VIDEO-OPTIMIZATION04B).</li>
 * </ol>
 *
 * <p>Strictly executes FFmpeg, local media verification, and remote object storage operations
 * OUTSIDE any active database transaction. Never silently re-encodes or copies compatible existing
 * renditions, and fails closed when reuse invariants or remote objects are unavailable.
 */
public class IncrementalHlsRenditionCoordinator {

    private static final Logger log = LoggerFactory.getLogger(IncrementalHlsRenditionCoordinator.class);
    private static final int MAX_RENDITIONS_JSON_LENGTH = 2000;
    private static final List<String> CANONICAL_TIER_ORDER = List.of("2160p", "1080p", "720p", "source");

    private final LocalFfmpegHlsPackagingEngine packagingEngine;
    private final HlsDualDestinationStoragePort storagePort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final MediaHlsVideoRenditionPort renditionPort;
    private final HlsRenditionRemoteVerificationService remoteVerificationService;
    private final CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase;
    private final ClockPort clockPort;
    private final HlsStorageKeyFormat storageKeyFormat;
    private final HlsLocalEncodeCheckpointStore checkpointStoreOrNull;
    private final HlsRenditionReusePolicy reusePolicy = new HlsRenditionReusePolicy();
    private final HlsMasterManifestComposer manifestComposer = new HlsMasterManifestComposer();

    public IncrementalHlsRenditionCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            HlsRenditionRemoteVerificationService remoteVerificationService,
            CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase,
            ClockPort clockPort
    ) {
        this(
                packagingEngine,
                storagePort,
                trackPackagePort,
                renditionPort,
                remoteVerificationService,
                publicationUseCase,
                clockPort,
                HlsStorageKeyFormat.V2,
                null
        );
    }

    public IncrementalHlsRenditionCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            HlsRenditionRemoteVerificationService remoteVerificationService,
            CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase,
            ClockPort clockPort,
            HlsStorageKeyFormat storageKeyFormat
    ) {
        this(
                packagingEngine,
                storagePort,
                trackPackagePort,
                renditionPort,
                remoteVerificationService,
                publicationUseCase,
                clockPort,
                storageKeyFormat,
                null
        );
    }

    public IncrementalHlsRenditionCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            HlsRenditionRemoteVerificationService remoteVerificationService,
            CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase,
            ClockPort clockPort,
            HlsStorageKeyFormat storageKeyFormat,
            HlsLocalEncodeCheckpointStore checkpointStoreOrNull
    ) {
        this.packagingEngine = Objects.requireNonNull(packagingEngine, "packagingEngine cannot be null.");
        this.storagePort = Objects.requireNonNull(storagePort, "storagePort cannot be null.");
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
        this.renditionPort = Objects.requireNonNull(renditionPort, "renditionPort cannot be null.");
        this.remoteVerificationService = Objects.requireNonNull(
                remoteVerificationService, "remoteVerificationService cannot be null."
        );
        this.publicationUseCase = Objects.requireNonNull(publicationUseCase, "publicationUseCase cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        if (storageKeyFormat == HlsStorageKeyFormat.V1) {
            throw new IllegalArgumentException(
                    "Legacy V1 HLS storage key format is retired for canonical immutable rendition writes; V2 is required."
            );
        }
        this.storageKeyFormat = HlsStorageKeyFormat.V2;
        this.checkpointStoreOrNull = checkpointStoreOrNull;
    }

    /**
     * Runs an isolated, non-delivery write/read/delete capability preflight against the configured
     * R2 HLS bucket(s) strictly outside any database transaction and BEFORE expensive FFmpeg work.
     */
    public void verifyStorageReadinessForJob(BooleanSupplier cancelCheck, HlsStorageDestination... destinations) {
        assertOutsideTransaction("verifyStorageReadinessForJob");
        HlsStorageDestination[] targets = (destinations != null && destinations.length > 0)
                ? destinations
                : new HlsStorageDestination[]{HlsStorageDestination.PUBLIC_HLS, HlsStorageDestination.PRIVATE_HLS};
        for (HlsStorageDestination dest : targets) {
            if (dest == null) {
                continue;
            }
            HlsStorageCapabilityProbeResult result = storagePort.verifyBucketWriteReadDeleteCapability(dest, cancelCheck);
            if (result == null || !result.isReady()) {
                String detail = result != null ? result.detail() : "Capability probe returned null.";
                String bucket = result != null ? result.bucketName() : storagePort.configuredBucketFor(dest);
                String diagKey = result != null ? result.diagnosticKey() : null;
                if (result != null && "STORAGE_AUTHORIZATION_OR_CONFIG_ERROR".equals(result.failureCategory())) {
                    throw new HlsStorageAuthorizationException(403, "AccessDenied", bucket, "PREFLIGHT", diagKey, detail);
                }
                throw new IllegalStateException("R2 storage preflight not ready for " + dest + " (" + bucket + "): " + detail);
            }
            if (!result.cleanupSucceeded()) {
                log.warn("R2 preflight probe passed write/read for {} ({}) but cleanup failed for key '{}': {}",
                        dest, result.bucketName(), result.diagnosticKey(), result.detail());
            }
        }
    }

    /**
     * Checks whether a valid, unexpired local checkpoint currently exists on scratch storage for this
     * job's asset and source version, enabling safe checkpoint-first retry without re-reading the
     * multi-GB original MP4 (F-08).
     */
    public boolean hasAdoptableLocalCheckpointForInitialJob(
            ClaimedVideoPackagingLease lease,
            ContentHash authoritativeSourceSha256
    ) {
        if (checkpointStoreOrNull == null || lease == null || authoritativeSourceSha256 == null) {
            return false;
        }
        return checkpointStoreOrNull.hasRetainedCheckpointForAssetVersion(
                lease.assetId(), lease.sourceVersionId()
        );
    }

    /**
     * Internal signal thrown strictly when a checkpoint-first retry attempt could not adopt a
     * verified local checkpoint (e.g. corrupted manifest or tier/profile mismatch) and the caller
     * must fall back to opening and verifying the original source MP4 for fresh encoding.
     */
    public static final class LocalCheckpointFallbackToSourceRequiredException extends RuntimeException {
        public LocalCheckpointFallbackToSourceRequiredException(String message) {
            super(message);
        }
    }

    public int deleteLocalCheckpointAfterPublication(UUID assetId, UUID jobId) {
        return deleteLocalCheckpointAfterPublication(assetId, jobId, null);
    }

    public int deleteLocalCheckpointAfterPublication(UUID assetId, UUID jobId, UUID sourceVersionId) {
        if (checkpointStoreOrNull == null) {
            return 0;
        }
        int deleted = checkpointStoreOrNull.deleteCheckpointsForJob(assetId, jobId);
        if (sourceVersionId != null) {
            deleted += checkpointStoreOrNull.deleteCheckpointsForAssetAndSourceVersion(assetId, sourceVersionId);
        }
        return deleted;
    }

    public int deleteLocalCheckpointForKey(CheckpointKeyInput keyInput) {
        if (checkpointStoreOrNull == null || keyInput == null) {
            return 0;
        }
        return checkpointStoreOrNull.deleteCheckpointsForKey(keyInput);
    }

    public int deleteObsoleteSourceVersionCheckpoints(UUID assetId, UUID currentSourceVersionId) {
        if (checkpointStoreOrNull == null) {
            return 0;
        }
        return checkpointStoreOrNull.deleteObsoleteSourceVersionCheckpoints(assetId, currentSourceVersionId);
    }

    /**
     * Controlled fail-closed domain/operational rejection when an incremental reuse precondition
     * fails (e.g., missing R2 objects, expired receipt, incompatible profile/timeline). Never falls
     * back to a silent full rebuild.
     */
    public static final class IncrementalRenditionReuseBlockedException extends RuntimeException {
        private final String reasonCode;
        private final boolean explicitDeliveryRecoveryRequired;

        public IncrementalRenditionReuseBlockedException(
                String reasonCode,
                boolean explicitDeliveryRecoveryRequired,
                String message
        ) {
            super(message);
            this.reasonCode = Objects.requireNonNull(reasonCode, "reasonCode cannot be null.");
            this.explicitDeliveryRecoveryRequired = explicitDeliveryRecoveryRequired;
        }

        public String reasonCode() {
            return reasonCode;
        }

        public boolean explicitDeliveryRecoveryRequired() {
            return explicitDeliveryRecoveryRequired;
        }
    }

    public record IncrementalPublicationTelemetry(
            List<String> ffmpegCommand,
            List<String> encodedTiers,
            List<String> reusedTiers,
            int putRequestCount,
            int copyRequestCount,
            int deleteRequestCount,
            int listRequestCount,
            int getRequestCount,
            long newlyUploadedRenditionBytes,
            long reusedPhysicalRenditionBytes,
            long manifestUploadedBytes,
            String candidateMasterManifestText,
            Map<String, String> renditionPrefixesByTier
    ) {
    }

    public record IncrementalPublicationOutcome(
            ActivationResult activationResult,
            List<MediaHlsVideoRendition> activeRenditions,
            IncrementalPublicationTelemetry telemetry
    ) {
    }

    public record StagedVideoCandidateOutcome(
            TrackPackageRecord processingVideoPackage,
            TrackPackageRecord verifiedReadyState,
            List<MediaHlsVideoRendition> verifiedRenditions,
            List<RenditionAttachmentSpec> attachments,
            Map<UUID, RemoteVerificationReceipt> verifiedReceipts,
            String reservationToken,
            boolean adoptedExistingCandidate
    ) {
    }

    public static String buildJobReservationPrefix(UUID jobId) {
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        return "job:" + jobId + ":g";
    }

    public static String buildJobLeaseReservationToken(UUID jobId, long leaseGeneration) {
        String token = buildJobReservationPrefix(jobId) + leaseGeneration;
        if (token.length() > 64) {
            throw new IllegalStateException("Job lease reservation token exceeds 64 chars: " + token);
        }
        return token;
    }

    /**
     * Stages (or safely adopts on retry/reclaim) a verified {@code PROCESSING} immutable
     * {@code VIDEO_ONLY} candidate package WITHOUT exposing it as {@code READY}.
     *
     * <p>Guarantees:
     * <ul>
     *     <li>On retry or worker lease reclaim, checks for a verified {@code PROCESSING} candidate
     *         owned by THIS exact {@code jobId}, remotely verifies its {@code master.m3u8} AND every
     *         referenced rendition via {@link HlsRenditionRemoteVerificationService}, and rotates
     *         {@code IN_PROGRESS_PUBLICATION} reservation ownership to the new lease generation so
     *         stale workers are fenced out and verified 4K video is NEVER re-encoded.</li>
     *     <li>If any candidate object is missing or corrupted remotely, marks the rendition
     *         {@code MISSING_UNVERIFIED}, abandons the broken candidate cleanly, and fails closed
     *         without silent reuse.</li>
     *     <li>Otherwise encodes, uploads, verifies, and seals a new {@code PROCESSING} candidate
     *         while leaving any existing {@code READY} package untouched for viewers.</li>
     * </ul>
     */
    public StagedVideoCandidateOutcome stageOrAdoptInitialImmutableVideoOnly(
            ClaimedVideoPackagingLease lease,
            String workerId,
            ContentHash verifiedSourceSha256,
            Path localVideoSourcePath,
            HybridHlsAudioPackagingCoordinator.LeaseFencingCheck leaseCheck,
            HybridHlsAudioPackagingCoordinator.SourceStabilityCheck sourceStabilityCheck,
            HlsPackagingProgressTracker progressTracker,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        assertOutsideTransaction("stageOrAdoptInitialImmutableVideoOnly");
        Objects.requireNonNull(lease, "lease cannot be null.");
        Objects.requireNonNull(verifiedSourceSha256, "verifiedSourceSha256 cannot be null.");

        String leaseToken = workerId.trim() + ":" + lease.jobId() + ":g" + lease.leaseGeneration();
        requireLeaseHeld(leaseToken, leaseCheck);

        HlsRequestedRenditions requestedRenditions =
                HlsRequestedRenditions.fromCanonicalCsvOrNull(lease.requestedRenditions());
        HlsEncodingProfile effectiveProfile = HlsEncodingProfile.effectiveOrLegacyDefault(lease.effectiveEncodingProfile());
        int effectiveSegDur = lease.segmentDurationSeconds();
        String effectivePreset = lease.effectiveX264Preset() != null
                ? lease.effectiveX264Preset()
                : effectiveProfile.resolveX264Preset("veryfast");
        String jobTokenPrefix = buildJobReservationPrefix(lease.jobId());
        String reservationToken = buildJobLeaseReservationToken(lease.jobId(), lease.leaseGeneration());
        BooleanSupplier localEncodeCancelCheck =
                () -> leaseCheck != null && leaseCheck.isLocalComputationCancelled(leaseToken);
        BooleanSupplier remoteUploadCancelCheck =
                () -> leaseCheck != null && leaseCheck.isRemoteUploadCancelled(leaseToken);

        // 1. Attempt safe adoption of an already-verified PROCESSING candidate owned by THIS exact jobId!
        Optional<TrackPackageRecord> resumableOpt = findResumableVerifiedVideoCandidate(
                lease, requestedRenditions, effectiveProfile, effectiveSegDur, effectivePreset
        );
        if (resumableOpt.isPresent()) {
            TrackPackageRecord candidate = resumableOpt.get();
            if (progressTracker != null) {
                progressTracker.markVerifyingVideo(true);
            }
            return verifyAndAdoptResumableVideoCandidate(
                    lease, workerId, verifiedSourceSha256, candidate,
                    requestedRenditions, effectiveProfile, effectiveSegDur, effectivePreset,
                    jobTokenPrefix, reservationToken, leaseToken, leaseCheck, remoteUploadCancelCheck, audioTrackTargetProviders
            );
        }

        // 2. Encode, upload, verify, and seal a fresh PROCESSING candidate (without activating to READY!)
        String bucket = storagePort.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS);
        UUID candidatePkgId = UUID.randomUUID();
        UUID candidatePkgUuid = UUID.randomUUID();
        StorageKey packagePrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, lease.assetId(), lease.sourceVersionNumber(), candidatePkgUuid, storageKeyFormat
        );
        StorageKey masterManifestKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                HlsPackageMode.VIDEO_ONLY, packagePrefix, "master.m3u8"
        );

        List<UUID> createdStagingRenditionIds = new ArrayList<>();
        boolean candidatePackageStaged = false;
        boolean candidateSealed = false;
        boolean checkpointRetained = false;
        List<String> requestedTierLabels = requestedRenditions != null
                ? requestedRenditions.tiers().stream().map(com.universe.media.domain.HlsVideoRenditionTier::id).toList()
                : List.of();
        CheckpointKeyInput checkpointKeyInput = new CheckpointKeyInput(
                lease.assetId(),
                lease.sourceVersionId(),
                lease.sourceVersionNumber(),
                verifiedSourceSha256,
                effectiveProfile,
                effectivePreset,
                effectiveSegDur,
                requestedTierLabels,
                storageKeyFormat
        );

        try {
            Instant stageNow = clockPort.now();
            TrackPackageRecord processingPkg = buildProcessingCandidateRecord(
                    candidatePkgId, lease, candidatePkgUuid, bucket, packagePrefix, masterManifestKey,
                    effectiveProfile, effectiveSegDur, effectivePreset, stageNow
            );
            publicationUseCase.stageCandidatePackageAndProtectReusableRenditions(
                    lease.assetId(),
                    lease.jobId(),
                    lease.packageId(),
                    workerId,
                    lease.leaseGeneration(),
                    lease.sourceVersionId(),
                    lease.sourceVersionNumber(),
                    processingPkg,
                    List.of(),
                    reservationToken,
                    audioTrackTargetProviders
            );
            candidatePackageStaged = true;

            List<MediaHlsVideoRendition> verifiedRenditions = new ArrayList<>();
            double verifiedDurationSeconds;

            Optional<AdoptedLocalCheckpoint> adoptedOpt = checkpointStoreOrNull != null
                    ? checkpointStoreOrNull.tryAcquireVerifiedCheckpoint(checkpointKeyInput)
                    : Optional.empty();
            if (adoptedOpt.isPresent()) {
                try (AdoptedLocalCheckpoint adopted = adoptedOpt.get()) {
                    checkpointRetained = true;
                    verifiedDurationSeconds = adopted.durationSeconds();
                    List<String> adoptedTiers = adopted.renditions().stream()
                            .map(spec -> spec.metadata().qualityTier())
                            .toList();
                    if (progressTracker != null) {
                        progressTracker.markRetryingUploadFromCheckpoint(verifiedDurationSeconds, adoptedTiers);
                    }
                    log.info("Adopted verified local HLS encode checkpoint key={} tiers={} (skipping FFmpeg video encode for job [{}]).",
                            adopted.checkpointKey().substring(0, 12), adoptedTiers, lease.jobId());
                    uploadCheckpointSpecs(
                            lease,
                            workerId,
                            verifiedSourceSha256,
                            bucket,
                            effectiveProfile,
                            effectivePreset,
                            effectiveSegDur,
                            adopted.renditions(),
                            remoteUploadCancelCheck,
                            progressTracker,
                            createdStagingRenditionIds,
                            verifiedRenditions
                    );
                }
            } else {
                if (localVideoSourcePath == null) {
                    cleanupFailedAttempt(
                            lease.assetId(),
                            candidatePackageStaged ? candidatePkgId : null,
                            reservationToken,
                            createdStagingRenditionIds,
                            "Checkpoint-first retry could not adopt local checkpoint; falling back to source MP4."
                    );
                    throw new LocalCheckpointFallbackToSourceRequiredException(
                            "No valid local encode checkpoint adopted for job [" + lease.jobId() + "]; source MP4 required."
                    );
                }
                try (LocalHlsPackagingResult local = packagingEngine.packageVideoOnlySource(
                        localVideoSourcePath,
                        effectiveSegDur,
                        HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                        HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                        requestedRenditions,
                        storageKeyFormat,
                        progressTracker,
                        localEncodeCancelCheck,
                        effectiveProfile,
                        effectivePreset
                )) {
                    if (localEncodeCancelCheck.getAsBoolean()) {
                        throw new HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException(
                                "Local encode cancelled or offline grace exceeded: " + leaseToken
                        );
                    }
                    if (sourceStabilityCheck != null) {
                        sourceStabilityCheck.verifySourceUnchanged();
                    }
                    verifiedDurationSeconds = local.probedSource().durationSeconds();

                    List<ExtractedRenditionMetadata> extractedList = new ArrayList<>();
                    for (HlsLadderPlanner.VideoTierSpec tierSpec : local.plan().videoTiers()) {
                        if (localEncodeCancelCheck.getAsBoolean()) {
                            throw new HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException(
                                    "Local encode cancelled before checkpoint extraction: " + leaseToken
                            );
                        }
                        Path tierDir = resolveTierDirectory(local.packageRoot(), tierSpec.label(), storageKeyFormat);
                        extractedList.add(HlsMediaTimelineEvidenceExtractor.extractFromVerifiedTierDirectory(
                                tierDir,
                                tierSpec,
                                local.probedSource(),
                                local.plan().encodingProfile(),
                                packagingEngine.sourceProbe()
                        ));
                    }

                    // Seal verified local output independently of DB connectivity BEFORE checking authoritative
                    // remote/DB lease so completed FFmpeg work survives temporary DB unavailability on C:.
                    List<CheckpointRenditionSpec> specsToUpload;
                    if (checkpointStoreOrNull != null) {
                        SealedCheckpointHandle sealedHandle = checkpointStoreOrNull.sealCheckpoint(
                                checkpointKeyInput,
                                lease.jobId(),
                                verifiedDurationSeconds,
                                extractedList,
                                local
                        );
                        checkpointRetained = sealedHandle.persistedDurably();
                        specsToUpload = sealedHandle.renditions();
                        List<String> sealedTiers = specsToUpload.stream()
                                .map(spec -> spec.metadata().qualityTier())
                                .toList();
                        if (progressTracker != null) {
                            if (checkpointRetained) {
                                progressTracker.markEncodeCompleteAwaitingUpload(verifiedDurationSeconds, sealedTiers);
                            } else {
                                progressTracker.markUploadingVideo();
                            }
                        }
                    } else {
                        specsToUpload = extractedList.stream()
                                .map(ext -> new CheckpointRenditionSpec(UUID.randomUUID(), UUID.randomUUID(), ext.qualityTier(), ext))
                                .toList();
                    }

                    // Authoritative DB + live lease boundary strictly enforced BEFORE any R2 upload or staging DB mutation!
                    requireLeaseHeld(leaseToken, leaseCheck);

                    uploadCheckpointSpecs(
                            lease,
                            workerId,
                            verifiedSourceSha256,
                            bucket,
                            local.plan().encodingProfile(),
                            local.plan().effectiveX264Preset() != null ? local.plan().effectiveX264Preset() : effectivePreset,
                            local.plan().segmentDurationSeconds(),
                            specsToUpload,
                            remoteUploadCancelCheck,
                            progressTracker,
                            createdStagingRenditionIds,
                            verifiedRenditions
                    );
                }
            }

            verifiedRenditions.sort(Comparator.comparingInt(r -> tierRank(r.getQualityTier())));
            String masterManifestText = composeMasterManifestForSharedRenditions(
                    packagePrefix.value(), verifiedRenditions, true
            );
            byte[] masterBytes = masterManifestText.getBytes(StandardCharsets.UTF_8);
            ContentHash masterSha256 = sha256Bytes(masterBytes);

            // Authoritative lease fencing strictly enforced immediately BEFORE publishing master.m3u8 to R2 (Phase C3)
            requireLeaseHeld(leaseToken, leaseCheck);

            storagePort.putImmutablePublicTextArtifact(
                    masterManifestKey,
                    masterBytes,
                    HlsPackageKeyValidator.MIME_HLS_PLAYLIST,
                    R2HlsDualDestinationStorageAdapter.PUBLIC_IMMUTABLE_CACHE_CONTROL
            );

            if (progressTracker != null) {
                progressTracker.markVerifyingVideo(true);
            }
            RemoteObjectDigestResult masterVerify = storagePort.inspectRemoteObjectDigest(
                    HlsStorageDestination.PUBLIC_HLS, bucket, masterManifestKey, masterSha256
            );
            if (!masterVerify.present() || !masterSha256.equals(masterVerify.observedSha256())) {
                throw new IllegalStateException(
                        "Uploaded shared VIDEO_ONLY master.m3u8 failed remote digest verification: "
                                + masterVerify.diagnosticDetail()
                );
            }

            String renditionsJson = buildSharedRenditionsJson(
                    effectiveProfile, effectiveSegDur, effectivePreset, verifiedRenditions
            );
            int logicalObjectCount = 1 + verifiedRenditions.stream()
                    .mapToInt(r -> r.getObjectCount() != null ? r.getObjectCount() : 0)
                    .sum();
            Instant verifiedNow = clockPort.now();
            String artifactsJson = buildSharedPackageArtifactsJson(
                    lease.jobId(), masterManifestKey.value(), masterBytes.length, masterSha256.value(), verifiedRenditions
            );
            TrackPackageRecord verifiedProcessingState = new TrackPackageRecord(
                    candidatePkgId,
                    lease.assetId(),
                    lease.sourceVersionId(),
                    lease.sourceVersionNumber(),
                    candidatePkgUuid,
                    HlsPackageMode.VIDEO_ONLY,
                    HlsStorageDestination.PUBLIC_HLS,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID.value(),
                    bucket,
                    packagePrefix.value(),
                    masterManifestKey.value(),
                    masterSha256.value(),
                    null,
                    effectiveSegDur,
                    verifiedDurationSeconds,
                    null,
                    null,
                    renditionsJson,
                    artifactsJson,
                    masterBytes.length,
                    logicalObjectCount,
                    "PROCESSING",
                    stageNow,
                    verifiedNow,
                    null,
                    effectiveProfile.id(),
                    effectivePreset,
                    HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS,
                    null
            );
            TrackPackageRecord verifiedReadyState = new TrackPackageRecord(
                    candidatePkgId,
                    lease.assetId(),
                    lease.sourceVersionId(),
                    lease.sourceVersionNumber(),
                    candidatePkgUuid,
                    HlsPackageMode.VIDEO_ONLY,
                    HlsStorageDestination.PUBLIC_HLS,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID.value(),
                    bucket,
                    packagePrefix.value(),
                    masterManifestKey.value(),
                    masterSha256.value(),
                    null,
                    effectiveSegDur,
                    verifiedDurationSeconds,
                    null,
                    null,
                    renditionsJson,
                    artifactsJson,
                    masterBytes.length,
                    logicalObjectCount,
                    "READY",
                    stageNow,
                    verifiedNow,
                    verifiedNow,
                    effectiveProfile.id(),
                    effectivePreset,
                    HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS,
                    null
            );

            List<RenditionAttachmentSpec> attachments = buildSortedAttachmentSpecs(verifiedRenditions);
            TrackPackageRecord sealed = publicationUseCase.sealVerifiedCandidateVideoPackage(
                    lease.assetId(),
                    lease.jobId(),
                    lease.packageId(),
                    workerId,
                    lease.leaseGeneration(),
                    lease.sourceVersionId(),
                    lease.sourceVersionNumber(),
                    candidatePkgId,
                    verifiedProcessingState,
                    attachments,
                    reservationToken,
                    audioTrackTargetProviders
            );
            candidateSealed = true;

            return new StagedVideoCandidateOutcome(
                    sealed,
                    verifiedReadyState,
                    List.copyOf(verifiedRenditions),
                    attachments,
                    Map.of(),
                    reservationToken,
                    false
            );
        } catch (HlsLadderPlanner.UnsupportedHlsSourceException ex) {
            deleteLocalCheckpointForKey(checkpointKeyInput);
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, createdStagingRenditionIds, ex.getMessage());
            throw new UnsupportedHlsSourceMediaException("Unsupported VIDEO_ONLY HLS source: " + ex.getMessage(), ex);
        } catch (IOException ex) {
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, checkpointRetained ? List.of() : createdStagingRenditionIds, ex.getMessage());
            if (checkpointRetained && progressTracker != null) {
                progressTracker.markUploadFailedCheckpointRetained(null);
            }
            throw new HlsLocalPackagingException("Staged immutable HLS packaging failed: " + ex.getMessage(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, checkpointRetained ? List.of() : createdStagingRenditionIds, ex.getMessage());
            throw new HlsLocalPackagingException("Staged immutable HLS packaging interrupted.", ex);
        } catch (TimeoutException ex) {
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, checkpointRetained ? List.of() : createdStagingRenditionIds, ex.getMessage());
            throw new HlsLocalPackagingException("Staged immutable HLS packaging timed out.", ex);
        } catch (RuntimeException ex) {
            if (!candidateSealed) {
                if (checkpointRetained && progressTracker != null) {
                    progressTracker.markUploadFailedCheckpointRetained(null);
                }
                cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                        reservationToken, checkpointRetained ? List.of() : createdStagingRenditionIds, ex.getMessage());
            }
            throw ex;
        }
    }

    public TrackPackageRecord stageVerifiedCandidateAudioPackage(
            ClaimedVideoPackagingLease lease,
            String workerId,
            UUID targetProcessingVideoPackageId,
            MediaAudioSourceSnapshot audioSnapshot,
            HlsStorageDestination destination,
            TrackPackageRecord candidateAudioRecord,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        assertOutsideTransaction("stageVerifiedCandidateAudioPackage");
        return publicationUseCase.stageVerifiedCandidateAudioPackage(
                lease.assetId(),
                lease.jobId(),
                lease.packageId(),
                workerId,
                lease.leaseGeneration(),
                lease.sourceVersionId(),
                lease.sourceVersionNumber(),
                targetProcessingVideoPackageId,
                audioSnapshot.assetId(),
                audioSnapshot.sourceVersionId(),
                audioSnapshot.sourceVersionNumber(),
                destination,
                candidateAudioRecord,
                audioTrackTargetProviders
        );
    }

    public boolean verifyStagedAudioRemoteManifest(TrackPackageRecord stagedAudio) {
        if (stagedAudio == null || stagedAudio.entryManifestKey() == null || stagedAudio.entryManifestSha256() == null) {
            return false;
        }
        ContentHash expectedSha = ContentHash.of(stagedAudio.entryManifestSha256());
        RemoteObjectDigestResult check = storagePort.inspectRemoteObjectDigest(
                stagedAudio.destination(),
                stagedAudio.storageBucketName(),
                StorageKey.of(stagedAudio.entryManifestKey()),
                expectedSha
        );
        return check.present() && expectedSha.equals(check.observedSha256());
    }

    public void abandonStagedAudioCandidate(UUID audioAssetId, UUID audioPackageId, String reason) {
        publicationUseCase.abandonStagedAudioCandidate(audioAssetId, audioPackageId, reason);
    }

    public void abandonCandidatesOnPermanentJobFailure(
            UUID videoAssetId,
            UUID candidateVideoPkgId,
            String reservationToken,
            List<CompleteVerifiedIncrementalHlsPublicationUseCase.StagedAudioCandidate> stagedAudios,
            String reason
    ) {
        if (candidateVideoPkgId != null && reservationToken != null) {
            try {
                publicationUseCase.releaseFailedCandidateAttempt(videoAssetId, candidateVideoPkgId, reservationToken, reason);
            } catch (RuntimeException ex) {
                log.warn("Could not release failed candidate video [{}] on permanent failure: {}",
                        candidateVideoPkgId, ex.getMessage());
            }
        }
        if (stagedAudios != null) {
            for (var aud : stagedAudios) {
                try {
                    publicationUseCase.abandonStagedAudioCandidate(aud.audioAssetId(), aud.audioPackageId(), reason);
                } catch (RuntimeException ex) {
                    log.warn("Could not abandon staged audio [{}] on permanent failure: {}",
                            aud.audioPackageId(), ex.getMessage());
                }
            }
        }
    }

    public void abandonAllJobOwnedProcessingCandidates(UUID videoAssetId, UUID jobId, String reason) {
        publicationUseCase.abandonJobOwnedProcessingCandidates(videoAssetId, jobId, null, reason);
    }

    public ActivationResult activateStagedVideoAndAudioAtomically(
            ClaimedVideoPackagingLease lease,
            String workerId,
            StagedVideoCandidateOutcome stagedVideo,
            List<CompleteVerifiedIncrementalHlsPublicationUseCase.StagedAudioCandidate> stagedAudios,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        return activateStagedVideoAndAudioAtomically(
                lease, workerId, stagedVideo, stagedAudios, audioTrackTargetProviders, null, null
        );
    }

    public ActivationResult activateStagedVideoAndAudioAtomically(
            ClaimedVideoPackagingLease lease,
            String workerId,
            StagedVideoCandidateOutcome stagedVideo,
            List<CompleteVerifiedIncrementalHlsPublicationUseCase.StagedAudioCandidate> stagedAudios,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            String leaseToken,
            HybridHlsAudioPackagingCoordinator.LeaseFencingCheck leaseCheck
    ) {
        assertOutsideTransaction("activateStagedVideoAndAudioAtomically");
        String effectiveLeaseToken = (leaseToken != null && !leaseToken.isBlank())
                ? leaseToken
                : (workerId.trim() + ":" + lease.jobId() + ":g" + lease.leaseGeneration());
        BooleanSupplier cancelCheck = () -> leaseCheck != null && leaseCheck.isRemoteUploadCancelled(effectiveLeaseToken);

        Map<String, MediaHlsVideoRendition> verifiedByTier = new LinkedHashMap<>();
        for (MediaHlsVideoRendition r : stagedVideo.verifiedRenditions()) {
            verifiedByTier.put(r.getQualityTier(), r);
        }
        Map<UUID, RemoteVerificationReceipt> activeReceipts = new LinkedHashMap<>(stagedVideo.verifiedReceipts());

        if (!activeReceipts.isEmpty()) {
            refreshReusedReceiptsIfNeeded(
                    verifiedByTier, activeReceipts, lease, effectiveLeaseToken, leaseCheck, cancelCheck,
                    new AtomicInteger(0), new AtomicInteger(0), false
            );
        }

        for (int receiptRetry = 0; receiptRetry <= 1; receiptRetry++) {
            try {
                final Map<UUID, RemoteVerificationReceipt> receiptsSnapshot = Map.copyOf(activeReceipts);
                return CompleteVerifiedIncrementalHlsPublicationUseCase.executeWithBoundedLockRetry(
                        CompleteVerifiedIncrementalHlsPublicationUseCase.DEFAULT_MAX_DEADLOCK_RETRIES,
                        () -> publicationUseCase.activateStagedVideoAndAudioPackagesAtomically(
                                lease.assetId(),
                                lease.jobId(),
                                lease.packageId(),
                                workerId,
                                lease.leaseGeneration(),
                                lease.sourceVersionId(),
                                lease.sourceVersionNumber(),
                                lease.expectedActiveVideoPackageId(),
                                lease.expectedActiveVideoPackageVersion(),
                                stagedVideo.processingVideoPackage().id(),
                                stagedVideo.verifiedReadyState(),
                                stagedVideo.attachments(),
                                receiptsSnapshot,
                                stagedVideo.reservationToken(),
                                stagedAudios,
                                audioTrackTargetProviders
                        )
                );
            } catch (CompleteVerifiedIncrementalHlsPublicationUseCase.RemoteReceiptExpiredBeforeActivationException expired) {
                if (receiptRetry >= 1) {
                    throw new IncrementalRenditionReuseBlockedException(
                            "REMOTE_RECEIPT_EXPIRED",
                            false,
                            "Remote verification receipt expired repeatedly before staged activation: " + expired.getMessage()
                    );
                }
                requireLeaseHeld(effectiveLeaseToken, leaseCheck);
                refreshReusedReceiptsIfNeeded(
                        verifiedByTier, activeReceipts, lease, effectiveLeaseToken, leaseCheck, cancelCheck,
                        new AtomicInteger(0), new AtomicInteger(0), true
                );
            }
        }
        throw new IllegalStateException("Staged activation retry loop terminated unexpectedly.");
    }

    private Optional<TrackPackageRecord> findResumableVerifiedVideoCandidate(
            ClaimedVideoPackagingLease lease,
            HlsRequestedRenditions requestedRenditions,
            HlsEncodingProfile effectiveProfile,
            int effectiveSegDur,
            String effectivePreset
    ) {
        List<TrackPackageRecord> processingList = trackPackagePort.findProcessingPackagesByAssetAndSourceVersion(
                lease.assetId(),
                lease.sourceVersionId(),
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        String expectedJobMarker = "\"jobId\":\"" + lease.jobId() + "\"";
        for (TrackPackageRecord cand : processingList) {
            if (!"PROCESSING".equals(cand.status())) continue;
            if (cand.effectiveStorageLayout() != HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS) continue;
            if (cand.verifiedAt() == null || cand.entryManifestSha256() == null || cand.entryManifestSha256().isBlank()) {
                continue;
            }
            if (cand.artifactsManifestJson() == null || !cand.artifactsManifestJson().contains(expectedJobMarker)) {
                continue;
            }
            if (cand.sourceVersionNumber() != lease.sourceVersionNumber()) continue;
            if (!HlsPackagingRetentionPolicy.matchesEncodingProfileAndSegmentDuration(
                    cand, effectiveProfile, effectiveSegDur, effectivePreset)) {
                continue;
            }
            if (requestedRenditions != null) {
                List<String> actualTiers =
                        MediaHlsHybridPackagingContractService.extractReadyVideoRenditionIds(cand.renditionsJson());
                if (!requestedRenditions.matchesActualRenditionIds(actualTiers)) {
                    continue;
                }
            }
            return Optional.of(cand);
        }
        return Optional.empty();
    }

    private StagedVideoCandidateOutcome verifyAndAdoptResumableVideoCandidate(
            ClaimedVideoPackagingLease lease,
            String workerId,
            ContentHash verifiedSourceSha256,
            TrackPackageRecord candidate,
            HlsRequestedRenditions requestedRenditions,
            HlsEncodingProfile effectiveProfile,
            int effectiveSegDur,
            String effectivePreset,
            String jobTokenPrefix,
            String newReservationToken,
            String leaseToken,
            HybridHlsAudioPackagingCoordinator.LeaseFencingCheck leaseCheck,
            BooleanSupplier cancelCheck,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        requireLeaseHeld(leaseToken, leaseCheck);
        // 1. Remotely verify candidate's entry master.m3u8 digest strictly OUTSIDE any DB transaction
        ContentHash expectedMasterSha = ContentHash.of(candidate.entryManifestSha256());
        RemoteObjectDigestResult masterCheck = remoteVerificationService.inspectEntryManifestObject(
                HlsStorageDestination.PUBLIC_HLS,
                candidate.storageBucketName(),
                StorageKey.of(candidate.entryManifestKey()),
                expectedMasterSha
        );
        if (!masterCheck.present() || !expectedMasterSha.equals(masterCheck.observedSha256())) {
            publicationUseCase.abandonInvalidCandidateForActiveLease(
                    lease.assetId(), lease.jobId(), lease.packageId(), workerId, lease.leaseGeneration(),
                    lease.sourceVersionId(), lease.sourceVersionNumber(), candidate.id(),
                    jobTokenPrefix, newReservationToken,
                    "Candidate master.m3u8 missing or digest-mismatched on retry: " + masterCheck.diagnosticDetail()
            );
            throw new IncrementalRenditionReuseBlockedException(
                    "CANDIDATE_MASTER_MISSING_OR_MISMATCHED",
                    true,
                    "Staged candidate video package [" + candidate.id()
                            + "] master.m3u8 failed remote verification on retry (refusing silent reuse): "
                            + masterCheck.diagnosticDetail()
            );
        }

        // 2. Remotely verify EVERY rendition referenced by this candidate
        List<MediaHlsPackageRenditionRef> refs =
                renditionPort.findRefsByPackageIdOrderBySortOrderAsc(candidate.id());
        if (refs.isEmpty()) {
            publicationUseCase.abandonInvalidCandidateForActiveLease(
                    lease.assetId(), lease.jobId(), lease.packageId(), workerId, lease.leaseGeneration(),
                    lease.sourceVersionId(), lease.sourceVersionNumber(), candidate.id(),
                    jobTokenPrefix, newReservationToken,
                    "Candidate package has no rendition references."
            );
            throw new IncrementalRenditionReuseBlockedException(
                    "CANDIDATE_RENDITION_REFS_MISSING",
                    true,
                    "Staged candidate video package [" + candidate.id() + "] has no rendition references."
            );
        }

        List<MediaHlsVideoRendition> verifiedRenditions = new ArrayList<>(refs.size());
        Map<UUID, RemoteVerificationReceipt> receipts = new LinkedHashMap<>(refs.size());
        for (MediaHlsPackageRenditionRef ref : refs) {
            requireLeaseHeld(leaseToken, leaseCheck);
            MediaHlsVideoRendition hydrated = renditionPort.findById(ref.renditionId())
                    .orElseThrow(() -> new IncrementalRenditionReuseBlockedException(
                            "CANDIDATE_RENDITION_NOT_FOUND",
                            true,
                            "Candidate rendition [" + ref.renditionId() + "] no longer exists."
                    ));
            if (!verifiedSourceSha256.equals(hydrated.getSourceContentSha256())
                    || hydrated.getEncodingProfile() != effectiveProfile
                    || hydrated.getEffectiveSegmentDurationSeconds() != effectiveSegDur
                    || !Objects.equals(hydrated.getEffectiveX264Preset(), effectivePreset)) {
                publicationUseCase.abandonInvalidCandidateForActiveLease(
                        lease.assetId(), lease.jobId(), lease.packageId(), workerId, lease.leaseGeneration(),
                        lease.sourceVersionId(), lease.sourceVersionNumber(), candidate.id(),
                        jobTokenPrefix, newReservationToken,
                        "Candidate rendition metadata diverged from locked job contract."
                );
                throw new IncrementalRenditionReuseBlockedException(
                        "CANDIDATE_RENDITION_INCOMPATIBLE",
                        true,
                        "Staged candidate rendition [" + hydrated.getId() + "] metadata mismatches job contract."
                );
            }
            ReceiptProductionResult receiptRes = remoteVerificationService.produceReceipt(hydrated, false, cancelCheck);
            if (!receiptRes.isVerified()) {
                if (receiptRes.status() == ReceiptProductionStatus.MISSING_REMOTE_OBJECTS
                        || receiptRes.status() == ReceiptProductionStatus.CONTENT_OR_INVENTORY_MISMATCH) {
                    publicationUseCase.markRenditionMissingUnverified(
                            lease.assetId(),
                            hydrated.getId(),
                            "Remote verification failed for staged candidate on retry: " + receiptRes.detail()
                    );
                    publicationUseCase.abandonInvalidCandidateForActiveLease(
                            lease.assetId(), lease.jobId(), lease.packageId(), workerId, lease.leaseGeneration(),
                            lease.sourceVersionId(), lease.sourceVersionNumber(), candidate.id(),
                            jobTokenPrefix, newReservationToken,
                            "Candidate rendition missing or corrupted in remote storage: " + receiptRes.detail()
                    );
                    throw new IncrementalRenditionReuseBlockedException(
                            "CANDIDATE_REMOTE_OBJECTS_MISSING",
                            true,
                            "Staged candidate rendition [" + hydrated.getId() + "] (" + hydrated.getQualityTier()
                                    + ") failed remote verification on retry (refusing silent reuse): " + receiptRes.detail()
                    );
                }
                throw new IncrementalRenditionReuseBlockedException(
                        "REMOTE_VERIFICATION_FAILED_" + receiptRes.status().name(),
                        false,
                        "Transient remote verification failure for staged candidate rendition [" + hydrated.getId()
                                + "]: " + receiptRes.detail()
                );
            }
            verifiedRenditions.add(hydrated);
            receipts.put(hydrated.getId(), receiptRes.receipt());
        }

        if (requestedRenditions != null) {
            List<String> actualTiers = verifiedRenditions.stream().map(MediaHlsVideoRendition::getQualityTier).toList();
            if (!requestedRenditions.matchesActualRenditionIds(actualTiers)) {
                publicationUseCase.abandonInvalidCandidateForActiveLease(
                        lease.assetId(), lease.jobId(), lease.packageId(), workerId, lease.leaseGeneration(),
                        lease.sourceVersionId(), lease.sourceVersionNumber(), candidate.id(),
                        jobTokenPrefix, newReservationToken,
                        "Candidate renditions " + actualTiers + " do not match requested renditions."
                );
                throw new IncrementalRenditionReuseBlockedException(
                        "CANDIDATE_TIERS_MISMATCH",
                        true,
                        "Staged candidate renditions " + actualTiers + " mismatch requested renditions."
                );
            }
        }

        // 3. Adopt candidate under new lease generation's reservation token (fencing out prior stale workers!)
        Map<String, MediaHlsVideoRendition> byTier = new LinkedHashMap<>();
        for (MediaHlsVideoRendition r : verifiedRenditions) {
            byTier.put(r.getQualityTier(), r);
        }
        TrackPackageRecord adopted = null;
        for (int receiptRetry = 0; receiptRetry <= 1; receiptRetry++) {
            try {
                adopted = publicationUseCase.adoptVerifiedCandidateVideoPackageForLease(
                        lease.assetId(),
                        lease.jobId(),
                        lease.packageId(),
                        workerId,
                        lease.leaseGeneration(),
                        lease.sourceVersionId(),
                        lease.sourceVersionNumber(),
                        candidate.id(),
                        jobTokenPrefix,
                        newReservationToken,
                        receipts,
                        audioTrackTargetProviders
                );
                break;
            } catch (CompleteVerifiedIncrementalHlsPublicationUseCase.RemoteReceiptExpiredBeforeActivationException expired) {
                if (receiptRetry >= 1) {
                    throw new IncrementalRenditionReuseBlockedException(
                            "REMOTE_RECEIPT_EXPIRED",
                            false,
                            "Remote verification receipt expired repeatedly before candidate adoption: " + expired.getMessage()
                    );
                }
                requireLeaseHeld(leaseToken, leaseCheck);
                refreshReusedReceiptsIfNeeded(
                        byTier, receipts, lease, leaseToken, leaseCheck, cancelCheck,
                        new AtomicInteger(0), new AtomicInteger(0), true
                );
            }
        }
        verifiedRenditions.sort(Comparator.comparingInt(r -> tierRank(r.getQualityTier())));
        Instant readyNow = clockPort.now();
        TrackPackageRecord verifiedReadyState = new TrackPackageRecord(
                adopted.id(),
                adopted.assetId(),
                adopted.sourceVersionId(),
                adopted.sourceVersionNumber(),
                adopted.packageUuid(),
                adopted.packageMode(),
                adopted.destination(),
                adopted.storageProviderId(),
                adopted.storageBucketName(),
                adopted.basePrefix(),
                adopted.entryManifestKey(),
                adopted.entryManifestSha256(),
                null,
                adopted.segmentDurationSeconds(),
                adopted.durationSeconds(),
                null,
                null,
                adopted.renditionsJson(),
                adopted.artifactsManifestJson(),
                adopted.totalSizeBytes(),
                adopted.objectCount(),
                "READY",
                adopted.createdAt(),
                adopted.verifiedAt(),
                readyNow,
                adopted.encodingProfile(),
                adopted.effectiveX264Preset(),
                HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS,
                adopted.persistenceVersion()
        );
        return new StagedVideoCandidateOutcome(
                adopted,
                verifiedReadyState,
                List.copyOf(verifiedRenditions),
                buildSortedAttachmentSpecs(verifiedRenditions),
                Map.copyOf(receipts),
                newReservationToken,
                true
        );
    }

    /**
     * Initial immutable shared-rendition publication (and explicit delivery recovery when
     * {@code expectedActiveVideoPackageId != null}): encodes ONLY the selected renditions,
     * allocates dedicated canonical rendition prefixes from day 1, and activates atomically.
     */
    public IncrementalPublicationOutcome publishInitialImmutableVideoOnly(
            ClaimedVideoPackagingLease lease,
            String workerId,
            ContentHash verifiedSourceSha256,
            Path localVideoSourcePath,
            HybridHlsAudioPackagingCoordinator.LeaseFencingCheck leaseCheck,
            HybridHlsAudioPackagingCoordinator.SourceStabilityCheck sourceStabilityCheck,
            HlsPackagingProgressTracker progressTracker,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        assertOutsideTransaction("publishInitialImmutableVideoOnly");
        Objects.requireNonNull(lease, "lease cannot be null.");
        Objects.requireNonNull(verifiedSourceSha256, "verifiedSourceSha256 cannot be null.");

        String leaseToken = workerId.trim() + ":" + lease.jobId() + ":g" + lease.leaseGeneration();
        requireLeaseHeld(leaseToken, leaseCheck);

        HlsRequestedRenditions requestedRenditions =
                HlsRequestedRenditions.fromCanonicalCsvOrNull(lease.requestedRenditions());
        HlsEncodingProfile effectiveProfile = HlsEncodingProfile.effectiveOrLegacyDefault(lease.effectiveEncodingProfile());
        int effectiveSegDur = lease.segmentDurationSeconds();
        String effectivePreset = lease.effectiveX264Preset() != null
                ? lease.effectiveX264Preset()
                : effectiveProfile.resolveX264Preset("veryfast");

        String bucket = storagePort.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS);
        UUID candidatePkgId = UUID.randomUUID();
        UUID candidatePkgUuid = UUID.randomUUID();
        StorageKey packagePrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, lease.assetId(), lease.sourceVersionNumber(), candidatePkgUuid, storageKeyFormat
        );
        StorageKey masterManifestKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                HlsPackageMode.VIDEO_ONLY, packagePrefix, "master.m3u8"
        );
        String reservationToken = buildAttemptToken("pub", lease.jobId(), lease.leaseGeneration());

        List<UUID> createdStagingRenditionIds = new ArrayList<>();
        boolean candidatePackageStaged = false;
        boolean committed = false;

        int putCount = 0;
        int listCount = 0;
        int getCount = 0;
        long newlyUploadedBytes = 0L;

        try {
            // Stage PROCESSING candidate package before heavy work so lifecycle is auditable
            Instant stageNow = clockPort.now();
            TrackPackageRecord processingPkg = buildProcessingCandidateRecord(
                    candidatePkgId, lease, candidatePkgUuid, bucket, packagePrefix, masterManifestKey,
                    effectiveProfile, effectiveSegDur, effectivePreset, stageNow
            );
            publicationUseCase.stageCandidatePackageAndProtectReusableRenditions(
                    lease.assetId(),
                    lease.jobId(),
                    lease.packageId(),
                    workerId,
                    lease.leaseGeneration(),
                    lease.sourceVersionId(),
                    lease.sourceVersionNumber(),
                    processingPkg,
                    List.of(),
                    reservationToken,
                    audioTrackTargetProviders
            );
            candidatePackageStaged = true;

            List<String> ffmpegCmd;
            List<MediaHlsVideoRendition> verifiedRenditions = new ArrayList<>();
            List<String> encodedTiers = new ArrayList<>();
            double verifiedDurationSeconds;

            BooleanSupplier localEncodeCancelCheck =
                    () -> leaseCheck != null && leaseCheck.isLocalComputationCancelled(leaseToken);
            BooleanSupplier remoteUploadCancelCheck =
                    () -> leaseCheck != null && leaseCheck.isRemoteUploadCancelled(leaseToken);
            try (LocalHlsPackagingResult local = packagingEngine.packageVideoOnlySource(
                    localVideoSourcePath,
                    effectiveSegDur,
                    HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                    HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                    requestedRenditions,
                    storageKeyFormat,
                    progressTracker,
                    localEncodeCancelCheck,
                    effectiveProfile,
                    effectivePreset
            )) {
                requireLeaseHeld(leaseToken, leaseCheck);
                if (sourceStabilityCheck != null) {
                    sourceStabilityCheck.verifySourceUnchanged();
                }
                ffmpegCmd = local.ffmpegCommand();
                verifiedDurationSeconds = local.probedSource().durationSeconds();

                List<ExtractedRenditionMetadata> extractedList = new ArrayList<>();
                for (HlsLadderPlanner.VideoTierSpec tierSpec : local.plan().videoTiers()) {
                    requireLeaseHeld(leaseToken, leaseCheck);
                    Path tierDir = resolveTierDirectory(local.packageRoot(), tierSpec.label(), storageKeyFormat);
                    extractedList.add(HlsMediaTimelineEvidenceExtractor.extractFromVerifiedTierDirectory(
                            tierDir,
                            tierSpec,
                            local.probedSource(),
                            local.plan().encodingProfile(),
                            packagingEngine.sourceProbe()
                    ));
                }

                int totalBatchFiles = 1 + extractedList.stream()
                        .mapToInt(e -> e.objectInventory().objectCount())
                        .sum();
                long totalBatchBytes = extractedList.stream()
                        .mapToLong(e -> e.objectInventory().totalSizeBytes())
                        .sum();
                AtomicInteger batchUploadedFiles = new AtomicInteger(0);
                AtomicLong batchUploadedBytes = new AtomicLong(0L);
                if (progressTracker != null) {
                    progressTracker.recordBatchUploadProgress(0, 0L, totalBatchFiles, totalBatchBytes, null, 0, null);
                }

                for (ExtractedRenditionMetadata extracted : extractedList) {
                    requireLeaseHeld(leaseToken, leaseCheck);
                    AtomicInteger tierUploadedSegs = new AtomicInteger(0);
                    int tierTotalSegs = extracted.segmentCount();
                    BiConsumer<String, Long> uploadObserver = (relPath, sizeBytes) -> {
                        int doneFiles = batchUploadedFiles.incrementAndGet();
                        long doneBytes = batchUploadedBytes.addAndGet(Math.max(0L, sizeBytes));
                        int tierDone = relPath != null && relPath.endsWith(".m4s")
                                ? tierUploadedSegs.incrementAndGet()
                                : tierUploadedSegs.get();
                        if (progressTracker != null) {
                            progressTracker.recordBatchUploadProgress(
                                    doneFiles,
                                    doneBytes,
                                    Math.max(0, totalBatchFiles - doneFiles),
                                    Math.max(0L, totalBatchBytes - doneBytes),
                                    extracted.qualityTier(),
                                    tierDone,
                                    tierTotalSegs
                            );
                        }
                    };
                    UploadedRenditionBundle bundle = persistUploadAndVerifyNewRendition(
                            lease,
                            verifiedSourceSha256,
                            bucket,
                            local.plan().encodingProfile(),
                            local.plan().effectiveX264Preset() != null ? local.plan().effectiveX264Preset() : effectivePreset,
                            local.plan().segmentDurationSeconds(),
                            extracted,
                            remoteUploadCancelCheck,
                            createdStagingRenditionIds,
                            uploadObserver
                    );
                    verifiedRenditions.add(bundle.verifiedRendition());
                    encodedTiers.add(extracted.qualityTier());
                    putCount += bundle.uploadResult().putRequestCount();
                    listCount += bundle.uploadResult().listRequestCount();
                    getCount += bundle.uploadResult().getRequestCount();
                    newlyUploadedBytes += bundle.uploadResult().verifiedTotalBytes();
                }
            }

            // Sort canonically and compose package-owned multi-prefix master.m3u8
            verifiedRenditions.sort(Comparator.comparingInt(r -> tierRank(r.getQualityTier())));
            boolean allIndependent = true;
            String masterManifestText = composeMasterManifestForSharedRenditions(
                    packagePrefix.value(), verifiedRenditions, allIndependent
            );
            byte[] masterBytes = masterManifestText.getBytes(StandardCharsets.UTF_8);
            ContentHash masterSha256 = sha256Bytes(masterBytes);

            // Authoritative lease fencing strictly enforced immediately BEFORE publishing master.m3u8 to R2 (Phase C3)
            requireLeaseHeld(leaseToken, leaseCheck);

            storagePort.putImmutablePublicTextArtifact(
                    masterManifestKey,
                    masterBytes,
                    HlsPackageKeyValidator.MIME_HLS_PLAYLIST,
                    R2HlsDualDestinationStorageAdapter.PUBLIC_IMMUTABLE_CACHE_CONTROL
            );
            putCount++;

            if (progressTracker != null) {
                progressTracker.markVerifyingVideo(true);
            }
            RemoteObjectDigestResult masterVerify = storagePort.inspectRemoteObjectDigest(
                    HlsStorageDestination.PUBLIC_HLS, bucket, masterManifestKey, masterSha256
            );
            getCount += masterVerify.getRequestCount();
            if (!masterVerify.present() || !masterSha256.equals(masterVerify.observedSha256())) {
                throw new IllegalStateException(
                        "Uploaded shared VIDEO_ONLY master.m3u8 failed remote digest verification: "
                                + masterVerify.diagnosticDetail()
                );
            }

            String renditionsJson = buildSharedRenditionsJson(
                    effectiveProfile, effectiveSegDur, effectivePreset, verifiedRenditions
            );
            int logicalObjectCount = 1 + verifiedRenditions.stream()
                    .mapToInt(r -> r.getObjectCount() != null ? r.getObjectCount() : 0)
                    .sum();
            Instant verifiedNow = clockPort.now();
            TrackPackageRecord verifiedReadyState = new TrackPackageRecord(
                    candidatePkgId,
                    lease.assetId(),
                    lease.sourceVersionId(),
                    lease.sourceVersionNumber(),
                    candidatePkgUuid,
                    HlsPackageMode.VIDEO_ONLY,
                    HlsStorageDestination.PUBLIC_HLS,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID.value(),
                    bucket,
                    packagePrefix.value(),
                    masterManifestKey.value(),
                    masterSha256.value(),
                    null,
                    effectiveSegDur,
                    verifiedDurationSeconds,
                    null,
                    null,
                    renditionsJson,
                    buildSharedPackageArtifactsJson(masterManifestKey.value(), masterBytes.length, masterSha256.value(), verifiedRenditions),
                    masterBytes.length,
                    logicalObjectCount,
                    "READY",
                    stageNow,
                    verifiedNow,
                    verifiedNow,
                    effectiveProfile.id(),
                    effectivePreset,
                    HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS,
                    null
            );

            List<RenditionAttachmentSpec> attachments = buildSortedAttachmentSpecs(verifiedRenditions);

            // Atomic activation with deterministic T1 audio asset discovery & bounded deadlock retry
            if (progressTracker != null) {
                progressTracker.markFinalizing();
            }
            ActivationResult activation = executeAtomicActivationWithRetry(
                    lease,
                    workerId,
                    candidatePkgId,
                    verifiedReadyState,
                    attachments,
                    Map.of(),
                    reservationToken,
                    false,
                    audioTrackTargetProviders
            );
            committed = true;

            Map<String, String> prefixMap = new LinkedHashMap<>();
            for (MediaHlsVideoRendition r : verifiedRenditions) {
                prefixMap.put(r.getQualityTier(), r.getRenditionPrefix().value());
            }
            IncrementalPublicationTelemetry telemetry = new IncrementalPublicationTelemetry(
                    ffmpegCmd,
                    List.copyOf(encodedTiers),
                    List.of(),
                    putCount,
                    0,
                    0,
                    listCount,
                    getCount,
                    newlyUploadedBytes,
                    0L,
                    masterBytes.length,
                    masterManifestText,
                    Map.copyOf(prefixMap)
            );
            return new IncrementalPublicationOutcome(activation, List.copyOf(verifiedRenditions), telemetry);
        } catch (HlsLadderPlanner.UnsupportedHlsSourceException ex) {
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, createdStagingRenditionIds, ex.getMessage());
            throw new UnsupportedHlsSourceMediaException("Unsupported VIDEO_ONLY HLS source: " + ex.getMessage(), ex);
        } catch (IOException ex) {
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, createdStagingRenditionIds, ex.getMessage());
            throw new HlsLocalPackagingException("Initial immutable HLS packaging failed: " + ex.getMessage(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, createdStagingRenditionIds, ex.getMessage());
            throw new HlsLocalPackagingException("Initial immutable HLS packaging interrupted.", ex);
        } catch (TimeoutException ex) {
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, createdStagingRenditionIds, ex.getMessage());
            throw new HlsLocalPackagingException("Initial immutable HLS packaging timed out.", ex);
        } catch (RuntimeException ex) {
            if (!committed) {
                cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                        reservationToken, createdStagingRenditionIds, ex.getMessage());
            }
            throw ex;
        }
    }

    /**
     * Incremental missing-tier-only addition ({@code INCREMENTAL_ADD_RENDITIONS}):
     * reuses verified existing renditions with ZERO re-encoding and ZERO byte copy/re-upload,
     * encodes ONLY missing tier(s) from the verified original local master, verifies grounded media
     * timeline + remote receipts via {@link HlsRenditionReusePolicy}, composes multi-prefix
     * {@code master.m3u8}, and commits atomically with safe dependent audio rebinding.
     */
    public IncrementalPublicationOutcome publishIncrementalAddition(
            ClaimedVideoPackagingLease lease,
            String workerId,
            ContentHash verifiedSourceSha256,
            Path localVideoSourcePath,
            HybridHlsAudioPackagingCoordinator.LeaseFencingCheck leaseCheck,
            HybridHlsAudioPackagingCoordinator.SourceStabilityCheck sourceStabilityCheck,
            HlsPackagingProgressTracker progressTracker,
            boolean completeJobAtomically,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        assertOutsideTransaction("publishIncrementalAddition");
        Objects.requireNonNull(lease, "lease cannot be null.");
        Objects.requireNonNull(verifiedSourceSha256, "verifiedSourceSha256 cannot be null.");
        Objects.requireNonNull(localVideoSourcePath, "localVideoSourcePath cannot be null.");

        if (lease.expectedActiveVideoPackageId() == null) {
            throw new IllegalStateException("Incremental job [" + lease.jobId() + "] missing expectedActiveVideoPackageId.");
        }
        HlsIncrementalJobIntent intent = HlsIncrementalJobIntent.parseStrict(lease.incrementalIntentJson());
        String leaseToken = workerId.trim() + ":" + lease.jobId() + ":g" + lease.leaseGeneration();
        requireLeaseHeld(leaseToken, leaseCheck);

        // 1. Validate current active package P1
        TrackPackageRecord activeP1 = trackPackagePort.findById(lease.expectedActiveVideoPackageId())
                .orElseThrow(() -> new IncrementalRenditionReuseBlockedException(
                        "EXPECTED_ACTIVE_PACKAGE_NOT_FOUND",
                        false,
                        "Expected active VIDEO_ONLY package [" + lease.expectedActiveVideoPackageId() + "] does not exist."
                ));
        if (!"READY".equals(activeP1.status())
                || activeP1.effectiveStorageLayout() != HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS
                || !lease.assetId().equals(activeP1.assetId())
                || !lease.sourceVersionId().equals(activeP1.sourceVersionId())
                || activeP1.sourceVersionNumber() != lease.sourceVersionNumber()) {
            throw new IncrementalRenditionReuseBlockedException(
                    "ACTIVE_PACKAGE_INELIGIBLE_FOR_INCREMENTAL_REUSE",
                    activeP1.effectiveStorageLayout() != HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS,
                    "Active package [" + activeP1.id() + "] is not an eligible READY SHARED_IMMUTABLE_RENDITIONS package."
            );
        }

        // 2. Hydrate full reusable renditions (including objects_manifest_json) & produce fresh RemoteVerificationReceipts
        String bucket = storagePort.configuredBucketFor(HlsStorageDestination.PUBLIC_HLS);
        BooleanSupplier localEncodeCancelCheck =
                () -> leaseCheck != null && leaseCheck.isLocalComputationCancelled(leaseToken);
        BooleanSupplier cancelCheck =
                () -> leaseCheck != null && leaseCheck.isRemoteUploadCancelled(leaseToken);

        int putCount = 0;
        int listCount = 0;
        int getCount = 0;
        long newlyUploadedBytes = 0L;
        long reusedPhysicalBytes = 0L;

        Map<String, MediaHlsVideoRendition> reusableByTier = new LinkedHashMap<>();
        Map<UUID, RemoteVerificationReceipt> receiptsByRenditionId = new LinkedHashMap<>();

        if (progressTracker != null) {
            progressTracker.markVerifyingVideo(true);
        }
        for (Map.Entry<String, UUID> entry : intent.expectedReusableRenditionIds().entrySet()) {
            requireLeaseHeld(leaseToken, leaseCheck);
            String tier = entry.getKey();
            UUID renditionId = entry.getValue();
            MediaHlsVideoRendition hydrated = renditionPort.findById(renditionId)
                    .orElseThrow(() -> new IncrementalRenditionReuseBlockedException(
                            "REUSABLE_RENDITION_NOT_FOUND",
                            true,
                            "Expected reusable rendition [" + renditionId + "] (" + tier + ") no longer exists."
                    ));
            if (!tier.equals(hydrated.getQualityTier())) {
                throw new IncrementalRenditionReuseBlockedException(
                        "REUSABLE_RENDITION_TIER_MISMATCH",
                        false,
                        "Rendition [" + renditionId + "] has tier " + hydrated.getQualityTier() + ", expected " + tier
                );
            }
            if (!verifiedSourceSha256.equals(hydrated.getSourceContentSha256())) {
                throw new IncrementalRenditionReuseBlockedException(
                        "SOURCE_SHA256_MISMATCH",
                        false,
                        "Original local master SHA-256 differs from verified reusable rendition [" + renditionId + "]."
                );
            }
            ReceiptProductionResult receiptRes = remoteVerificationService.produceReceipt(hydrated, false, cancelCheck);
            listCount += receiptRes.listRequestCount();
            getCount += receiptRes.getRequestCount();
            if (!receiptRes.isVerified()) {
                if (receiptRes.status() == ReceiptProductionStatus.MISSING_REMOTE_OBJECTS) {
                    publicationUseCase.markRenditionMissingUnverified(
                            lease.assetId(),
                            hydrated.getId(),
                            "Remote verification detected missing objects during incremental reuse check: "
                                    + receiptRes.missingRelativePaths()
                    );
                    throw new IncrementalRenditionReuseBlockedException(
                            "REMOTE_OBJECTS_MISSING",
                            true,
                            "Reusable rendition [" + hydrated.getId() + "] (" + tier
                                    + ") is missing required objects in remote storage; explicit delivery recovery is required "
                                    + "(refusing silent full re-encode)."
                    );
                }
                throw new IncrementalRenditionReuseBlockedException(
                        "REMOTE_VERIFICATION_FAILED_" + receiptRes.status().name(),
                        receiptRes.status() == ReceiptProductionStatus.CONTENT_OR_INVENTORY_MISMATCH,
                        "Remote verification failed for reusable rendition [" + hydrated.getId() + "]: " + receiptRes.detail()
                );
            }
            reusableByTier.put(tier, hydrated);
            receiptsByRenditionId.put(hydrated.getId(), receiptRes.receipt());
            if (hydrated.getTotalSizeBytes() != null) {
                reusedPhysicalBytes += hydrated.getTotalSizeBytes();
            }
        }

        // 3. Stage candidate PROCESSING package P2 and IMMEDIATELY acquire IN_PROGRESS_PUBLICATION refs on reused renditions!
        HlsEncodingProfile effectiveProfile = HlsEncodingProfile.effectiveOrLegacyDefault(
                HlsEncodingProfile.fromIdOrNull(activeP1.encodingProfile())
        );
        int effectiveSegDur = activeP1.segmentDurationSeconds();
        String effectivePreset = activeP1.effectiveX264Preset() != null
                ? activeP1.effectiveX264Preset()
                : effectiveProfile.resolveX264Preset("veryfast");

        UUID candidatePkgId = UUID.randomUUID();
        UUID candidatePkgUuid = UUID.randomUUID();
        StorageKey packagePrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, lease.assetId(), lease.sourceVersionNumber(), candidatePkgUuid, storageKeyFormat
        );
        StorageKey masterManifestKey = HlsPackageKeyValidator.buildAndValidateObjectKey(
                HlsPackageMode.VIDEO_ONLY, packagePrefix, "master.m3u8"
        );
        String reservationToken = intent.reservationToken();

        List<RenditionAttachmentSpec> reusableSpecs = new ArrayList<>();
        for (MediaHlsVideoRendition reused : reusableByTier.values()) {
            reusableSpecs.add(new RenditionAttachmentSpec(reused.getId(), tierRank(reused.getQualityTier())));
        }

        List<UUID> createdStagingRenditionIds = new ArrayList<>();
        boolean candidatePackageStaged = false;
        boolean committed = false;
        boolean checkpointRetained = false;
        HlsRequestedRenditions missingOnly = intent.missingRequestedRenditions();
        List<String> missingTierLabels = missingOnly.tiers().stream()
                .map(com.universe.media.domain.HlsVideoRenditionTier::id)
                .toList();
        CheckpointKeyInput missingCheckpointKey = new CheckpointKeyInput(
                lease.assetId(),
                lease.sourceVersionId(),
                lease.sourceVersionNumber(),
                verifiedSourceSha256,
                effectiveProfile,
                effectivePreset,
                effectiveSegDur,
                missingTierLabels,
                storageKeyFormat
        );

        try {
            Instant stageNow = clockPort.now();
            TrackPackageRecord processingP2 = buildProcessingCandidateRecord(
                    candidatePkgId, lease, candidatePkgUuid, bucket, packagePrefix, masterManifestKey,
                    effectiveProfile, effectiveSegDur, effectivePreset, stageNow
            );
            publicationUseCase.stageCandidatePackageAndProtectReusableRenditions(
                    lease.assetId(),
                    lease.jobId(),
                    lease.packageId(),
                    workerId,
                    lease.leaseGeneration(),
                    lease.sourceVersionId(),
                    lease.sourceVersionNumber(),
                    processingP2,
                    reusableSpecs,
                    reservationToken,
                    audioTrackTargetProviders
            );
            candidatePackageStaged = true;

            // 4. Encode ONLY the missing rendition tier(s) from the original local master (or adopt durable local checkpoint)!
            List<String> ffmpegCmd;
            List<MediaHlsVideoRendition> newlyVerifiedRenditions = new ArrayList<>();
            List<String> encodedTiers = new ArrayList<>();
            double verifiedDurationSeconds;

            Optional<AdoptedLocalCheckpoint> adoptedMissingOpt = checkpointStoreOrNull != null
                    ? checkpointStoreOrNull.tryAcquireVerifiedCheckpoint(missingCheckpointKey)
                    : Optional.empty();
            if (adoptedMissingOpt.isPresent()) {
                try (AdoptedLocalCheckpoint adopted = adoptedMissingOpt.get()) {
                    checkpointRetained = true;
                    ffmpegCmd = List.of();
                    verifiedDurationSeconds = adopted.durationSeconds();
                    List<String> adoptedTiers = adopted.renditions().stream()
                            .map(spec -> spec.metadata().qualityTier())
                            .toList();
                    for (String adoptedLabel : adoptedTiers) {
                        if (reusableByTier.containsKey(adoptedLabel)) {
                            throw new IllegalStateException(
                                    "Internal guard violated: adopted checkpoint attempted to re-encode already-reusable tier "
                                            + adoptedLabel
                            );
                        }
                    }
                    if (!missingOnly.matchesActualRenditionIds(adoptedTiers)) {
                        throw new IncrementalRenditionReuseBlockedException(
                                "MISSING_TIER_PLAN_MISMATCH",
                                false,
                                "Adopted checkpoint tiers " + adoptedTiers + " mismatch requested missing tiers "
                                        + intent.missingEncodeTiers() + "."
                        );
                    }
                    if (progressTracker != null) {
                        progressTracker.markRetryingUploadFromCheckpoint(verifiedDurationSeconds, adoptedTiers);
                    }
                    log.info("Adopted verified incremental local HLS encode checkpoint key={} tiers={} (skipping FFmpeg video encode for job [{}]).",
                            adopted.checkpointKey().substring(0, 12), adoptedTiers, lease.jobId());

                    List<ExtractedRenditionMetadata> extractedNewList = adopted.renditions().stream()
                            .map(CheckpointRenditionSpec::metadata)
                            .toList();
                    List<TrackPackageRecord> currentAudioDeps =
                            trackPackagePort.findReadyAudioPackagesTargetingVideoPackage(activeP1.id());
                    boolean audioTimelineAligned = verifyAudioPackagesTimelineCompatible(
                            currentAudioDeps, effectiveSegDur, verifiedDurationSeconds
                    );

                    AtomicInteger refreshListCount = new AtomicInteger(0);
                    AtomicInteger refreshGetCount = new AtomicInteger(0);
                    refreshReusedReceiptsIfNeeded(
                            reusableByTier, receiptsByRenditionId, lease, leaseToken, leaseCheck, cancelCheck,
                            refreshListCount, refreshGetCount, false
                    );
                    listCount += refreshListCount.get();
                    getCount += refreshGetCount.get();

                    ExtractedRenditionMetadata referenceNew = extractedNewList.get(0);
                    Instant evalNow = clockPort.now();
                    for (MediaHlsVideoRendition reused : reusableByTier.values()) {
                        MediaTimelineProof proof = HlsMediaTimelineEvidenceExtractor.buildGroundedTimelineProof(
                                referenceNew,
                                reused.getSegmentTimelineDigestSha256(),
                                null,
                                audioTimelineAligned
                        );
                        ReuseTarget target = new ReuseTarget(
                                lease.assetId(),
                                lease.sourceVersionId(),
                                lease.sourceVersionNumber(),
                                verifiedSourceSha256,
                                effectiveProfile,
                                effectivePreset,
                                effectiveSegDur,
                                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                                bucket,
                                referenceNew.actualFrameRate(),
                                referenceNew.durationSeconds(),
                                referenceNew.segmentCount(),
                                proof,
                                referenceNew.colorMetadataJson()
                        );
                        RemoteVerificationReceipt receipt = receiptsByRenditionId.get(reused.getId());
                        ReuseEvaluation eval = reusePolicy.evaluate(reused, target, receipt, evalNow);
                        if (!eval.isSafeToReuse()) {
                            throw new IncrementalRenditionReuseBlockedException(
                                    eval.reasonCode(),
                                    eval.decision() == HlsRenditionReusePolicy.Decision.UNAVAILABLE_OR_RETIRED,
                                    "HlsRenditionReusePolicy rejected reuse of tier '" + reused.getQualityTier()
                                            + "' (decision=" + eval.decision() + ", reason=" + eval.reasonCode()
                                            + "): " + eval.detail()
                            );
                        }
                    }

                    List<UploadedRenditionBundle> bundles = uploadCheckpointSpecs(
                            lease,
                            workerId,
                            verifiedSourceSha256,
                            bucket,
                            effectiveProfile,
                            effectivePreset,
                            effectiveSegDur,
                            adopted.renditions(),
                            cancelCheck,
                            progressTracker,
                            createdStagingRenditionIds,
                            newlyVerifiedRenditions
                    );
                    for (UploadedRenditionBundle bundle : bundles) {
                        encodedTiers.add(bundle.verifiedRendition().getQualityTier());
                        putCount += bundle.uploadResult().putRequestCount();
                        listCount += bundle.uploadResult().listRequestCount();
                        getCount += bundle.uploadResult().getRequestCount();
                        newlyUploadedBytes += bundle.uploadResult().verifiedTotalBytes();
                    }
                }
            } else {
                if (localVideoSourcePath == null) {
                    cleanupFailedAttempt(
                            lease.assetId(),
                            candidatePackageStaged ? candidatePkgId : null,
                            reservationToken,
                            createdStagingRenditionIds,
                            "Checkpoint-first retry could not adopt local checkpoint; falling back to source MP4."
                    );
                    throw new LocalCheckpointFallbackToSourceRequiredException(
                            "No valid local encode checkpoint adopted for job [" + lease.jobId() + "]; source MP4 required."
                    );
                }
                try (LocalHlsPackagingResult local = packagingEngine.packageVideoOnlySource(
                        localVideoSourcePath,
                        effectiveSegDur,
                        HlsLadderPlanner.Below720Policy.REJECT_BELOW_720P,
                        HlsLadderPlanner.HdrPolicy.REJECT_EXPLICIT,
                        missingOnly,
                        storageKeyFormat,
                        progressTracker,
                        localEncodeCancelCheck,
                        effectiveProfile,
                        effectivePreset
                )) {
                    if (localEncodeCancelCheck.getAsBoolean()) {
                        throw new HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException(
                                "Incremental local encode cancelled or offline grace exceeded: " + leaseToken
                        );
                    }
                    if (sourceStabilityCheck != null) {
                        sourceStabilityCheck.verifySourceUnchanged();
                    }
                    ffmpegCmd = local.ffmpegCommand();
                    verifiedDurationSeconds = local.probedSource().durationSeconds();

                    // Verify that FFmpeg encoded ONLY missing tiers (zero re-encode of existing tiers!)
                    List<String> actualEncodedLabels = local.plan().videoTiers().stream()
                            .map(HlsLadderPlanner.VideoTierSpec::label)
                            .toList();
                    for (String encodedLabel : actualEncodedLabels) {
                        if (reusableByTier.containsKey(encodedLabel)) {
                            throw new IllegalStateException(
                                    "Internal guard violated: incremental encode attempted to re-encode already-reusable tier "
                                            + encodedLabel
                            );
                        }
                    }
                    if (!missingOnly.matchesActualRenditionIds(actualEncodedLabels)) {
                        throw new IncrementalRenditionReuseBlockedException(
                                "MISSING_TIER_PLAN_MISMATCH",
                                false,
                                "Source resolution cannot produce requested missing tiers " + intent.missingEncodeTiers()
                                        + " (planned=" + actualEncodedLabels + "); refusing partial or upscaled encode."
                        );
                    }

                    // Extract grounded timeline evidence from newly encoded tier(s) purely locally (0 DB calls)
                    // and seal durable local checkpoint BEFORE requiring DB connectivity or performing remote mutations!
                    List<ExtractedRenditionMetadata> extractedNewList = new ArrayList<>();
                    for (HlsLadderPlanner.VideoTierSpec tierSpec : local.plan().videoTiers()) {
                        if (localEncodeCancelCheck.getAsBoolean()) {
                            throw new HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException(
                                    "Incremental local encode cancelled before checkpoint extraction: " + leaseToken
                            );
                        }
                        Path tierDir = resolveTierDirectory(local.packageRoot(), tierSpec.label(), storageKeyFormat);
                        extractedNewList.add(HlsMediaTimelineEvidenceExtractor.extractFromVerifiedTierDirectory(
                                tierDir,
                                tierSpec,
                                local.probedSource(),
                                local.plan().encodingProfile(),
                                packagingEngine.sourceProbe()
                        ));
                    }

                    List<CheckpointRenditionSpec> specsToUpload;
                    if (checkpointStoreOrNull != null) {
                        SealedCheckpointHandle sealedHandle = checkpointStoreOrNull.sealCheckpoint(
                                missingCheckpointKey,
                                lease.jobId(),
                                verifiedDurationSeconds,
                                extractedNewList,
                                local
                        );
                        checkpointRetained = sealedHandle.persistedDurably();
                        specsToUpload = sealedHandle.renditions();
                        List<String> sealedTiers = specsToUpload.stream()
                                .map(spec -> spec.metadata().qualityTier())
                                .toList();
                        if (progressTracker != null) {
                            if (checkpointRetained) {
                                progressTracker.markEncodeCompleteAwaitingUpload(verifiedDurationSeconds, sealedTiers);
                            } else {
                                progressTracker.markUploadingVideo();
                            }
                        }
                    } else {
                        specsToUpload = extractedNewList.stream()
                                .map(ext -> new CheckpointRenditionSpec(UUID.randomUUID(), UUID.randomUUID(), ext.qualityTier(), ext))
                                .toList();
                    }

                    // Authoritative DB + live lease boundary strictly enforced BEFORE any DB query, receipt refresh, or R2 upload!
                    requireLeaseHeld(leaseToken, leaseCheck);

                    // Check dependent audio timeline alignment against newly encoded video
                    List<TrackPackageRecord> currentAudioDeps =
                            trackPackagePort.findReadyAudioPackagesTargetingVideoPackage(activeP1.id());
                    boolean audioTimelineAligned = verifyAudioPackagesTimelineCompatible(
                            currentAudioDeps, effectiveSegDur, verifiedDurationSeconds
                    );

                    // AUD-FIN-01 Boundary 1: Refresh any near-expiry or expired remote verification receipts
                    // strictly outside DB transactions AFTER long encoding and BEFORE reuse evaluation.
                    AtomicInteger refreshListCount = new AtomicInteger(0);
                    AtomicInteger refreshGetCount = new AtomicInteger(0);
                    refreshReusedReceiptsIfNeeded(
                            reusableByTier, receiptsByRenditionId, lease, leaseToken, leaseCheck, cancelCheck,
                            refreshListCount, refreshGetCount, false
                    );
                    listCount += refreshListCount.get();
                    getCount += refreshGetCount.get();

                    ExtractedRenditionMetadata referenceNew = extractedNewList.get(0);
                    Instant evalNow = clockPort.now();
                    for (MediaHlsVideoRendition reused : reusableByTier.values()) {
                        MediaTimelineProof proof = HlsMediaTimelineEvidenceExtractor.buildGroundedTimelineProof(
                                referenceNew,
                                reused.getSegmentTimelineDigestSha256(),
                                null,
                                audioTimelineAligned
                        );
                        ReuseTarget target = new ReuseTarget(
                                lease.assetId(),
                                lease.sourceVersionId(),
                                lease.sourceVersionNumber(),
                                verifiedSourceSha256,
                                effectiveProfile,
                                effectivePreset,
                                effectiveSegDur,
                                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                                bucket,
                                referenceNew.actualFrameRate(),
                                referenceNew.durationSeconds(),
                                referenceNew.segmentCount(),
                                proof,
                                referenceNew.colorMetadataJson()
                        );
                        RemoteVerificationReceipt receipt = receiptsByRenditionId.get(reused.getId());
                        ReuseEvaluation eval = reusePolicy.evaluate(reused, target, receipt, evalNow);
                        if (!eval.isSafeToReuse()) {
                            throw new IncrementalRenditionReuseBlockedException(
                                    eval.reasonCode(),
                                    eval.decision() == HlsRenditionReusePolicy.Decision.UNAVAILABLE_OR_RETIRED,
                                    "HlsRenditionReusePolicy rejected reuse of tier '" + reused.getQualityTier()
                                            + "' (decision=" + eval.decision() + ", reason=" + eval.reasonCode()
                                            + "): " + eval.detail()
                            );
                        }
                    }

                    // 5. Upload ONLY the newly encoded tier(s) to isolated immutable rendition prefixes!
                    List<UploadedRenditionBundle> bundles = uploadCheckpointSpecs(
                            lease,
                            workerId,
                            verifiedSourceSha256,
                            bucket,
                            effectiveProfile,
                            effectivePreset,
                            effectiveSegDur,
                            specsToUpload,
                            cancelCheck,
                            progressTracker,
                            createdStagingRenditionIds,
                            newlyVerifiedRenditions
                    );
                    for (UploadedRenditionBundle bundle : bundles) {
                        encodedTiers.add(bundle.verifiedRendition().getQualityTier());
                        putCount += bundle.uploadResult().putRequestCount();
                        listCount += bundle.uploadResult().listRequestCount();
                        getCount += bundle.uploadResult().getRequestCount();
                        newlyUploadedBytes += bundle.uploadResult().verifiedTotalBytes();
                    }
                }
            }

            // 6. Combine reused + newly verified renditions in canonical descending quality order
            List<MediaHlsVideoRendition> combinedRenditions = new ArrayList<>();
            combinedRenditions.addAll(reusableByTier.values());
            combinedRenditions.addAll(newlyVerifiedRenditions);
            combinedRenditions.sort(Comparator.comparingInt(r -> tierRank(r.getQualityTier())));

            // 7. Compose and upload ONLY the new package-owned multi-prefix master.m3u8
            String masterManifestText = composeMasterManifestForSharedRenditions(
                    packagePrefix.value(), combinedRenditions, true
            );
            byte[] masterBytes = masterManifestText.getBytes(StandardCharsets.UTF_8);
            ContentHash masterSha256 = sha256Bytes(masterBytes);

            // Authoritative lease fencing strictly enforced immediately BEFORE publishing master.m3u8 to R2 (Phase C3)
            requireLeaseHeld(leaseToken, leaseCheck);

            storagePort.putImmutablePublicTextArtifact(
                    masterManifestKey,
                    masterBytes,
                    HlsPackageKeyValidator.MIME_HLS_PLAYLIST,
                    R2HlsDualDestinationStorageAdapter.PUBLIC_IMMUTABLE_CACHE_CONTROL
            );
            putCount++;

            if (progressTracker != null) {
                progressTracker.markVerifyingVideo(true);
            }
            RemoteObjectDigestResult masterVerify = storagePort.inspectRemoteObjectDigest(
                    HlsStorageDestination.PUBLIC_HLS, bucket, masterManifestKey, masterSha256
            );
            getCount += masterVerify.getRequestCount();
            if (!masterVerify.present() || !masterSha256.equals(masterVerify.observedSha256())) {
                throw new IllegalStateException(
                        "Uploaded incremental multi-prefix master.m3u8 failed remote digest verification: "
                                + masterVerify.diagnosticDetail()
                );
            }

            String renditionsJson = buildSharedRenditionsJson(
                    effectiveProfile, effectiveSegDur, effectivePreset, combinedRenditions
            );
            int logicalObjectCount = 1 + combinedRenditions.stream()
                    .mapToInt(r -> r.getObjectCount() != null ? r.getObjectCount() : 0)
                    .sum();
            Instant verifiedNow = clockPort.now();
            TrackPackageRecord verifiedReadyP2 = new TrackPackageRecord(
                    candidatePkgId,
                    lease.assetId(),
                    lease.sourceVersionId(),
                    lease.sourceVersionNumber(),
                    candidatePkgUuid,
                    HlsPackageMode.VIDEO_ONLY,
                    HlsStorageDestination.PUBLIC_HLS,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID.value(),
                    bucket,
                    packagePrefix.value(),
                    masterManifestKey.value(),
                    masterSha256.value(),
                    null,
                    effectiveSegDur,
                    verifiedDurationSeconds,
                    null,
                    null,
                    renditionsJson,
                    buildSharedPackageArtifactsJson(lease.jobId(), masterManifestKey.value(), masterBytes.length, masterSha256.value(), combinedRenditions),
                    masterBytes.length,
                    logicalObjectCount,
                    "READY",
                    stageNow,
                    verifiedNow,
                    verifiedNow,
                    effectiveProfile.id(),
                    effectivePreset,
                    HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS,
                    null
            );

            List<RenditionAttachmentSpec> allAttachments = buildSortedAttachmentSpecs(combinedRenditions);

            // AUD-FIN-01 Boundary 2: Ensure receipts remain fresh AFTER uploading newly encoded tiers & manifest.
            AtomicInteger preActListCount = new AtomicInteger(0);
            AtomicInteger preActGetCount = new AtomicInteger(0);
            refreshReusedReceiptsIfNeeded(
                    reusableByTier, receiptsByRenditionId, lease, leaseToken, leaseCheck, cancelCheck,
                    preActListCount, preActGetCount, false
            );
            listCount += preActListCount.get();
            getCount += preActGetCount.get();

            // 8. Execute fenced atomic cutover (P1 -> SUPERSEDED/ROLLBACK_RETAINED, P2 -> READY/ACTIVE_PACKAGE,
            //    dependent AUDIO_ONLY packages rebound P1 -> P2 with history audit, optional atomic job completion)
            if (progressTracker != null) {
                progressTracker.markFinalizing();
            }
            ActivationResult activation = executeAtomicActivationWithRetry(
                    lease,
                    workerId,
                    candidatePkgId,
                    verifiedReadyP2,
                    allAttachments,
                    receiptsByRenditionId,
                    reservationToken,
                    completeJobAtomically,
                    audioTrackTargetProviders,
                    reusableByTier,
                    leaseToken,
                    leaseCheck,
                    cancelCheck,
                    preActListCount,
                    preActGetCount
            );
            committed = true;

            Map<String, String> prefixMap = new LinkedHashMap<>();
            for (MediaHlsVideoRendition r : combinedRenditions) {
                prefixMap.put(r.getQualityTier(), r.getRenditionPrefix().value());
            }
            IncrementalPublicationTelemetry telemetry = new IncrementalPublicationTelemetry(
                    ffmpegCmd,
                    List.copyOf(encodedTiers),
                    List.copyOf(reusableByTier.keySet()),
                    putCount,
                    0,
                    0,
                    listCount,
                    getCount,
                    newlyUploadedBytes,
                    reusedPhysicalBytes,
                    masterBytes.length,
                    masterManifestText,
                    Map.copyOf(prefixMap)
            );
            return new IncrementalPublicationOutcome(activation, List.copyOf(combinedRenditions), telemetry);
        } catch (HlsLadderPlanner.UnsupportedHlsSourceException ex) {
            deleteLocalCheckpointForKey(missingCheckpointKey);
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, createdStagingRenditionIds, ex.getMessage());
            throw new UnsupportedHlsSourceMediaException("Unsupported incremental HLS source: " + ex.getMessage(), ex);
        } catch (IOException ex) {
            if (checkpointRetained && progressTracker != null) {
                progressTracker.markUploadFailedCheckpointRetained(null);
            }
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, checkpointRetained ? List.of() : createdStagingRenditionIds, ex.getMessage());
            throw new HlsLocalPackagingException("Incremental HLS packaging failed: " + ex.getMessage(), ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, checkpointRetained ? List.of() : createdStagingRenditionIds, ex.getMessage());
            throw new HlsLocalPackagingException("Incremental HLS packaging interrupted.", ex);
        } catch (TimeoutException ex) {
            cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                    reservationToken, checkpointRetained ? List.of() : createdStagingRenditionIds, ex.getMessage());
            throw new HlsLocalPackagingException("Incremental HLS packaging timed out.", ex);
        } catch (RuntimeException ex) {
            if (!committed) {
                if (checkpointRetained && progressTracker != null) {
                    progressTracker.markUploadFailedCheckpointRetained(null);
                }
                cleanupFailedAttempt(lease.assetId(), candidatePackageStaged ? candidatePkgId : null,
                        reservationToken, checkpointRetained ? List.of() : createdStagingRenditionIds, ex.getMessage());
            }
            throw ex;
        }
    }

    private void refreshReusedReceiptsIfNeeded(
            Map<String, MediaHlsVideoRendition> reusableByTier,
            Map<UUID, RemoteVerificationReceipt> receiptsByRenditionId,
            ClaimedVideoPackagingLease lease,
            String leaseToken,
            HybridHlsAudioPackagingCoordinator.LeaseFencingCheck leaseCheck,
            BooleanSupplier cancelCheck,
            AtomicInteger listCountRef,
            AtomicInteger getCountRef,
            boolean forceRefreshAll
    ) {
        assertOutsideTransaction("refreshReusedReceiptsIfNeeded");
        if (reusableByTier == null || reusableByTier.isEmpty()) {
            return;
        }
        Instant checkNow = clockPort.now();
        for (Map.Entry<String, MediaHlsVideoRendition> entry : reusableByTier.entrySet()) {
            requireLeaseHeld(leaseToken, leaseCheck);
            String tier = entry.getKey();
            MediaHlsVideoRendition reused = entry.getValue();
            RemoteVerificationReceipt currentReceipt = receiptsByRenditionId.get(reused.getId());
            if (!forceRefreshAll && !remoteVerificationService.needsRefreshBeforeUse(
                    reused,
                    currentReceipt,
                    checkNow,
                    HlsRenditionRemoteVerificationService.RECEIPT_REFRESH_SAFETY_MARGIN
            )) {
                continue;
            }
            ReceiptProductionResult refreshed = remoteVerificationService.produceReceipt(reused, false, cancelCheck);
            if (listCountRef != null) {
                listCountRef.addAndGet(refreshed.listRequestCount());
            }
            if (getCountRef != null) {
                getCountRef.addAndGet(refreshed.getRequestCount());
            }
            if (!refreshed.isVerified()) {
                if (refreshed.status() == ReceiptProductionStatus.MISSING_REMOTE_OBJECTS) {
                    publicationUseCase.markRenditionMissingUnverified(
                            lease.assetId(),
                            reused.getId(),
                            "Remote verification detected missing objects during receipt refresh: "
                                    + refreshed.missingRelativePaths()
                    );
                    throw new IncrementalRenditionReuseBlockedException(
                            "REMOTE_OBJECTS_MISSING",
                            true,
                            "Reusable rendition [" + reused.getId() + "] (" + tier
                                    + ") is missing required objects in remote storage during receipt refresh."
                    );
                }
                throw new IncrementalRenditionReuseBlockedException(
                        "REMOTE_VERIFICATION_FAILED_" + refreshed.status().name(),
                        refreshed.status() == ReceiptProductionStatus.CONTENT_OR_INVENTORY_MISMATCH,
                        "Remote verification failed during receipt refresh for rendition [" + reused.getId()
                                + "]: " + refreshed.detail()
                );
            }
            receiptsByRenditionId.put(reused.getId(), refreshed.receipt());
        }
    }

    private ActivationResult executeAtomicActivationWithRetry(
            ClaimedVideoPackagingLease lease,
            String workerId,
            UUID candidatePkgId,
            TrackPackageRecord verifiedReadyState,
            List<RenditionAttachmentSpec> allAttachments,
            Map<UUID, RemoteVerificationReceipt> receiptsByRenditionId,
            String reservationToken,
            boolean completeJobAtomically,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        return executeAtomicActivationWithRetry(
                lease, workerId, candidatePkgId, verifiedReadyState, allAttachments,
                new LinkedHashMap<>(receiptsByRenditionId != null ? receiptsByRenditionId : Map.of()),
                reservationToken, completeJobAtomically, audioTrackTargetProviders,
                Map.of(), null, null, () -> false, null, null
        );
    }

    private ActivationResult executeAtomicActivationWithRetry(
            ClaimedVideoPackagingLease lease,
            String workerId,
            UUID candidatePkgId,
            TrackPackageRecord verifiedReadyState,
            List<RenditionAttachmentSpec> allAttachments,
            Map<UUID, RemoteVerificationReceipt> receiptsByRenditionId,
            String reservationToken,
            boolean completeJobAtomically,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            Map<String, MediaHlsVideoRendition> reusableByTier,
            String leaseToken,
            HybridHlsAudioPackagingCoordinator.LeaseFencingCheck leaseCheck,
            BooleanSupplier cancelCheck,
            AtomicInteger listCountRef,
            AtomicInteger getCountRef
    ) {
        final Set<UUID> discoveredAudioAssets = new LinkedHashSet<>();
        if (lease.expectedActiveVideoPackageId() != null) {
            for (TrackPackageRecord audioPkg : trackPackagePort
                    .findReadyAudioPackagesTargetingVideoPackage(lease.expectedActiveVideoPackageId())) {
                discoveredAudioAssets.add(audioPkg.assetId());
            }
        }
        for (int receiptRetry = 0; receiptRetry <= 1; receiptRetry++) {
            try {
                final Map<UUID, RemoteVerificationReceipt> receiptsSnapshot = Map.copyOf(receiptsByRenditionId);
                return CompleteVerifiedIncrementalHlsPublicationUseCase.executeWithBoundedLockRetry(
                        CompleteVerifiedIncrementalHlsPublicationUseCase.DEFAULT_MAX_DEADLOCK_RETRIES,
                        () -> {
                            try {
                                return publicationUseCase.activateVerifiedImmutableVideoPackageAtomically(
                                        lease.assetId(),
                                        lease.jobId(),
                                        lease.packageId(),
                                        workerId,
                                        lease.leaseGeneration(),
                                        lease.sourceVersionId(),
                                        lease.sourceVersionNumber(),
                                        lease.expectedActiveVideoPackageId(),
                                        lease.expectedActiveVideoPackageVersion(),
                                        candidatePkgId,
                                        verifiedReadyState,
                                        allAttachments,
                                        receiptsSnapshot,
                                        reservationToken,
                                        discoveredAudioAssets,
                                        completeJobAtomically,
                                        audioTrackTargetProviders
                                );
                            } catch (AudioDependencyLockSetChangedException lockSetChanged) {
                                discoveredAudioAssets.addAll(lockSetChanged.missingAudioAssetIds());
                                throw lockSetChanged;
                            }
                        }
                );
            } catch (CompleteVerifiedIncrementalHlsPublicationUseCase.RemoteReceiptExpiredBeforeActivationException expired) {
                if (receiptRetry >= 1) {
                    throw new IncrementalRenditionReuseBlockedException(
                            "REMOTE_RECEIPT_EXPIRED",
                            false,
                            "Remote verification receipt expired repeatedly before atomic activation: " + expired.getMessage()
                    );
                }
                requireLeaseHeld(leaseToken, leaseCheck);
                refreshReusedReceiptsIfNeeded(
                        reusableByTier, receiptsByRenditionId, lease, leaseToken, leaseCheck, cancelCheck,
                        listCountRef, getCountRef, true
                );
            }
        }
        throw new IllegalStateException("Incremental activation retry loop terminated unexpectedly.");
    }

    private record UploadedRenditionBundle(
            MediaHlsVideoRendition verifiedRendition,
            HlsRenditionUploadResult uploadResult
    ) {
    }

    private List<UploadedRenditionBundle> uploadCheckpointSpecs(
            ClaimedVideoPackagingLease lease,
            String workerId,
            ContentHash verifiedSourceSha256,
            String bucket,
            HlsEncodingProfile encodingProfile,
            String effectivePreset,
            int segmentDurationSeconds,
            List<CheckpointRenditionSpec> specsToUpload,
            BooleanSupplier cancelCheck,
            HlsPackagingProgressTracker progressTracker,
            List<UUID> createdStagingRenditionIds,
            List<MediaHlsVideoRendition> verifiedRenditions
    ) {
        List<UploadedRenditionBundle> bundles = new ArrayList<>(specsToUpload.size());
        int totalBatchFiles = 1 + specsToUpload.stream()
                .mapToInt(s -> s.metadata().objectInventory().objectCount())
                .sum();
        long totalBatchBytes = specsToUpload.stream()
                .mapToLong(s -> s.metadata().objectInventory().totalSizeBytes())
                .sum();
        AtomicInteger batchUploadedFiles = new AtomicInteger(0);
        AtomicLong batchUploadedBytes = new AtomicLong(0L);
        if (progressTracker != null) {
            progressTracker.recordBatchUploadProgress(0, 0L, totalBatchFiles, totalBatchBytes, null, 0, null);
        }

        for (CheckpointRenditionSpec spec : specsToUpload) {
            if (cancelCheck != null && cancelCheck.getAsBoolean()) {
                throw new HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException(
                        "Stale or lost worker lease before uploading rendition for job [" + lease.jobId() + "]."
                );
            }
            ExtractedRenditionMetadata extracted = spec.metadata();
            AtomicInteger tierUploadedSegs = new AtomicInteger(0);
            int tierTotalSegs = extracted.segmentCount();
            BiConsumer<String, Long> uploadObserver = (relPath, sizeBytes) -> {
                int doneFiles = batchUploadedFiles.incrementAndGet();
                long doneBytes = batchUploadedBytes.addAndGet(Math.max(0L, sizeBytes));
                int tierDone = relPath != null && relPath.endsWith(".m4s")
                        ? tierUploadedSegs.incrementAndGet()
                        : tierUploadedSegs.get();
                if (progressTracker != null) {
                    progressTracker.recordBatchUploadProgress(
                            doneFiles,
                            doneBytes,
                            Math.max(0, totalBatchFiles - doneFiles),
                            Math.max(0L, totalBatchBytes - doneBytes),
                            extracted.qualityTier(),
                            tierDone,
                            tierTotalSegs
                    );
                }
            };
            UploadedRenditionBundle bundle = persistUploadAndVerifyNewRendition(
                    lease,
                    workerId,
                    spec.renditionId(),
                    spec.renditionUuid(),
                    verifiedSourceSha256,
                    bucket,
                    encodingProfile,
                    effectivePreset,
                    segmentDurationSeconds,
                    extracted,
                    cancelCheck,
                    createdStagingRenditionIds,
                    uploadObserver
            );
            verifiedRenditions.add(bundle.verifiedRendition());
            bundles.add(bundle);
        }
        return bundles;
    }

    private UploadedRenditionBundle persistUploadAndVerifyNewRendition(
            ClaimedVideoPackagingLease lease,
            ContentHash sourceContentSha256,
            String bucket,
            HlsEncodingProfile effectiveProfile,
            String effectivePreset,
            int effectiveSegDur,
            ExtractedRenditionMetadata extracted,
            BooleanSupplier cancelCheck,
            List<UUID> createdStagingRenditionIds,
            BiConsumer<String, Long> onObjectUploaded
    ) {
        return persistUploadAndVerifyNewRendition(
                lease, null, UUID.randomUUID(), UUID.randomUUID(),
                sourceContentSha256, bucket, effectiveProfile, effectivePreset, effectiveSegDur,
                extracted, cancelCheck, createdStagingRenditionIds, onObjectUploaded
        );
    }

    private UploadedRenditionBundle persistUploadAndVerifyNewRendition(
            ClaimedVideoPackagingLease lease,
            String workerIdOrNull,
            UUID renditionId,
            UUID renditionUuid,
            ContentHash sourceContentSha256,
            String bucket,
            HlsEncodingProfile effectiveProfile,
            String effectivePreset,
            int effectiveSegDur,
            ExtractedRenditionMetadata extracted,
            BooleanSupplier cancelCheck,
            List<UUID> createdStagingRenditionIds,
            BiConsumer<String, Long> onObjectUploaded
    ) {
        StorageKey renditionPrefix = HlsPackageKeyValidator.buildRenditionPrefix(
                lease.assetId(), lease.sourceVersionNumber(), renditionUuid, storageKeyFormat
        );
        StorageKey playlistKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(renditionPrefix, "playlist.m3u8");
        StorageKey initKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(renditionPrefix, extracted.initFileName());
        String attemptFenceToken = buildAttemptToken("rnd", lease.jobId(), lease.leaseGeneration());

        Instant createdNow = clockPort.now();
        MediaHlsVideoRendition staging = MediaHlsVideoRendition.createStaging(
                renditionId,
                renditionUuid,
                lease.assetId(),
                lease.sourceVersionId(),
                lease.sourceVersionNumber(),
                sourceContentSha256,
                extracted.qualityTier(),
                effectiveProfile,
                effectivePreset,
                effectiveSegDur,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                bucket,
                renditionPrefix,
                playlistKey,
                initKey,
                attemptFenceToken,
                createdNow
        );
        MediaHlsVideoRendition persisted = workerIdOrNull != null
                ? publicationUseCase.adoptOrSaveStagingRenditionForActiveLease(
                        lease.assetId(), lease.jobId(), workerIdOrNull, lease.leaseGeneration(), staging, attemptFenceToken)
                : publicationUseCase.saveStagingRendition(staging);
        if (persisted.getStatus() == com.universe.media.domain.HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
            ReceiptProductionResult verifyExisting = remoteVerificationService.produceReceipt(persisted, false, cancelCheck);
            if (!verifyExisting.isVerified()) {
                publicationUseCase.markRenditionMissingUnverified(
                        lease.assetId(),
                        persisted.getId(),
                        "Checkpoint-referenced verified rendition missing/corrupted remotely: " + verifyExisting.detail()
                );
                throw new IncrementalRenditionReuseBlockedException(
                        "CHECKPOINT_RENDITION_REMOTE_MISSING",
                        true,
                        "Rendition [" + persisted.getId() + "] missing in R2 during checkpoint reuse: " + verifyExisting.detail()
                );
            }
            ContentHash playlistSha = extracted.objectInventory().entries().stream()
                    .filter(e -> "playlist.m3u8".equals(e.relativePath()))
                    .map(HlsRenditionObjectInventory.Entry::sha256)
                    .findFirst()
                    .orElse(extracted.objectInventory().canonicalInventoryDigest());
            HlsRenditionUploadResult skippedUpload = new HlsRenditionUploadResult(
                    persisted.getRenditionPrefix(),
                    playlistSha,
                    extracted.initSegmentSha256(),
                    extracted.objectInventory().canonicalInventoryDigest(),
                    persisted.getObjectCount() != null ? persisted.getObjectCount() : 0,
                    persisted.getTotalSizeBytes() != null ? persisted.getTotalSizeBytes() : 0L,
                    0,
                    verifyExisting.listRequestCount(),
                    verifyExisting.getRequestCount(),
                    clockPort.now()
            );
            return new UploadedRenditionBundle(persisted, skippedUpload);
        }
        createdStagingRenditionIds.add(persisted.getId());

        HlsRenditionObjectInventory inventory = extracted.objectInventory();
        List<RenditionObjectToUpload> objects = new ArrayList<>(inventory.objectCount());
        for (int i = 0; i < inventory.entries().size(); i++) {
            HlsRenditionObjectInventory.Entry entry = inventory.entries().get(i);
            Path localFile = extracted.localFilesInInventoryOrder().get(i);
            StorageKey objKey = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(renditionPrefix, entry.relativePath());
            HlsArtifactType type;
            com.universe.media.domain.MimeType mime;
            if ("playlist.m3u8".equals(entry.relativePath())) {
                type = HlsArtifactType.MEDIA_PLAYLIST;
                mime = HlsPackageKeyValidator.MIME_HLS_PLAYLIST;
            } else if (entry.relativePath().endsWith(".mp4")) {
                type = HlsArtifactType.INIT_SEGMENT;
                mime = HlsPackageKeyValidator.MIME_FMP4_INIT;
            } else {
                type = HlsArtifactType.MEDIA_SEGMENT;
                mime = HlsPackageKeyValidator.MIME_FMP4_SEGMENT;
            }
            objects.add(new RenditionObjectToUpload(
                    entry.relativePath(), objKey, entry.sizeBytes(), entry.sha256(), type, mime, localFile
            ));
        }

        HlsRenditionUploadResult uploadResult = storagePort.uploadImmutableRendition(
                new HlsRenditionUploadCommand(
                        HlsStorageDestination.PUBLIC_HLS,
                        bucket,
                        lease.assetId(),
                        lease.sourceVersionNumber(),
                        renditionUuid,
                        renditionPrefix,
                        playlistKey,
                        initKey,
                        attemptFenceToken,
                        inventory,
                        objects,
                        cancelCheck,
                        onObjectUploaded
                )
        );

        VerifiedRenditionEvidence evidence = new VerifiedRenditionEvidence(
                extracted.initSegmentSha256(),
                extracted.actualCodecString(),
                extracted.actualWidth(),
                extracted.actualHeight(),
                extracted.actualFrameRate(),
                extracted.actualH264Profile(),
                extracted.actualH264Level(),
                extracted.verifiedMaxRefFrames(),
                extracted.bitstreamProvenance(),
                extracted.colorMetadataJson(),
                extracted.segmentCount(),
                extracted.durationSeconds(),
                extracted.segmentTimelineDigestSha256(),
                inventory.canonicalInventoryDigest(),
                extracted.peakBitrateBps(),
                extracted.averageBitrateBps(),
                inventory.totalSizeBytes(),
                inventory.objectCount(),
                inventory.toCanonicalJson(),
                uploadResult.verifiedAt()
        );

        MediaHlsVideoRendition verified = publicationUseCase.markRenditionVerifiedAvailable(
                lease.assetId(), persisted.getId(), attemptFenceToken, evidence
        );
        return new UploadedRenditionBundle(verified, uploadResult);
    }

    private String composeMasterManifestForSharedRenditions(
            String packagePrefix,
            List<MediaHlsVideoRendition> orderedRenditions,
            boolean independentSegments
    ) {
        List<VideoVariant> variants = new ArrayList<>(orderedRenditions.size());
        for (MediaHlsVideoRendition r : orderedRenditions) {
            long bw = r.getPeakBitrateBps() != null && r.getPeakBitrateBps() > 0L ? r.getPeakBitrateBps() : 2_000_000L;
            Long avgBw = r.getAverageBitrateBps() != null && r.getAverageBitrateBps() > 0L
                    ? Math.min(bw, r.getAverageBitrateBps())
                    : null;
            String res = (r.getActualWidth() != null && r.getActualHeight() != null)
                    ? (r.getActualWidth() + "x" + r.getActualHeight())
                    : null;
            variants.add(new VideoVariant(
                    bw,
                    res,
                    r.getActualCodecString(),
                    "playlist.m3u8",
                    avgBw,
                    r.getRenditionPrefix().value(),
                    r.getActualFrameRate()
            ));
        }
        return storagePort.resolvePublicCdnBaseUrl()
                .map(cdn -> manifestComposer.composeSharedVideoOnlyMaster(cdn, variants, independentSegments))
                .orElseGet(() -> manifestComposer.composeSharedVideoOnlyMasterRelative(packagePrefix, variants, independentSegments));
    }

    static String buildSharedRenditionsJson(
            HlsEncodingProfile profile,
            int segDur,
            String effectivePreset,
            List<MediaHlsVideoRendition> orderedRenditions
    ) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"profile\":\"").append(profile.id())
                .append("\",\"segDur\":").append(segDur);
        if (effectivePreset != null && !effectivePreset.isBlank()) {
            sb.append(",\"preset\":\"").append(effectivePreset).append('"');
        }
        sb.append(",\"layout\":\"").append(HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS.name())
                .append("\",\"video\":[");
        for (int i = 0; i < orderedRenditions.size(); i++) {
            MediaHlsVideoRendition r = orderedRenditions.get(i);
            if (i > 0) {
                sb.append(',');
            }
            String initName = r.getInitSegmentKey().value().substring(r.getRenditionPrefix().value().length());
            sb.append("{\"tier\":\"").append(r.getQualityTier())
                    .append("\",\"renditionId\":\"").append(r.getId())
                    .append("\",\"renditionPrefix\":\"").append(r.getRenditionPrefix().value())
                    .append("\",\"playlist\":\"playlist.m3u8")
                    .append("\",\"init\":\"").append(initName)
                    .append("\",\"w\":").append(r.getActualWidth())
                    .append(",\"h\":").append(r.getActualHeight())
                    .append(",\"fps\":").append(String.format(Locale.ROOT, "%.3f", r.getActualFrameRate()))
                    .append(",\"codecs\":\"").append(r.getActualCodecString())
                    .append("\",\"level\":\"").append(r.getActualH264Level())
                    .append("\",\"bandwidth\":").append(r.getPeakBitrateBps());
            if (r.getAverageBitrateBps() != null && r.getAverageBitrateBps() > 0L) {
                sb.append(",\"avgBandwidth\":").append(r.getAverageBitrateBps());
            }
            sb.append('}');
        }
        sb.append("]}");
        String json = sb.toString();
        if (json.length() > MAX_RENDITIONS_JSON_LENGTH) {
            throw new IllegalStateException(
                    "Shared package renditionsJson length (" + json.length()
                            + ") exceeds column budget (" + MAX_RENDITIONS_JSON_LENGTH + "); refusing silent truncation."
            );
        }
        return json;
    }

    private static String buildSharedPackageArtifactsJson(
            String masterManifestKey,
            long masterSizeBytes,
            String masterSha256,
            List<MediaHlsVideoRendition> renditions
    ) {
        return buildSharedPackageArtifactsJson(null, masterManifestKey, masterSizeBytes, masterSha256, renditions);
    }

    private static String buildSharedPackageArtifactsJson(
            UUID jobId,
            String masterManifestKey,
            long masterSizeBytes,
            String masterSha256,
            List<MediaHlsVideoRendition> renditions
    ) {
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"layout\":\"SHARED_IMMUTABLE_RENDITIONS\"");
        if (jobId != null) {
            sb.append(",\"jobId\":\"").append(jobId).append('"');
        }
        sb.append(",\"masterManifest\":{\"key\":\"")
                .append(masterManifestKey)
                .append("\",\"sizeBytes\":").append(masterSizeBytes)
                .append(",\"sha256\":\"").append(masterSha256)
                .append("\"},\"renditionIds\":[");
        for (int i = 0; i < renditions.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(renditions.get(i).getId()).append('"');
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String buildInitialProcessingArtifactsJson(UUID jobId) {
        return "{\"layout\":\"SHARED_IMMUTABLE_RENDITIONS\",\"jobId\":\"" + jobId + "\"}";
    }

    private static TrackPackageRecord buildProcessingCandidateRecord(
            UUID candidatePkgId,
            ClaimedVideoPackagingLease lease,
            UUID candidatePkgUuid,
            String bucket,
            StorageKey packagePrefix,
            StorageKey masterManifestKey,
            HlsEncodingProfile effectiveProfile,
            int effectiveSegDur,
            String effectivePreset,
            Instant now
    ) {
        return new TrackPackageRecord(
                candidatePkgId,
                lease.assetId(),
                lease.sourceVersionId(),
                lease.sourceVersionNumber(),
                candidatePkgUuid,
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID.value(),
                bucket,
                packagePrefix.value(),
                masterManifestKey.value(),
                null,
                null,
                effectiveSegDur,
                null,
                null,
                null,
                null,
                buildInitialProcessingArtifactsJson(lease.jobId()),
                0L,
                0,
                "PROCESSING",
                now,
                null,
                null,
                effectiveProfile.id(),
                effectivePreset,
                HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS,
                null
        );
    }

    private static List<RenditionAttachmentSpec> buildSortedAttachmentSpecs(List<MediaHlsVideoRendition> orderedRenditions) {
        List<RenditionAttachmentSpec> specs = new ArrayList<>(orderedRenditions.size());
        for (MediaHlsVideoRendition r : orderedRenditions) {
            specs.add(new RenditionAttachmentSpec(r.getId(), tierRank(r.getQualityTier())));
        }
        return List.copyOf(specs);
    }

    private static boolean verifyAudioPackagesTimelineCompatible(
            List<TrackPackageRecord> dependentAudioPackages,
            int expectedSegDur,
            double videoDurationSeconds
    ) {
        for (TrackPackageRecord audioPkg : dependentAudioPackages) {
            if (audioPkg.segmentDurationSeconds() != expectedSegDur) {
                return false;
            }
            if (audioPkg.durationSeconds() == null || !Double.isFinite(audioPkg.durationSeconds())) {
                return false;
            }
            if (Math.abs(audioPkg.durationSeconds() - videoDurationSeconds)
                    > HlsLadderPlanner.DEFAULT_MAX_DURATION_DRIFT_SECONDS) {
                return false;
            }
        }
        return true;
    }

    private void cleanupFailedAttempt(
            UUID assetId,
            UUID candidatePkgId,
            String reservationToken,
            List<UUID> stagingRenditionIds,
            String reason
    ) {
        try {
            if (candidatePkgId != null) {
                publicationUseCase.releaseFailedCandidateAttempt(assetId, candidatePkgId, reservationToken, reason);
            }
        } catch (RuntimeException cleanupEx) {
            log.warn("Failed releasing candidate package [{}] refs during abort cleanup: {}",
                    candidatePkgId, cleanupEx.getMessage());
        }
        for (UUID stagingId : stagingRenditionIds) {
            try {
                publicationUseCase.markStagingRenditionFailedAbandoned(assetId, stagingId, reason);
            } catch (RuntimeException cleanupEx) {
                log.warn("Failed marking staging rendition [{}] FAILED_ABANDONED: {}",
                        stagingId, cleanupEx.getMessage());
            }
        }
    }

    public MediaVideoPackagingJob completeIncrementalJobAfterAudioReady(
            ClaimedVideoPackagingLease lease,
            String workerId,
            UUID activeVideoPackageId,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        assertOutsideTransaction("completeIncrementalJobAfterAudioReady");
        return CompleteVerifiedIncrementalHlsPublicationUseCase.executeWithBoundedLockRetry(
                3,
                () -> publicationUseCase.completeJobAfterAudioReady(
                        lease.assetId(),
                        lease.jobId(),
                        lease.packageId(),
                        workerId,
                        lease.leaseGeneration(),
                        lease.sourceVersionNumber(),
                        activeVideoPackageId,
                        audioTrackTargetProviders
                )
        );
    }

    private static Path resolveTierDirectory(Path packageRoot, String tierLabel, HlsStorageKeyFormat keyFormat) {
        Path compact = packageRoot.resolve(tierLabel);
        if (Files.isDirectory(compact)) {
            return compact;
        }
        Path legacy = packageRoot.resolve("video").resolve(tierLabel);
        if (Files.isDirectory(legacy)) {
            return legacy;
        }
        throw new IllegalStateException(
                "Could not locate encoded tier directory for '" + tierLabel + "' under " + packageRoot
                        + " (keyFormat=" + keyFormat + ")."
        );
    }

    private static int tierRank(String tier) {
        int idx = CANONICAL_TIER_ORDER.indexOf(tier);
        return idx >= 0 ? idx : 99;
    }

    private static String buildAttemptToken(String prefix, UUID jobId, long leaseGen) {
        String raw = prefix + ":" + jobId.toString().substring(0, 18) + ":g" + leaseGen + ":"
                + UUID.randomUUID().toString().substring(0, 8);
        return raw.length() <= 64 ? raw : raw.substring(0, 64);
    }

    private static void requireLeaseHeld(String leaseToken, HybridHlsAudioPackagingCoordinator.LeaseFencingCheck leaseCheck) {
        if (leaseCheck != null && !leaseCheck.isLeaseStillHeld(leaseToken)) {
            throw new HybridHlsAudioPackagingCoordinator.StalePackagingLeaseException(
                    "Stale or lost worker lease: " + leaseToken
            );
        }
    }

    private static void assertOutsideTransaction(String opName) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "IncrementalHlsRenditionCoordinator." + opName
                            + " must run strictly outside any active DB transaction."
            );
        }
    }

    private static ContentHash sha256Bytes(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return ContentHash.of(HexFormat.of().formatHex(digest).toLowerCase(Locale.ROOT));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable.", e);
        }
    }
}
