package com.universe.media.application.hls;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.hls.HlsRenditionOwnershipService.PublicationAttemptReleaseAuthorization;
import com.universe.media.application.hls.HlsRenditionOwnershipService.RenditionAttachmentSpec;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsRenditionReusePolicy.RemoteVerificationReceipt;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.media.infrastructure.hls.HlsLadderPlanner;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Atomic, fenced transactional publication service for immutable shared-rendition HLS packages
 * (initial immutable publication, incremental missing-tier addition, and explicit delivery recovery)
 * in MS08-VIDEO-OPTIMIZATION04B.
 *
 * <p><strong>Unified Global Lock Order (Deadlock Prevention):</strong>
 * <ol>
 *     <li>{@code T1}: {@code MediaAsset(s)} locked in deterministic UUID string ASC order
 *         ({@code videoAssetId} plus pre-discovered dependent {@code AUDIO_ONLY} asset IDs).</li>
 *     <li>{@code T2}: {@code MediaVideoPackagingJob FOR UPDATE}.</li>
 *     <li>{@code T5}: Consumer candidate packaging fence check.</li>
 *     <li>{@code T7-1}: {@code MediaVideoHlsPackage FOR UPDATE} (when completing job atomically).</li>
 *     <li>{@code T7-2}: {@code MediaHlsTrackPackage(s) FOR UPDATE ORDER BY id ASC} (video packages +
 *         dependent READY {@code AUDIO_ONLY} packages).</li>
 *     <li>{@code T8}: {@code MediaHlsVideoRendition(s) FOR UPDATE ORDER BY id ASC}.</li>
 *     <li>{@code T9}: {@code MediaHlsPackageRenditionRef(s) FOR UPDATE} via {@link HlsRenditionOwnershipService}.</li>
 * </ol>
 *
 * <p>Executes the entire activation cutover (attach refs, supersede prior package, transition prior
 * refs to {@code ROLLBACK_RETAINED}, promote candidate {@code PROCESSING -> READY}, promote candidate
 * refs {@code IN_PROGRESS_PUBLICATION -> ACTIVE_PACKAGE}, rebind compatible dependent audio packages
 * with audit history, and optionally complete job) inside ONE atomic database transaction without
 * {@code REQUIRES_NEW} splits or remote I/O.
 */
@Service
public class CompleteVerifiedIncrementalHlsPublicationUseCase {

    public static final int DEFAULT_MAX_DEADLOCK_RETRIES = 3;
    public static final String AUDIO_TRANSITION_INCREMENTAL_ACTIVATION = "INCREMENTAL_ACTIVATION";

    private static final String INCREMENTAL_TRACKING_ATTEMPT_NOTE =
            "Completed via immutable shared-rendition Hybrid HLS track package (media_hls_track_packages).";

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final MediaHlsVideoRenditionPort renditionPort;
    private final HlsRenditionOwnershipService ownershipService;
    private final HlsRenditionRemoteVerificationService remoteVerificationService;
    private final ClockPort clockPort;

    @Autowired
    public CompleteVerifiedIncrementalHlsPublicationUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            HlsRenditionOwnershipService ownershipService,
            HlsRenditionRemoteVerificationService remoteVerificationService,
            ClockPort clockPort
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort, "mediaAssetRepositoryPort cannot be null."
        );
        this.mediaAssetVersionRepositoryPort = mediaAssetVersionRepositoryPort;
        this.packagingJobRepositoryPort = Objects.requireNonNull(
                packagingJobRepositoryPort, "packagingJobRepositoryPort cannot be null."
        );
        this.hlsPackageRepositoryPort = Objects.requireNonNull(
                hlsPackageRepositoryPort, "hlsPackageRepositoryPort cannot be null."
        );
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
        this.renditionPort = Objects.requireNonNull(renditionPort, "renditionPort cannot be null.");
        this.ownershipService = Objects.requireNonNull(ownershipService, "ownershipService cannot be null.");
        this.remoteVerificationService = Objects.requireNonNull(
                remoteVerificationService, "remoteVerificationService cannot be null."
        );
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
    }

    public record ActivationResult(
            TrackPackageRecord activeVideoPackage,
            UUID supersededVideoPackageId,
            int reboundAudioPackageCount,
            MediaVideoPackagingJob completedJobOrNull
    ) {
    }

    /**
     * Transient retryable conflict thrown strictly inside the atomic activation transaction if a
     * concurrently committed {@code AUDIO_ONLY} package targeting {@code P1} belongs to an audio
     * asset that was not yet included in the deterministic {@code T1} lock set.
     */
    public static final class AudioDependencyLockSetChangedException extends RuntimeException {
        private final Set<UUID> missingAudioAssetIds;

        public AudioDependencyLockSetChangedException(Set<UUID> missingAudioAssetIds) {
            super("Concurrent audio dependency appeared before lock acquisition: " + missingAudioAssetIds);
            this.missingAudioAssetIds = Set.copyOf(missingAudioAssetIds);
        }

        public Set<UUID> missingAudioAssetIds() {
            return missingAudioAssetIds;
        }
    }

    /**
     * Persists a newly staged {@code STAGING} video rendition in a short transaction before remote upload.
     */
    @Transactional
    public MediaHlsVideoRendition saveStagingRendition(MediaHlsVideoRendition stagingRendition) {
        Objects.requireNonNull(stagingRendition, "stagingRendition cannot be null.");
        HlsPackageKeyValidator.validateRenditionOwnership(
                stagingRendition.getAssetId(),
                stagingRendition.getSourceVersionNumber(),
                stagingRendition.getRenditionUuid(),
                stagingRendition.getStorageProviderId(),
                stagingRendition.getStorageBucketName(),
                stagingRendition.getRenditionPrefix(),
                stagingRendition.getPlaylistKey(),
                stagingRendition.getInitSegmentKey()
        );
        return renditionPort.save(stagingRendition);
    }

    /**
     * Seals a verified rendition {@code STAGING -> VERIFIED_AVAILABLE} in a short transaction after
     * upload &amp; remote verification succeed.
     */
    @Transactional
    public MediaHlsVideoRendition markRenditionVerifiedAvailable(
            UUID assetId,
            UUID renditionId,
            String expectedAttemptFenceToken,
            MediaHlsVideoRendition.VerifiedRenditionEvidence evidence
    ) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        Objects.requireNonNull(renditionId, "renditionId cannot be null.");
        Objects.requireNonNull(evidence, "evidence cannot be null.");
        mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));
        MediaHlsVideoRendition locked = renditionPort.findByIdForUpdate(renditionId)
                .orElseThrow(() -> new IllegalStateException("Staging rendition not found: " + renditionId));
        if (!assetId.equals(locked.getAssetId())) {
            throw new IllegalArgumentException("Rendition [" + renditionId + "] does not belong to asset [" + assetId + "].");
        }
        locked.markVerifiedAvailable(expectedAttemptFenceToken, evidence, clockPort.now());
        return renditionPort.save(locked);
    }

    /**
     * Marks a failed {@code STAGING} rendition {@code FAILED_ABANDONED} without touching any verified
     * or shared rendition.
     */
    @Transactional
    public void markStagingRenditionFailedAbandoned(UUID assetId, UUID renditionId, String reason) {
        if (assetId == null || renditionId == null) {
            return;
        }
        mediaAssetRepositoryPort.findByIdForUpdate(assetId);
        Optional<MediaHlsVideoRendition> lockedOpt = renditionPort.findByIdForUpdate(renditionId);
        if (lockedOpt.isEmpty()) {
            return;
        }
        MediaHlsVideoRendition locked = lockedOpt.get();
        if (locked.getStatus() == HlsVideoRenditionStatus.STAGING) {
            locked.markFailedAbandoned(reason != null ? reason : "Staging rendition attempt failed.", clockPort.now());
            renditionPort.save(locked);
        }
    }

    /**
     * Marks a previously verified rendition {@code MISSING_UNVERIFIED} when bounded remote inspection
     * observes missing physical objects, ensuring fail-closed reuse rejection on subsequent attempts.
     */
    @Transactional
    public void markRenditionMissingUnverified(UUID assetId, UUID renditionId, String reason) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        Objects.requireNonNull(renditionId, "renditionId cannot be null.");
        mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));
        MediaHlsVideoRendition locked = renditionPort.findByIdForUpdate(renditionId)
                .orElseThrow(() -> new IllegalArgumentException("Rendition not found: " + renditionId));
        if (!assetId.equals(locked.getAssetId())) {
            throw new IllegalArgumentException("Rendition [" + renditionId + "] does not belong to asset [" + assetId + "].");
        }
        if (locked.getStatus() == HlsVideoRenditionStatus.VERIFIED_AVAILABLE
                || locked.getStatus() == HlsVideoRenditionStatus.STAGING) {
            locked.markMissingUnverified(reason, clockPort.now());
            renditionPort.save(locked);
        }
    }

    /**
     * Stages a {@code PROCESSING} candidate {@code VIDEO_ONLY} track package ({@code SHARED_IMMUTABLE_RENDITIONS})
     * and acquires protective {@code IN_PROGRESS_PUBLICATION} references on all reusable renditions
     * BEFORE long-running FFmpeg encoding begins so concurrent cleanup cannot reserve or drop them.
     */
    @Transactional
    public TrackPackageRecord stageCandidatePackageAndProtectReusableRenditions(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedSourceVersionId,
            int expectedVideoVersionNumber,
            TrackPackageRecord processingCandidate,
            List<RenditionAttachmentSpec> reusableAttachments,
            String reservationToken,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(processingCandidate, "processingCandidate cannot be null.");
        if (!"PROCESSING".equals(processingCandidate.status())
                || processingCandidate.effectiveStorageLayout() != HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS) {
            throw new IllegalArgumentException(
                    "Staged candidate package must be PROCESSING with SHARED_IMMUTABLE_RENDITIONS layout."
            );
        }

        // T1 -> T2 -> T5
        MediaAsset videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));
        Instant lockedNow = clockPort.now();
        validateAuthoritativeLeaseAndVersion(
                videoAsset, job, attemptPackageId, workerId, expectedLeaseGeneration, expectedSourceVersionId,
                expectedVideoVersionNumber, lockedNow
        );
        enforceCandidatePackagingFence(videoAsset, job, audioTrackTargetProviders);

        // T7-2: persist PROCESSING candidate package
        TrackPackageRecord savedProcessing = trackPackagePort.saveNewProcessingPackage(processingCandidate);

        // T8 -> T9: acquire IN_PROGRESS_PUBLICATION protection on all reusable renditions immediately
        if (reusableAttachments != null && !reusableAttachments.isEmpty()) {
            ownershipService.attachVerifiedRenditionsToPackage(
                    videoAssetId,
                    savedProcessing.id(),
                    reusableAttachments,
                    HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION,
                    reservationToken
            );
        }
        return savedProcessing;
    }

    /**
     * Releases ONLY this attempt's {@code IN_PROGRESS_PUBLICATION} references and marks the
     * {@code PROCESSING} candidate package {@code ABANDONED} when encoding, upload, verification,
     * or activation fails. Never releases another attempt's references and never touches {@code P1}.
     */
    @Transactional
    public void releaseFailedCandidateAttempt(
            UUID videoAssetId,
            UUID candidatePackageId,
            String reservationToken,
            String failureReason
    ) {
        if (videoAssetId == null || candidatePackageId == null) {
            return;
        }
        mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId);
        List<TrackPackageRecord> lockedPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(videoAssetId);
        Optional<TrackPackageRecord> candidateOpt = lockedPackages.stream()
                .filter(p -> candidatePackageId.equals(p.id()))
                .findFirst();
        if (candidateOpt.isEmpty()) {
            return;
        }
        TrackPackageRecord candidate = candidateOpt.get();
        if (!"PROCESSING".equals(candidate.status())
                && !"FAILED".equals(candidate.status())
                && !"ABANDONED".equals(candidate.status())) {
            return;
        }
        Instant now = clockPort.now();
        if ("PROCESSING".equals(candidate.status())) {
            trackPackagePort.markAbandonedWithoutRemoteDelete(
                    candidatePackageId,
                    failureReason != null ? failureReason : "Incremental publication candidate aborted before activation.",
                    now,
                    now.plus(CompleteVerifiedHybridHlsPackagingJobUseCase.SUPERSEDED_RETENTION_GRACE)
            );
        }
        List<MediaHlsPackageRenditionRef> refs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(candidatePackageId);
        if (!refs.isEmpty()) {
            ownershipService.releaseReferencesForRetiredPackage(
                    videoAssetId,
                    candidatePackageId,
                    new PublicationAttemptReleaseAuthorization(reservationToken)
            );
        }
    }

    /**
     * Executes the complete atomic activation cutover in ONE single database transaction under the
     * unified Global Lock Order. Must never invoke remote storage or FFmpeg.
     */
    @Transactional
    public ActivationResult activateVerifiedImmutableVideoPackageAtomically(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedSourceVersionId,
            int expectedVideoVersionNumber,
            UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersion,
            UUID candidatePackageId,
            TrackPackageRecord verifiedReadyState,
            List<RenditionAttachmentSpec> allTargetAttachments,
            Map<UUID, RemoteVerificationReceipt> reusedRenditionReceipts,
            String reservationToken,
            Set<UUID> preLockedAudioAssetIds,
            boolean completeJobAtomically,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(attemptPackageId, "attemptPackageId cannot be null.");
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        Objects.requireNonNull(expectedSourceVersionId, "expectedSourceVersionId cannot be null.");
        Objects.requireNonNull(candidatePackageId, "candidatePackageId cannot be null.");
        Objects.requireNonNull(verifiedReadyState, "verifiedReadyState cannot be null.");
        Objects.requireNonNull(allTargetAttachments, "allTargetAttachments cannot be null.");
        if (allTargetAttachments.isEmpty()) {
            throw new IllegalArgumentException("At least one rendition attachment is required for activation.");
        }
        if (verifiedReadyState.effectiveStorageLayout() != HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS) {
            throw new IllegalArgumentException("Activation requires SHARED_IMMUTABLE_RENDITIONS storage layout.");
        }

        // T1: Lock all MediaAssets (video + pre-discovered dependent audio assets) in deterministic UUID string ASC order
        Set<UUID> allAssetIdsToLock = new LinkedHashSet<>();
        allAssetIdsToLock.add(videoAssetId);
        if (preLockedAudioAssetIds != null) {
            allAssetIdsToLock.addAll(preLockedAudioAssetIds);
        }
        List<UUID> sortedAssetIds = allAssetIdsToLock.stream()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        Map<UUID, MediaAsset> lockedAssets = new HashMap<>(sortedAssetIds.size());
        for (UUID assetIdToLock : sortedAssetIds) {
            MediaAsset locked = mediaAssetRepositoryPort.findByIdForUpdate(assetIdToLock)
                    .orElseThrow(() -> new MediaAssetNotFoundException(assetIdToLock));
            lockedAssets.put(assetIdToLock, locked);
        }
        MediaAsset videoAsset = lockedAssets.get(videoAssetId);

        // T2: Lock packaging job
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));
        Instant lockedNow = clockPort.now();
        validateAuthoritativeLeaseAndVersion(
                videoAsset, job, attemptPackageId, workerId, expectedLeaseGeneration,
                expectedSourceVersionId, expectedVideoVersionNumber, lockedNow
        );

        // T5: Consumer candidate replacement fence
        enforceCandidatePackagingFence(videoAsset, job, audioTrackTargetProviders);

        // Authoritative candidate validation against locked job (profile, segDur, preset, codecs, renditions)
        HlsRequestedRenditions expectedJobRenditions =
                HlsRequestedRenditions.fromCanonicalCsvOrNull(job.getRequestedRenditions());
        CompleteVerifiedHybridHlsPackagingJobUseCase.validateCandidateVideoPackageAgainstLockedJob(
                job, expectedJobRenditions, verifiedReadyState
        );

        // T7-1: Lock tracking attempt package BEFORE T7-2 track packages when completing job atomically
        MediaVideoHlsPackage attemptPkg = null;
        if (completeJobAtomically) {
            attemptPkg = hlsPackageRepositoryPort.findByIdForUpdate(attemptPackageId)
                    .orElseThrow(() -> new IllegalStateException("Tracking attempt package not found: " + attemptPackageId));
            if (attemptPkg.getStatus() != MediaVideoHlsPackageStatus.PROCESSING) {
                throw new StalePackagingLeaseException(
                        "Tracking attempt package [" + attemptPackageId + "] is not PROCESSING (status="
                                + attemptPkg.getStatus() + ")."
                );
            }
        }

        // T7-2: Lock all track packages for videoAsset in deterministic id ASC order
        List<TrackPackageRecord> lockedVideoPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(videoAssetId);
        TrackPackageRecord candidatePkg = lockedVideoPackages.stream()
                .filter(p -> candidatePackageId.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "Staged candidate package [" + candidatePackageId + "] not found under asset [" + videoAssetId + "]."
                ));
        if (!"PROCESSING".equals(candidatePkg.status())) {
            throw new StalePackagingLeaseException(
                    "Staged candidate package [" + candidatePackageId + "] is no longer PROCESSING (status="
                            + candidatePkg.status() + ")."
            );
        }

        Optional<TrackPackageRecord> currentReadyOpt = lockedVideoPackages.stream()
                .filter(p -> "READY".equals(p.status())
                        && p.packageMode() == HlsPackageMode.VIDEO_ONLY
                        && p.destination() == HlsStorageDestination.PUBLIC_HLS
                        && p.sourceVersionNumber() == expectedVideoVersionNumber)
                .findFirst();

        // Stale active-package / generation fencing!
        if (job.effectiveJobIntent() == HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS) {
            if (expectedActiveVideoPackageId == null) {
                throw new IllegalStateException(
                        "Incremental activation requires non-null expectedActiveVideoPackageId."
                );
            }
            if (currentReadyOpt.isEmpty() || !expectedActiveVideoPackageId.equals(currentReadyOpt.get().id())) {
                throw new StalePackagingLeaseException(
                        "Active VIDEO_ONLY package changed concurrently before incremental activation: expected="
                                + expectedActiveVideoPackageId + ", actual="
                                + currentReadyOpt.map(TrackPackageRecord::id).orElse(null)
                );
            }
            if (expectedActiveVideoPackageVersion != null
                    && currentReadyOpt.get().persistenceVersion() != null
                    && !expectedActiveVideoPackageVersion.equals(currentReadyOpt.get().persistenceVersion())) {
                throw new StalePackagingLeaseException(
                        "Active VIDEO_ONLY package generation changed concurrently: expectedVersion="
                                + expectedActiveVideoPackageVersion + ", actualVersion="
                                + currentReadyOpt.get().persistenceVersion()
                );
            }
        } else if (expectedActiveVideoPackageId != null) {
            if (currentReadyOpt.isEmpty() || !expectedActiveVideoPackageId.equals(currentReadyOpt.get().id())) {
                throw new StalePackagingLeaseException(
                        "Expected active VIDEO_ONLY package [" + expectedActiveVideoPackageId
                                + "] changed concurrently before activation."
                );
            }
        } else if (currentReadyOpt.isPresent()) {
            throw new StalePackagingLeaseException(
                    "Unexpected concurrent READY VIDEO_ONLY package [" + currentReadyOpt.get().id()
                            + "] exists for initial immutable publication."
            );
        }

        // Lock dependent READY AUDIO_ONLY packages targeting P1 (if P1 exists)
        TrackPackageRecord priorReadyPkg = currentReadyOpt.orElse(null);
        List<TrackPackageRecord> dependentAudioPackages = List.of();
        if (priorReadyPkg != null) {
            dependentAudioPackages = trackPackagePort
                    .findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(priorReadyPkg.id());
            Set<UUID> unlockedAudioAssets = new HashSet<>();
            for (TrackPackageRecord audioPkg : dependentAudioPackages) {
                if (!lockedAssets.containsKey(audioPkg.assetId())) {
                    unlockedAudioAssets.add(audioPkg.assetId());
                }
            }
            if (!unlockedAudioAssets.isEmpty()) {
                throw new AudioDependencyLockSetChangedException(unlockedAudioAssets);
            }
            validateDependentAudioPackagesCompatibleForRebinding(
                    priorReadyPkg, verifiedReadyState, dependentAudioPackages, lockedAssets
            );
        }

        // T8: Lock all target video renditions in deterministic id ASC order and verify VERIFIED_AVAILABLE + fresh receipts
        List<UUID> sortedRenditionIds = allTargetAttachments.stream()
                .map(RenditionAttachmentSpec::renditionId)
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        List<MediaHlsVideoRendition> lockedRenditions = renditionPort.findByIdsForUpdateOrderByIdAsc(sortedRenditionIds);
        if (lockedRenditions.size() != sortedRenditionIds.size()) {
            throw new IllegalStateException("One or more target video renditions no longer exist at activation time.");
        }
        Map<UUID, RemoteVerificationReceipt> safeReceipts = reusedRenditionReceipts != null
                ? reusedRenditionReceipts
                : Map.of();
        for (MediaHlsVideoRendition rendition : lockedRenditions) {
            if (rendition.getStatus() != HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
                throw new IllegalStateException(
                        "Target video rendition [" + rendition.getId() + "] is not VERIFIED_AVAILABLE at activation (status="
                                + rendition.getStatus() + ")."
                );
            }
            if (!videoAssetId.equals(rendition.getAssetId())
                    || !expectedSourceVersionId.equals(rendition.getSourceVersionId())
                    || rendition.getSourceVersionNumber() != expectedVideoVersionNumber) {
                throw new IllegalStateException(
                        "Target video rendition [" + rendition.getId() + "] source identity mismatch at activation."
                );
            }
            RemoteVerificationReceipt receipt = safeReceipts.get(rendition.getId());
            if (receipt != null
                    && !remoteVerificationService.isReceiptStillValidForLockedRendition(rendition, receipt, lockedNow)) {
                throw new StalePackagingLeaseException(
                        "Remote verification receipt for reused rendition [" + rendition.getId()
                                + "] expired or diverged from current rendition generation before activation."
                );
            }
        }

        // T9 & ATOMIC DML CUTOVER:
        // Step A: Attach complete target rendition set (reused + newly encoded) to candidate PROCESSING package P2
        ownershipService.attachVerifiedRenditionsToPackage(
                videoAssetId,
                candidatePackageId,
                allTargetAttachments,
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION,
                reservationToken
        );

        // Step B: Supersede prior READY package P1 (frees uq_hls_track_pkg_one_ready) and protect its rollback refs
        UUID supersededPkgId = null;
        if (priorReadyPkg != null) {
            supersededPkgId = priorReadyPkg.id();
            trackPackagePort.markSupersededWithoutRemoteDelete(
                    priorReadyPkg.id(),
                    lockedNow,
                    lockedNow.plus(CompleteVerifiedHybridHlsPackagingJobUseCase.SUPERSEDED_RETENTION_GRACE)
            );
            List<MediaHlsPackageRenditionRef> priorRefs =
                    renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(priorReadyPkg.id());
            if (!priorRefs.isEmpty()) {
                ownershipService.transitionPackageReferenceRole(
                        videoAssetId,
                        priorReadyPkg.id(),
                        HlsPackageRenditionRefRole.ACTIVE_PACKAGE,
                        null,
                        HlsPackageRenditionRefRole.ROLLBACK_RETAINED
                );
            }
        }

        // Step C: Promote candidate P2 PROCESSING -> READY
        TrackPackageRecord activeReadyPkg = trackPackagePort.activateProcessingPackageToReady(
                candidatePackageId,
                verifiedReadyState,
                lockedNow
        );

        // Step D: Promote P2 refs IN_PROGRESS_PUBLICATION -> ACTIVE_PACKAGE (fenced by reservationToken)
        ownershipService.transitionPackageReferenceRole(
                videoAssetId,
                candidatePackageId,
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION,
                reservationToken,
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE
        );

        // Step E: Atomically rebind compatible dependent READY AUDIO_ONLY packages from P1 -> P2 with history audit
        int reboundAudioCount = 0;
        if (priorReadyPkg != null && !dependentAudioPackages.isEmpty()) {
            for (TrackPackageRecord audioPkg : dependentAudioPackages) {
                trackPackagePort.rebindAudioPackageTargetVideo(
                        audioPkg.id(),
                        priorReadyPkg.id(),
                        activeReadyPkg.id(),
                        AUDIO_TRANSITION_INCREMENTAL_ACTIVATION,
                        jobId,
                        lockedNow
                );
                reboundAudioCount++;
            }
        }

        // Step F: Complete job atomically inside the same TX when no new audio encoding is required
        MediaVideoPackagingJob completedJob = null;
        if (completeJobAtomically && attemptPkg != null) {
            attemptPkg.markAbandoned(
                    INCREMENTAL_TRACKING_ATTEMPT_NOTE,
                    MediaVideoHlsPackage.computeAbandonedOnReclaimPurgeAfter(lockedNow),
                    lockedNow
            );
            hlsPackageRepositoryPort.save(attemptPkg);
            job.markSucceeded(workerId.trim(), expectedLeaseGeneration, attemptPackageId, lockedNow);
            completedJob = packagingJobRepositoryPort.save(job);
        }

        return new ActivationResult(activeReadyPkg, supersededPkgId, reboundAudioCount, completedJob);
    }

    /**
     * Bounded retry helper for transient MySQL deadlock (1213) / lock wait timeout (1205) /
     * concurrent audio lock-set discovery conflicts. Must be invoked strictly OUTSIDE any active DB TX.
     */
    public static <T> T executeWithBoundedLockRetry(
            int maxAttempts,
            Supplier<T> transactionalUnit
    ) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Deadlock retry wrapper must execute strictly outside an active transaction.");
        }
        int effectiveMax = Math.max(1, maxAttempts);
        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= effectiveMax; attempt++) {
            try {
                return transactionalUnit.get();
            } catch (RuntimeException ex) {
                lastFailure = ex;
                if (!isTransientLockConflict(ex) || attempt >= effectiveMax) {
                    throw ex;
                }
            }
        }
        throw lastFailure;
    }

    public static boolean isTransientLockConflict(Throwable ex) {
        Throwable cursor = ex;
        int depth = 0;
        while (cursor != null && depth++ < 16) {
            if (cursor instanceof DeadlockLoserDataAccessException
                    || cursor instanceof CannotAcquireLockException
                    || cursor instanceof PessimisticLockingFailureException
                    || cursor instanceof AudioDependencyLockSetChangedException) {
                return true;
            }
            if (cursor instanceof SQLException sqlEx) {
                int code = sqlEx.getErrorCode();
                String state = sqlEx.getSQLState();
                if (code == 1213 || code == 1205 || "40001".equals(state)) {
                    return true;
                }
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    static void validateDependentAudioPackagesCompatibleForRebinding(
            TrackPackageRecord fromVideoPkg,
            TrackPackageRecord toVideoPkg,
            List<TrackPackageRecord> dependentAudioPackages,
            Map<UUID, MediaAsset> lockedAssets
    ) {
        for (TrackPackageRecord audioPkg : dependentAudioPackages) {
            if (!"READY".equals(audioPkg.status()) || audioPkg.packageMode() != HlsPackageMode.AUDIO_ONLY) {
                throw new HybridAudioPackageTargetConflictException(
                        audioPkg.assetId(),
                        audioPkg.id(),
                        fromVideoPkg.id(),
                        toVideoPkg.id(),
                        "Dependent audio package [" + audioPkg.id() + "] is not a READY AUDIO_ONLY package."
                );
            }
            MediaAsset audioAsset = lockedAssets.get(audioPkg.assetId());
            if (audioAsset == null
                    || audioAsset.getStatus() != MediaAssetStatus.ACTIVE
                    || audioAsset.getMediaType() != MediaType.AUDIO
                    || audioAsset.getCurrentVersionNumber() != audioPkg.sourceVersionNumber()) {
                throw new HybridAudioPackageTargetConflictException(
                        audioPkg.assetId(),
                        audioPkg.id(),
                        fromVideoPkg.id(),
                        toVideoPkg.id(),
                        "Dependent audio asset [" + audioPkg.assetId() + "] is inactive or version-mismatched; refusing rebind."
                );
            }
            if (audioPkg.destination() == HlsStorageDestination.PUBLIC_HLS
                    && audioAsset.getVisibility() != MediaVisibility.PUBLIC) {
                throw new HybridAudioPackageTargetConflictException(
                        audioPkg.assetId(),
                        audioPkg.id(),
                        fromVideoPkg.id(),
                        toVideoPkg.id(),
                        "Protected audio asset [" + audioPkg.assetId() + "] cannot remain bound to PUBLIC_HLS; refusing rebind."
                );
            }
            if (audioPkg.segmentDurationSeconds() != toVideoPkg.segmentDurationSeconds()) {
                throw new HybridAudioPackageTargetConflictException(
                        audioPkg.assetId(),
                        audioPkg.id(),
                        fromVideoPkg.id(),
                        toVideoPkg.id(),
                        "Dependent audio package [" + audioPkg.id() + "] segment duration ("
                                + audioPkg.segmentDurationSeconds() + "s) mismatches target video ("
                                + toVideoPkg.segmentDurationSeconds() + "s); refusing unsafe audio reuse."
                );
            }
            if (audioPkg.durationSeconds() == null
                    || !Double.isFinite(audioPkg.durationSeconds())
                    || toVideoPkg.durationSeconds() == null
                    || !Double.isFinite(toVideoPkg.durationSeconds())) {
                throw new HybridAudioPackageTargetConflictException(
                        audioPkg.assetId(),
                        audioPkg.id(),
                        fromVideoPkg.id(),
                        toVideoPkg.id(),
                        "Dependent audio package [" + audioPkg.id() + "] or target video lacks verified duration metadata."
                );
            }
            double drift = Math.abs(audioPkg.durationSeconds() - toVideoPkg.durationSeconds());
            if (drift > HlsLadderPlanner.DEFAULT_MAX_DURATION_DRIFT_SECONDS) {
                throw new HybridAudioPackageTargetConflictException(
                        audioPkg.assetId(),
                        audioPkg.id(),
                        fromVideoPkg.id(),
                        toVideoPkg.id(),
                        "Dependent audio package [" + audioPkg.id() + "] duration drift ("
                                + drift + "s) exceeds allowed timeline bound ("
                                + HlsLadderPlanner.DEFAULT_MAX_DURATION_DRIFT_SECONDS + "s)."
                );
            }
        }
    }

    private void validateAuthoritativeLeaseAndVersion(
            MediaAsset videoAsset,
            MediaVideoPackagingJob job,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedSourceVersionId,
            int expectedVideoVersionNumber,
            Instant lockedNow
    ) {
        if (!videoAsset.getId().equals(job.getAssetId())) {
            throw new IllegalArgumentException(
                    "Job [" + job.getId() + "] does not belong to asset [" + videoAsset.getId() + "]."
            );
        }
        if (job.getPackagingMode() != MediaVideoPackagingMode.HYBRID) {
            throw new StalePackagingLeaseException(
                    "Incremental publication requires HYBRID packaging mode, got: " + job.getPackagingMode()
            );
        }
        String trimmedWorker = workerId.trim();
        if (job.getStatus() != MediaVideoPackagingJobStatus.LEASED
                || job.getLeaseGeneration() != expectedLeaseGeneration
                || !trimmedWorker.equals(job.getLeaseOwner())
                || !attemptPackageId.equals(job.getCurrentPackageId())
                || !job.isLeaseActiveAt(lockedNow)) {
            throw new StalePackagingLeaseException(
                    "Stale or expired lease for incremental packaging job [" + job.getId() + "]."
            );
        }
        if (videoAsset.getStatus() != MediaAssetStatus.ACTIVE || videoAsset.getMediaType() != MediaType.VIDEO) {
            throw new StalePackagingLeaseException(
                    "Video asset [" + videoAsset.getId() + "] is no longer ACTIVE VIDEO."
            );
        }
        if (videoAsset.getCurrentVersionNumber() != expectedVideoVersionNumber
                || job.getSourceVersionNumber() != expectedVideoVersionNumber
                || !expectedSourceVersionId.equals(job.getSourceVersionId())) {
            throw new StalePackagingLeaseException(
                    "Concurrent source replacement detected for video asset [" + videoAsset.getId() + "]."
            );
        }
        if (mediaAssetVersionRepositoryPort != null) {
            Optional<MediaAssetVersion> versionOpt = mediaAssetVersionRepositoryPort
                    .findByAssetIdAndVersionNumber(videoAsset.getId(), expectedVideoVersionNumber);
            if (versionOpt.isEmpty() || !expectedSourceVersionId.equals(versionOpt.get().getId())) {
                throw new StalePackagingLeaseException(
                        "Authoritative version UUID mismatch for video asset [" + videoAsset.getId() + "]."
                );
            }
        }
    }

    private static void enforceCandidatePackagingFence(
            MediaAsset videoAsset,
            MediaVideoPackagingJob job,
            List<MediaHlsAudioTrackTargetProvider> providers
    ) {
        if (providers == null || providers.isEmpty()) {
            return;
        }
        for (MediaHlsAudioTrackTargetProvider provider : providers) {
            if (provider == null) {
                continue;
            }
            var fence = provider.assessPackagingJobFence(videoAsset.getId(), job.getId(), videoAsset.getClientTag());
            if (fence != null && fence.candidateOwned() && !fence.allowExecution()) {
                throw new StalePackagingLeaseException(
                        fence.reason() != null && !fence.reason().isBlank()
                                ? fence.reason()
                                : "Candidate packaging fenced for video [" + videoAsset.getId() + "]."
                );
            }
        }
    }
}
