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
import org.springframework.transaction.annotation.Propagation;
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

    public record StagedAudioCandidate(
            UUID audioPackageId,
            UUID audioAssetId,
            UUID audioSourceVersionId,
            int audioSourceVersionNumber,
            HlsStorageDestination destination,
            TrackPackageRecord verifiedState
    ) {
        public StagedAudioCandidate {
            Objects.requireNonNull(audioPackageId, "audioPackageId cannot be null.");
            Objects.requireNonNull(audioAssetId, "audioAssetId cannot be null.");
            Objects.requireNonNull(audioSourceVersionId, "audioSourceVersionId cannot be null.");
            if (audioSourceVersionNumber < 1) {
                throw new IllegalArgumentException("audioSourceVersionNumber must be >= 1.");
            }
            Objects.requireNonNull(destination, "destination cannot be null.");
            Objects.requireNonNull(verifiedState, "verifiedState cannot be null.");
        }
    }

    /**
     * Retryable exception thrown strictly when a {@link RemoteVerificationReceipt} matched the
     * locked rendition's exact identity, version, inventory digest, init digest, count, and size,
     * and failed validation ONLY because its validity TTL expired prior to activation.
     * Callers may refresh the receipt strictly outside DB transactions (after re-checking lease
     * ownership) and perform a bounded activation retry without re-encoding verified renditions.
     */
    public static final class RemoteReceiptExpiredBeforeActivationException extends RuntimeException {
        private final UUID renditionId;

        public RemoteReceiptExpiredBeforeActivationException(UUID renditionId, String message) {
            super(message);
            this.renditionId = Objects.requireNonNull(renditionId, "renditionId cannot be null.");
        }

        public UUID renditionId() {
            return renditionId;
        }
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
    /**
     * Adopts an existing compatible {@code STAGING} rendition row (rotating its attempt fence token
     * to the active lease generation so stale earlier attempts cannot seal or publish it), or saves
     * a fresh {@code STAGING} row if absent. Used when resuming remote upload from a verified local
     * encode checkpoint without duplicating rendition prefixes or re-encoding video.
     */
    @Transactional
    public MediaHlsVideoRendition adoptOrSaveStagingRenditionForActiveLease(
            UUID videoAssetId,
            UUID jobId,
            String workerId,
            long expectedLeaseGeneration,
            MediaHlsVideoRendition desiredStaging,
            String newAttemptFenceToken
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(desiredStaging, "desiredStaging cannot be null.");
        // T1 -> T4
        mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));
        Instant lockedNow = clockPort.now();
        if (job.getStatus() != MediaVideoPackagingJobStatus.LEASED
                || job.getLeaseGeneration() != expectedLeaseGeneration
                || workerId == null || !workerId.trim().equals(job.getLeaseOwner())
                || !job.isLeaseActiveAt(lockedNow)) {
            throw new StalePackagingLeaseException(
                    "Stale lease cannot adopt staging rendition [" + desiredStaging.getId()
                            + "] for job [" + jobId + "] (expected g" + expectedLeaseGeneration
                            + ", actual status=" + job.getStatus() + " g" + job.getLeaseGeneration() + ")."
            );
        }

        Optional<MediaHlsVideoRendition> existingOpt = renditionPort.findByIdForUpdate(desiredStaging.getId());
        if (existingOpt.isEmpty()) {
            return renditionPort.save(desiredStaging);
        }
        MediaHlsVideoRendition existing = existingOpt.get();
        boolean contractMatches = videoAssetId.equals(existing.getAssetId())
                && desiredStaging.getSourceVersionId().equals(existing.getSourceVersionId())
                && desiredStaging.getSourceVersionNumber() == existing.getSourceVersionNumber()
                && desiredStaging.getSourceContentSha256().equals(existing.getSourceContentSha256())
                && desiredStaging.getQualityTier().equals(existing.getQualityTier())
                && desiredStaging.getEncodingProfile() == existing.getEncodingProfile()
                && Objects.equals(desiredStaging.getEffectiveX264Preset(), existing.getEffectiveX264Preset())
                && desiredStaging.getEffectiveSegmentDurationSeconds() == existing.getEffectiveSegmentDurationSeconds()
                && desiredStaging.getStorageBucketName().equals(existing.getStorageBucketName())
                && desiredStaging.getRenditionPrefix().equals(existing.getRenditionPrefix());
        if (!contractMatches) {
            throw new IllegalStateException(
                    "Existing rendition [" + existing.getId() + "] contract diverges from adopted local checkpoint."
            );
        }
        if (existing.getStatus() == HlsVideoRenditionStatus.STAGING) {
            existing.rotateStagingAttemptFenceToken(newAttemptFenceToken, lockedNow);
            return renditionPort.save(existing);
        }
        if (existing.getStatus() == HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
            return existing;
        }
        throw new IllegalStateException(
                "Existing rendition [" + existing.getId() + "] is not reusable in status=" + existing.getStatus()
        );
    }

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

        // T7-2: persist PROCESSING candidate package and abandon any prior unsealed/superseded PROCESSING
        // candidates belonging to this exact jobId (while never touching READY/SUPERSEDED or this candidate).
        List<TrackPackageRecord> existingForAsset = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(videoAssetId);
        abandonJobOwnedProcessingCandidatesInLockedTx(
                videoAssetId, existingForAsset, jobId, processingCandidate.id(),
                "Superseded by fresh candidate attempt on same job.", lockedNow
        );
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
     * or activation fails. Verifies reservation token ownership BEFORE mutating candidate status
     * so a stale worker can NEVER abandon a newer worker's adopted candidate or touch {@code P1}.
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
        String normalizedToken = reservationToken != null ? reservationToken.trim() : null;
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
        // Fence BEFORE marking ABANDONED: verify caller owns every IN_PROGRESS_PUBLICATION ref!
        List<MediaHlsPackageRenditionRef> refs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(candidatePackageId);
        for (MediaHlsPackageRenditionRef ref : refs) {
            if (ref.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION
                    && (normalizedToken == null || !Objects.equals(ref.reservationToken(), normalizedToken))) {
                throw new IllegalStateException(
                        "Stale publication attempt cannot release references owned by another attempt on package ["
                                + candidatePackageId + "]."
                );
            }
        }
        Instant now = clockPort.now();
        if ("PROCESSING".equals(candidate.status())) {
            trackPackagePort.markAbandonedWithoutRemoteDelete(
                    candidatePackageId,
                    failureReason != null ? failureReason : "Incremental publication candidate aborted before activation.",
                    now,
                    now.plus(HlsPackagingRetentionPolicy.SUPERSEDED_RETENTION_GRACE)
            );
        }
        if (!refs.isEmpty()) {
            ownershipService.releaseReferencesForRetiredPackage(
                    videoAssetId,
                    candidatePackageId,
                    new PublicationAttemptReleaseAuthorization(reservationToken)
            );
        }
    }

    /**
     * Seals a verified {@code PROCESSING} candidate {@code VIDEO_ONLY} track package with its
     * verified manifest/rendition evidence and attaches {@code IN_PROGRESS_PUBLICATION} rendition
     * references fenced by {@code reservationToken}, WITHOUT activating the package to {@code READY}.
     * Existing {@code READY} playback remains completely untouched until final atomic cutover.
     */
    @Transactional
    public TrackPackageRecord sealVerifiedCandidateVideoPackage(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedSourceVersionId,
            int expectedVideoVersionNumber,
            UUID candidatePackageId,
            TrackPackageRecord verifiedProcessingState,
            List<RenditionAttachmentSpec> allTargetAttachments,
            String reservationToken,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        Objects.requireNonNull(expectedSourceVersionId, "expectedSourceVersionId cannot be null.");
        Objects.requireNonNull(candidatePackageId, "candidatePackageId cannot be null.");
        Objects.requireNonNull(verifiedProcessingState, "verifiedProcessingState cannot be null.");
        if (allTargetAttachments == null || allTargetAttachments.isEmpty()) {
            throw new IllegalArgumentException("At least one rendition attachment is required to seal candidate.");
        }

        // T1 -> T2 -> T5
        MediaAsset videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));
        Instant lockedNow = clockPort.now();
        validateAuthoritativeLeaseAndVersion(
                videoAsset, job, attemptPackageId, workerId, expectedLeaseGeneration,
                expectedSourceVersionId, expectedVideoVersionNumber, lockedNow
        );
        enforceCandidatePackagingFence(videoAsset, job, audioTrackTargetProviders);

        HlsRequestedRenditions expectedJobRenditions =
                HlsRequestedRenditions.fromCanonicalCsvOrNull(job.getRequestedRenditions());
        HlsPackagingRetentionPolicy.validateCandidateVideoPackageAgainstLockedJob(
                job, expectedJobRenditions, verifiedProcessingState
        );

        // T7-2: lock candidate package
        List<TrackPackageRecord> lockedPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(videoAssetId);
        TrackPackageRecord candidatePkg = lockedPackages.stream()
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

        // T8 -> T9: attach verified renditions as IN_PROGRESS_PUBLICATION fenced by reservationToken
        List<UUID> sortedRenditionIds = allTargetAttachments.stream()
                .map(RenditionAttachmentSpec::renditionId)
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        List<MediaHlsVideoRendition> lockedRenditions = renditionPort.findByIdsForUpdateOrderByIdAsc(sortedRenditionIds);
        if (lockedRenditions.size() != sortedRenditionIds.size()) {
            throw new IllegalStateException("One or more target renditions disappeared before candidate sealing.");
        }
        for (MediaHlsVideoRendition rendition : lockedRenditions) {
            if (rendition.getStatus() != HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
                throw new IllegalStateException(
                        "Target rendition [" + rendition.getId() + "] is not VERIFIED_AVAILABLE (status="
                                + rendition.getStatus() + ")."
                );
            }
        }
        ownershipService.attachVerifiedRenditionsToPackage(
                videoAssetId,
                candidatePackageId,
                allTargetAttachments,
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION,
                reservationToken
        );
        return trackPackagePort.sealVerifiedProcessingPackage(candidatePackageId, verifiedProcessingState, lockedNow);
    }

    /**
     * Adopts an existing verified {@code PROCESSING} candidate {@code VIDEO_ONLY} package belonging
     * to the same packaging job onto the new lease generation's reservation token, immediately
     * fencing out any prior stale worker generation.
     */
    @Transactional
    public TrackPackageRecord adoptVerifiedCandidateVideoPackageForLease(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedSourceVersionId,
            int expectedVideoVersionNumber,
            UUID candidatePackageId,
            String requiredJobTokenPrefix,
            String newReservationToken,
            Map<UUID, RemoteVerificationReceipt> verifiedReceipts,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(candidatePackageId, "candidatePackageId cannot be null.");
        Objects.requireNonNull(verifiedReceipts, "verifiedReceipts cannot be null.");

        // T1 -> T2 -> T5
        MediaAsset videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));
        Instant lockedNow = clockPort.now();
        validateAuthoritativeLeaseAndVersion(
                videoAsset, job, attemptPackageId, workerId, expectedLeaseGeneration,
                expectedSourceVersionId, expectedVideoVersionNumber, lockedNow
        );
        enforceCandidatePackagingFence(videoAsset, job, audioTrackTargetProviders);

        // T7-2: lock candidate package
        List<TrackPackageRecord> lockedPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(videoAssetId);
        TrackPackageRecord candidatePkg = lockedPackages.stream()
                .filter(p -> candidatePackageId.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new StalePackagingLeaseException(
                        "Resumable candidate package [" + candidatePackageId + "] no longer exists."
                ));
        if (!"PROCESSING".equals(candidatePkg.status())
                || candidatePkg.effectiveStorageLayout() != HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS) {
            throw new StalePackagingLeaseException(
                    "Resumable candidate package [" + candidatePackageId + "] is no longer PROCESSING SHARED_IMMUTABLE_RENDITIONS."
            );
        }
        HlsRequestedRenditions expectedJobRenditions =
                HlsRequestedRenditions.fromCanonicalCsvOrNull(job.getRequestedRenditions());
        HlsPackagingRetentionPolicy.validateCandidateVideoPackageAgainstLockedJob(
                job, expectedJobRenditions, candidatePkg
        );

        // T8: lock all referenced renditions and verify VERIFIED_AVAILABLE + fresh receipts
        List<MediaHlsPackageRenditionRef> refsPre =
                renditionPort.findRefsByPackageIdOrderBySortOrderAsc(candidatePackageId);
        if (refsPre.isEmpty()) {
            throw new StalePackagingLeaseException("Resumable candidate package has no rendition references.");
        }
        List<UUID> sortedRenditionIds = refsPre.stream()
                .map(MediaHlsPackageRenditionRef::renditionId)
                .distinct()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        List<MediaHlsVideoRendition> lockedRenditions = renditionPort.findByIdsForUpdateOrderByIdAsc(sortedRenditionIds);
        if (lockedRenditions.size() != sortedRenditionIds.size()) {
            throw new StalePackagingLeaseException("One or more candidate renditions disappeared before adoption.");
        }
        for (MediaHlsVideoRendition rendition : lockedRenditions) {
            if (rendition.getStatus() != HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
                throw new StalePackagingLeaseException(
                        "Candidate rendition [" + rendition.getId() + "] is no longer VERIFIED_AVAILABLE."
                );
            }
            RemoteVerificationReceipt receipt = verifiedReceipts.get(rendition.getId());
            if (receipt == null) {
                throw new StalePackagingLeaseException(
                        "Remote verification receipt for candidate rendition [" + rendition.getId()
                                + "] is missing before adoption."
                );
            }
            if (!remoteVerificationService.isReceiptStillValidForLockedRendition(rendition, receipt, lockedNow)) {
                if (remoteVerificationService.isReceiptExpiredOnlyForLockedRendition(rendition, receipt, lockedNow)) {
                    throw new RemoteReceiptExpiredBeforeActivationException(
                            rendition.getId(),
                            "Remote verification receipt for candidate rendition [" + rendition.getId()
                                    + "] expired before adoption."
                    );
                }
                throw new StalePackagingLeaseException(
                        "Remote verification receipt for candidate rendition [" + rendition.getId()
                                + "] diverged before adoption."
                );
            }
        }

        // T9: rotate IN_PROGRESS_PUBLICATION reservation token to new lease generation (fencing out prior stale workers!)
        ownershipService.transferInProgressPublicationReservation(
                videoAssetId,
                candidatePackageId,
                requiredJobTokenPrefix,
                newReservationToken
        );
        return candidatePkg;
    }

    /**
     * Abandons a broken or missing-object {@code PROCESSING} candidate owned by this job under the
     * active authoritative lease and releases its {@code IN_PROGRESS_PUBLICATION} rendition refs.
     */
    @Transactional
    public void abandonInvalidCandidateForActiveLease(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedSourceVersionId,
            int expectedVideoVersionNumber,
            UUID candidatePackageId,
            String requiredJobTokenPrefix,
            String activeReservationToken,
            String reason
    ) {
        MediaAsset videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));
        Instant lockedNow = clockPort.now();
        validateAuthoritativeLeaseAndVersion(
                videoAsset, job, attemptPackageId, workerId, expectedLeaseGeneration,
                expectedSourceVersionId, expectedVideoVersionNumber, lockedNow
        );
        List<TrackPackageRecord> lockedPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(videoAssetId);
        Optional<TrackPackageRecord> candidateOpt = lockedPackages.stream()
                .filter(p -> candidatePackageId.equals(p.id()))
                .findFirst();
        if (candidateOpt.isEmpty() || !"PROCESSING".equals(candidateOpt.get().status())) {
            return;
        }
        List<MediaHlsPackageRenditionRef> refs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(candidatePackageId);
        if (!refs.isEmpty()) {
            ownershipService.transferInProgressPublicationReservation(
                    videoAssetId, candidatePackageId, requiredJobTokenPrefix, activeReservationToken
            );
        }
        trackPackagePort.markAbandonedWithoutRemoteDelete(
                candidatePackageId,
                reason != null ? reason : "Staged candidate failed remote verification.",
                lockedNow,
                lockedNow.plus(HlsPackagingRetentionPolicy.SUPERSEDED_RETENTION_GRACE)
        );
        if (!refs.isEmpty()) {
            ownershipService.releaseReferencesForRetiredPackage(
                    videoAssetId,
                    candidatePackageId,
                    new PublicationAttemptReleaseAuthorization(activeReservationToken)
            );
        }
    }

    /**
     * Stages a verified {@code AUDIO_ONLY} candidate package as {@code PROCESSING} targeting a
     * staged {@code PROCESSING} {@code VIDEO_ONLY} candidate package without touching any live
     * {@code READY} video or audio package.
     */
    @Transactional
    public TrackPackageRecord stageVerifiedCandidateAudioPackage(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedVideoSourceVersionId,
            int expectedVideoVersionNumber,
            UUID targetProcessingVideoPackageId,
            UUID audioAssetId,
            UUID expectedAudioSourceVersionId,
            int expectedAudioVersionNumber,
            HlsStorageDestination destination,
            TrackPackageRecord candidateAudioRecord,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(targetProcessingVideoPackageId, "targetProcessingVideoPackageId cannot be null.");
        Objects.requireNonNull(audioAssetId, "audioAssetId cannot be null.");
        Objects.requireNonNull(destination, "destination cannot be null.");
        Objects.requireNonNull(candidateAudioRecord, "candidateAudioRecord cannot be null.");
        if (videoAssetId.equals(audioAssetId)) {
            throw new IllegalArgumentException("videoAssetId and audioAssetId cannot be identical.");
        }

        // T1: Deterministic MediaAsset lock ordering by UUID string ASC
        MediaAsset videoAsset;
        MediaAsset audioAsset;
        if (videoAssetId.toString().compareTo(audioAssetId.toString()) < 0) {
            videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                    .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
            audioAsset = mediaAssetRepositoryPort.findByIdForUpdate(audioAssetId)
                    .orElseThrow(() -> new MediaAssetNotFoundException(audioAssetId));
        } else {
            audioAsset = mediaAssetRepositoryPort.findByIdForUpdate(audioAssetId)
                    .orElseThrow(() -> new MediaAssetNotFoundException(audioAssetId));
            videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                    .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
        }

        // T2: Job lock SECOND
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));
        Instant lockedNow = clockPort.now();
        validateAuthoritativeLeaseAndVersion(
                videoAsset, job, attemptPackageId, workerId, expectedLeaseGeneration,
                expectedVideoSourceVersionId, expectedVideoVersionNumber, lockedNow
        );
        if (audioAsset.getStatus() != MediaAssetStatus.ACTIVE
                || audioAsset.getMediaType() != MediaType.AUDIO
                || audioAsset.getCurrentVersionNumber() != expectedAudioVersionNumber) {
            throw new StalePackagingLeaseException(
                    "Audio asset [" + audioAssetId + "] changed or became inactive before staging."
            );
        }
        verifyCurrentVersionUuidMatchesIfAvailable(audioAssetId, expectedAudioVersionNumber, expectedAudioSourceVersionId);
        if (destination == HlsStorageDestination.PUBLIC_HLS && audioAsset.getVisibility() != MediaVisibility.PUBLIC) {
            throw new UnsupportedHlsSourceMediaException(
                    "Protected audio asset [" + audioAssetId + "] with visibility " + audioAsset.getVisibility()
                            + " cannot be staged to PUBLIC_HLS."
            );
        }

        // T5 & T6: Candidate fence + audio track reference eligibility
        List<MediaHlsAudioTrackTargetProvider> providers = audioTrackTargetProviders != null
                ? audioTrackTargetProviders : List.of();
        enforceCandidatePackagingFence(videoAsset, job, providers);
        String logicalAccessMode = destination == HlsStorageDestination.PRIVATE_HLS ? "PRIVATE" : "PUBLIC";
        boolean anyEligible = false;
        for (MediaHlsAudioTrackTargetProvider provider : providers) {
            if (provider == null) continue;
            var assessment = provider.assessAudioTrackReferencesForPublication(
                    videoAssetId, jobId, videoAsset.getClientTag(), audioAssetId, logicalAccessMode
            );
            if (assessment != null && assessment.targetVideoEligible()) {
                anyEligible = true;
            }
        }
        if (!providers.isEmpty() && !anyEligible) {
            throw new StalePackagingLeaseException(
                    "Audio asset [" + audioAssetId + "] is no longer an active " + logicalAccessMode
                            + " track for video asset [" + videoAssetId + "] at staging time."
            );
        }

        // T7-2: Verify target PROCESSING VIDEO_ONLY candidate still exists & matches segment duration / timeline
        TrackPackageRecord targetVideo = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(videoAssetId).stream()
                .filter(p -> targetProcessingVideoPackageId.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new StalePackagingLeaseException(
                        "Staged target VIDEO_ONLY candidate [" + targetProcessingVideoPackageId + "] not found."
                ));
        if (!"PROCESSING".equals(targetVideo.status()) || targetVideo.packageMode() != HlsPackageMode.VIDEO_ONLY) {
            throw new StalePackagingLeaseException(
                    "Staged target VIDEO_ONLY candidate [" + targetProcessingVideoPackageId
                            + "] is no longer PROCESSING (status=" + targetVideo.status() + ")."
            );
        }
        if (candidateAudioRecord.segmentDurationSeconds() != targetVideo.segmentDurationSeconds()) {
            throw new IllegalArgumentException(
                    "Staged AUDIO_ONLY segment duration (" + candidateAudioRecord.segmentDurationSeconds()
                            + "s) mismatches target video candidate (" + targetVideo.segmentDurationSeconds() + "s)."
            );
        }

        TrackPackageRecord processingAudio = new TrackPackageRecord(
                candidateAudioRecord.id(),
                audioAssetId,
                expectedAudioSourceVersionId,
                expectedAudioVersionNumber,
                candidateAudioRecord.packageUuid(),
                HlsPackageMode.AUDIO_ONLY,
                destination,
                candidateAudioRecord.storageProviderId(),
                candidateAudioRecord.storageBucketName(),
                candidateAudioRecord.basePrefix(),
                candidateAudioRecord.entryManifestKey(),
                candidateAudioRecord.entryManifestSha256(),
                targetProcessingVideoPackageId,
                candidateAudioRecord.segmentDurationSeconds(),
                candidateAudioRecord.durationSeconds(),
                candidateAudioRecord.sampleRateHz(),
                candidateAudioRecord.channels(),
                candidateAudioRecord.renditionsJson(),
                candidateAudioRecord.artifactsManifestJson(),
                candidateAudioRecord.totalSizeBytes(),
                candidateAudioRecord.objectCount(),
                "PROCESSING",
                lockedNow,
                candidateAudioRecord.verifiedAt() != null ? candidateAudioRecord.verifiedAt() : lockedNow,
                null,
                candidateAudioRecord.encodingProfile(),
                candidateAudioRecord.effectiveX264Preset(),
                candidateAudioRecord.storageLayout(),
                null
        );
        return trackPackagePort.saveNewProcessingPackage(processingAudio);
    }

    /**
     * Marks a staged {@code PROCESSING} audio candidate {@code ABANDONED} (e.g., on permanent job
     * failure or missing remote audio objects during retry).
     */
    @Transactional
    public void abandonStagedAudioCandidate(UUID audioAssetId, UUID audioPackageId, String reason) {
        if (audioAssetId == null || audioPackageId == null) {
            return;
        }
        mediaAssetRepositoryPort.findByIdForUpdate(audioAssetId);
        List<TrackPackageRecord> locked = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(audioAssetId);
        boolean existsProcessing = locked.stream()
                .anyMatch(p -> audioPackageId.equals(p.id()) && "PROCESSING".equals(p.status()));
        if (existsProcessing) {
            Instant now = clockPort.now();
            trackPackagePort.markAbandonedWithoutRemoteDelete(
                    audioPackageId,
                    reason != null ? reason : "Staged audio candidate abandoned.",
                    now,
                    now.plus(HlsPackagingRetentionPolicy.SUPERSEDED_RETENTION_GRACE)
            );
        }
    }

    /**
     * Executes the complete atomic publication of a staged {@code PROCESSING} {@code VIDEO_ONLY}
     * candidate AND all staged {@code PROCESSING} {@code AUDIO_ONLY} candidates plus job completion
     * inside ONE single database transaction under the unified Global Lock Order.
     *
     * <p>Guarantees that viewers NEVER observe a {@code READY} video package without its required
     * {@code READY} audio packages, that prior healthy packages remain {@code READY} until this
     * transaction commits, and that any injected or DB failure rolls back ALL publication state.
     */
    @Transactional
    public ActivationResult activateStagedVideoAndAudioPackagesAtomically(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedSourceVersionId,
            int expectedVideoVersionNumber,
            UUID expectedActiveVideoPackageId,
            Long expectedActiveVideoPackageVersion,
            UUID candidateVideoPackageId,
            TrackPackageRecord verifiedVideoState,
            List<RenditionAttachmentSpec> allTargetAttachments,
            Map<UUID, RemoteVerificationReceipt> verifiedRenditionReceipts,
            String reservationToken,
            List<StagedAudioCandidate> stagedAudioCandidates,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        Objects.requireNonNull(expectedSourceVersionId, "expectedSourceVersionId cannot be null.");
        Objects.requireNonNull(candidateVideoPackageId, "candidateVideoPackageId cannot be null.");
        Objects.requireNonNull(verifiedVideoState, "verifiedVideoState cannot be null.");
        if (allTargetAttachments == null || allTargetAttachments.isEmpty()) {
            throw new IllegalArgumentException("At least one rendition attachment is required for activation.");
        }
        if (verifiedVideoState.effectiveStorageLayout() != HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS) {
            throw new IllegalArgumentException("Staged atomic activation requires SHARED_IMMUTABLE_RENDITIONS layout.");
        }
        List<StagedAudioCandidate> audioCandidates = stagedAudioCandidates != null
                ? List.copyOf(stagedAudioCandidates)
                : List.of();
        List<MediaHlsAudioTrackTargetProvider> providers = audioTrackTargetProviders != null
                ? audioTrackTargetProviders
                : List.of();

        // T1: Lock ALL MediaAssets (video + all staged audio assets) in deterministic UUID string ASC order
        Set<UUID> allAssetIds = new LinkedHashSet<>();
        allAssetIds.add(videoAssetId);
        for (StagedAudioCandidate audioCand : audioCandidates) {
            allAssetIds.add(audioCand.audioAssetId());
        }
        List<UUID> sortedAssetIds = allAssetIds.stream()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        Map<UUID, MediaAsset> lockedAssets = new HashMap<>(sortedAssetIds.size());
        for (UUID aid : sortedAssetIds) {
            MediaAsset locked = mediaAssetRepositoryPort.findByIdForUpdate(aid)
                    .orElseThrow(() -> new MediaAssetNotFoundException(aid));
            lockedAssets.put(aid, locked);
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
        if (job.effectiveJobIntent() == HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS) {
            throw new IllegalStateException(
                    "INCREMENTAL_ADD_RENDITIONS must use activateVerifiedImmutableVideoPackageAtomically."
            );
        }

        // Revalidate every staged audio asset identity, version, and visibility under lock
        for (StagedAudioCandidate audioCand : audioCandidates) {
            MediaAsset audioAsset = lockedAssets.get(audioCand.audioAssetId());
            if (audioAsset == null
                    || audioAsset.getStatus() != MediaAssetStatus.ACTIVE
                    || audioAsset.getMediaType() != MediaType.AUDIO
                    || audioAsset.getCurrentVersionNumber() != audioCand.audioSourceVersionNumber()) {
                throw new StalePackagingLeaseException(
                        "Staged audio asset [" + audioCand.audioAssetId() + "] changed or became inactive before activation."
                );
            }
            verifyCurrentVersionUuidMatchesIfAvailable(
                    audioCand.audioAssetId(), audioCand.audioSourceVersionNumber(), audioCand.audioSourceVersionId()
            );
            if (audioCand.destination() == HlsStorageDestination.PUBLIC_HLS
                    && audioAsset.getVisibility() != MediaVisibility.PUBLIC) {
                throw new UnsupportedHlsSourceMediaException(
                        "Protected audio asset [" + audioCand.audioAssetId() + "] cannot be activated to PUBLIC_HLS."
                );
            }
        }

        // T5 & T6: Consumer candidate fence + audio reference eligibility + required audio completeness!
        enforceCandidatePackagingFence(videoAsset, job, providers);
        Map<UUID, Boolean> otherActiveRefByAudioPkg = new HashMap<>();
        Map<UUID, Boolean> ambiguousRefByAudioPkg = new HashMap<>();
        for (StagedAudioCandidate audioCand : audioCandidates) {
            String accessMode = audioCand.destination() == HlsStorageDestination.PRIVATE_HLS ? "PRIVATE" : "PUBLIC";
            boolean anyEligible = false;
            boolean anyOther = false;
            boolean anyAmbig = false;
            for (MediaHlsAudioTrackTargetProvider provider : providers) {
                if (provider == null) continue;
                var assessment = provider.assessAudioTrackReferencesForPublication(
                        videoAssetId, jobId, videoAsset.getClientTag(), audioCand.audioAssetId(), accessMode
                );
                if (assessment == null) {
                    anyAmbig = true;
                } else {
                    anyEligible |= assessment.targetVideoEligible();
                    anyOther |= assessment.referencedByOtherActiveVideoTarget();
                    anyAmbig |= assessment.ambiguousOrUnattachedReference();
                }
            }
            if (!providers.isEmpty() && !anyEligible) {
                throw new StalePackagingLeaseException(
                        "Audio asset [" + audioCand.audioAssetId() + "] is no longer an active " + accessMode
                                + " track for video asset [" + videoAssetId + "] at activation commit."
                );
            }
            otherActiveRefByAudioPkg.put(audioCand.audioPackageId(), anyOther);
            ambiguousRefByAudioPkg.put(audioCand.audioPackageId(), anyAmbig);
        }
        // Required audio completeness gate: never activate video when a required non-optional audio track is missing!
        if (!providers.isEmpty()) {
            Set<String> stagedAudioKeys = new HashSet<>();
            for (StagedAudioCandidate c : audioCandidates) {
                stagedAudioKeys.add(c.audioAssetId() + ":" + c.destination().name());
            }
            for (MediaHlsAudioTrackTargetProvider provider : providers) {
                if (provider == null) continue;
                List<MediaHlsAudioTrackTargetProvider.AudioTrackPackagingTarget> activeTargets =
                        provider.findAudioTrackTargetsForJob(videoAssetId, jobId, videoAsset.getClientTag());
                if (activeTargets == null) continue;
                for (var t : activeTargets) {
                    if (t == null || t.optional()) continue;
                    HlsStorageDestination dest = ProcessClaimedHybridHlsPackagingLeaseUseCase
                            .resolveDestinationForAccessMode(t.accessMode());
                    if (!stagedAudioKeys.contains(t.audioMediaAssetId() + ":" + dest.name())) {
                        throw new IllegalStateException(
                                "Refusing atomic activation: required " + t.accessMode() + " audio track ["
                                        + t.audioMediaAssetId() + "] is not staged and verified for candidate video ["
                                        + candidateVideoPackageId + "]."
                        );
                    }
                }
            }
        }

        // Authoritative candidate validation against locked job
        HlsRequestedRenditions expectedJobRenditions =
                HlsRequestedRenditions.fromCanonicalCsvOrNull(job.getRequestedRenditions());
        HlsPackagingRetentionPolicy.validateCandidateVideoPackageAgainstLockedJob(
                job, expectedJobRenditions, verifiedVideoState
        );

        // T7-1: Lock V100 tracking attempt package FIRST (only when a historical non-null tracking row exists)
        MediaVideoHlsPackage attemptPkg = null;
        if (attemptPackageId != null && hlsPackageRepositoryPort != null) {
            attemptPkg = hlsPackageRepositoryPort.findByIdForUpdate(attemptPackageId)
                    .orElseThrow(() -> new IllegalStateException("Tracking attempt package not found: " + attemptPackageId));
            if (attemptPkg.getStatus() != MediaVideoHlsPackageStatus.PROCESSING) {
                throw new StalePackagingLeaseException(
                        "Tracking attempt package [" + attemptPackageId + "] is not PROCESSING (status="
                                + attemptPkg.getStatus() + ")."
                );
            }
        }

        // T7-2: Lock track packages across all locked MediaAssets in deterministic UUID ASC order
        Map<UUID, List<TrackPackageRecord>> lockedPackagesByAsset = new HashMap<>(sortedAssetIds.size());
        for (UUID aid : sortedAssetIds) {
            lockedPackagesByAsset.put(aid, trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(aid));
        }

        List<TrackPackageRecord> lockedVideoPackages = lockedPackagesByAsset.get(videoAssetId);
        TrackPackageRecord candidateVideoPkg = lockedVideoPackages.stream()
                .filter(p -> candidateVideoPackageId.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new StalePackagingLeaseException(
                        "Staged candidate video package [" + candidateVideoPackageId + "] not found under lock."
                ));
        if (!"PROCESSING".equals(candidateVideoPkg.status())) {
            throw new StalePackagingLeaseException(
                    "Staged candidate video package [" + candidateVideoPackageId
                            + "] is no longer PROCESSING (status=" + candidateVideoPkg.status() + ")."
            );
        }

        Optional<TrackPackageRecord> currentReadyVideoOpt = lockedVideoPackages.stream()
                .filter(p -> "READY".equals(p.status())
                        && p.packageMode() == HlsPackageMode.VIDEO_ONLY
                        && p.destination() == HlsStorageDestination.PUBLIC_HLS
                        && p.sourceVersionNumber() == expectedVideoVersionNumber)
                .findFirst();

        // Stale active-package & version fencing
        if (expectedActiveVideoPackageId != null) {
            if (currentReadyVideoOpt.isEmpty() || !expectedActiveVideoPackageId.equals(currentReadyVideoOpt.get().id())) {
                throw new StalePackagingLeaseException(
                        "Expected active VIDEO_ONLY package [" + expectedActiveVideoPackageId
                                + "] changed concurrently before atomic activation (actual="
                                + currentReadyVideoOpt.map(TrackPackageRecord::id).orElse(null) + ")."
                );
            }
            if (expectedActiveVideoPackageVersion != null
                    && currentReadyVideoOpt.get().persistenceVersion() != null
                    && !expectedActiveVideoPackageVersion.equals(currentReadyVideoOpt.get().persistenceVersion())) {
                throw new StalePackagingLeaseException(
                        "Active VIDEO_ONLY package version changed concurrently before atomic activation: expected="
                                + expectedActiveVideoPackageVersion + ", actual="
                                + currentReadyVideoOpt.get().persistenceVersion() + "."
                );
            }
        } else if (currentReadyVideoOpt.isPresent()) {
            throw new StalePackagingLeaseException(
                    "Unexpected concurrent READY VIDEO_ONLY package [" + currentReadyVideoOpt.get().id()
                            + "] exists for initial atomic publication."
            );
        }
        TrackPackageRecord priorReadyVideoPkg = currentReadyVideoOpt.orElse(null);

        // Validate every staged audio candidate & check any prior READY audio package safe supersession
        List<StagedAudioCandidate> sortedAudioCandidates = audioCandidates.stream()
                .sorted(Comparator.comparing(c -> c.audioPackageId().toString()))
                .toList();
        Map<UUID, TrackPackageRecord> priorAudioToSupersedeByCandId = new HashMap<>();
        for (StagedAudioCandidate audioCand : sortedAudioCandidates) {
            List<TrackPackageRecord> lockedAudioPkgs = lockedPackagesByAsset.get(audioCand.audioAssetId());
            TrackPackageRecord lockedCandAudio = lockedAudioPkgs.stream()
                    .filter(p -> audioCand.audioPackageId().equals(p.id()))
                    .findFirst()
                    .orElseThrow(() -> new StalePackagingLeaseException(
                            "Staged AUDIO_ONLY candidate [" + audioCand.audioPackageId() + "] not found under lock."
                    ));
            if (!"PROCESSING".equals(lockedCandAudio.status())
                    || lockedCandAudio.packageMode() != HlsPackageMode.AUDIO_ONLY
                    || !candidateVideoPackageId.equals(lockedCandAudio.targetVideoPackageId())) {
                throw new StalePackagingLeaseException(
                        "Staged AUDIO_ONLY candidate [" + audioCand.audioPackageId()
                                + "] is no longer a PROCESSING package targeting [" + candidateVideoPackageId + "]."
                );
            }
            if (lockedCandAudio.segmentDurationSeconds() != verifiedVideoState.segmentDurationSeconds()) {
                throw new IllegalStateException(
                        "Staged AUDIO_ONLY candidate [" + audioCand.audioPackageId() + "] segment duration mismatch."
                );
            }
            if (lockedCandAudio.durationSeconds() != null && verifiedVideoState.durationSeconds() != null) {
                double drift = Math.abs(lockedCandAudio.durationSeconds() - verifiedVideoState.durationSeconds());
                if (drift > HlsLadderPlanner.DEFAULT_MAX_DURATION_DRIFT_SECONDS) {
                    throw new IllegalStateException(
                            "Staged AUDIO_ONLY candidate [" + audioCand.audioPackageId() + "] duration drift ("
                                    + drift + "s) exceeds allowed bound."
                    );
                }
            }
            Optional<TrackPackageRecord> existingReadyAudioOpt = lockedAudioPkgs.stream()
                    .filter(p -> "READY".equals(p.status())
                            && p.packageMode() == HlsPackageMode.AUDIO_ONLY
                            && p.destination() == audioCand.destination()
                            && p.sourceVersionNumber() == audioCand.audioSourceVersionNumber())
                    .findFirst();
            if (existingReadyAudioOpt.isPresent()) {
                TrackPackageRecord priorAudio = existingReadyAudioOpt.get();
                boolean otherActive = Boolean.TRUE.equals(otherActiveRefByAudioPkg.get(audioCand.audioPackageId()));
                boolean ambiguous = Boolean.TRUE.equals(ambiguousRefByAudioPkg.get(audioCand.audioPackageId()));
                if (providers.isEmpty() || otherActive || ambiguous) {
                    throw new HybridAudioPackageTargetConflictException(
                            audioCand.audioAssetId(),
                            priorAudio.id(),
                            priorAudio.targetVideoPackageId(),
                            candidateVideoPackageId,
                            "Refusing to supersede READY AUDIO_ONLY package [" + priorAudio.id()
                                    + "] due to cross-target or ambiguous references."
                    );
                }
                UUID priorTargetVid = priorAudio.targetVideoPackageId();
                boolean targetsSupersededPriorInThisTx = priorReadyVideoPkg != null
                        && priorReadyVideoPkg.id().equals(priorTargetVid);
                if (!targetsSupersededPriorInThisTx && priorTargetVid != null) {
                    Optional<TrackPackageRecord> priorTargetOpt = trackPackagePort.findById(priorTargetVid);
                    if (priorTargetOpt.isEmpty() || "READY".equals(priorTargetOpt.get().status())) {
                        throw new HybridAudioPackageTargetConflictException(
                                audioCand.audioAssetId(),
                                priorAudio.id(),
                                priorTargetVid,
                                candidateVideoPackageId,
                                "Refusing to supersede READY AUDIO_ONLY package [" + priorAudio.id()
                                        + "] still bound to another READY video package [" + priorTargetVid + "]."
                        );
                    }
                }
                priorAudioToSupersedeByCandId.put(audioCand.audioPackageId(), priorAudio);
            }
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
        Map<UUID, RemoteVerificationReceipt> safeReceipts = verifiedRenditionReceipts != null
                ? verifiedRenditionReceipts : Map.of();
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
                if (remoteVerificationService.isReceiptExpiredOnlyForLockedRendition(rendition, receipt, lockedNow)) {
                    throw new RemoteReceiptExpiredBeforeActivationException(
                            rendition.getId(),
                            "Remote verification receipt for candidate rendition [" + rendition.getId()
                                    + "] expired before atomic activation."
                    );
                }
                throw new StalePackagingLeaseException(
                        "Remote verification receipt for candidate rendition [" + rendition.getId()
                                + "] diverged before atomic activation."
                );
            }
        }

        // T9: Lock candidate refs and assert exact membership & reservationToken ownership
        List<MediaHlsPackageRenditionRef> candidateRefs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(candidateVideoPackageId);
        if (candidateRefs.size() != allTargetAttachments.size()) {
            throw new StalePackagingLeaseException(
                    "Staged candidate video package [" + candidateVideoPackageId + "] rendition ref count mismatch."
            );
        }
        String normalizedToken = reservationToken != null ? reservationToken.trim() : null;
        for (MediaHlsPackageRenditionRef ref : candidateRefs) {
            if (ref.refRole() != HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION
                    || !Objects.equals(ref.reservationToken(), normalizedToken)) {
                throw new StalePackagingLeaseException(
                        "Stale publication attempt rejected: candidate reservationToken mismatch on ["
                                + candidateVideoPackageId + "]."
                );
            }
        }

        // ==================== SINGLE ATOMIC DML CUTOVER ====================
        // Step A: Supersede prior READY video package (frees uq_hls_track_pkg_one_ready) + retain rollback refs
        UUID supersededVideoPkgId = null;
        if (priorReadyVideoPkg != null) {
            supersededVideoPkgId = priorReadyVideoPkg.id();
            trackPackagePort.markSupersededWithoutRemoteDelete(
                    priorReadyVideoPkg.id(),
                    lockedNow,
                    lockedNow.plus(HlsPackagingRetentionPolicy.SUPERSEDED_RETENTION_GRACE)
            );
            List<MediaHlsPackageRenditionRef> priorRefs =
                    renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(priorReadyVideoPkg.id());
            if (!priorRefs.isEmpty()) {
                ownershipService.transitionPackageReferenceRole(
                        videoAssetId,
                        priorReadyVideoPkg.id(),
                        HlsPackageRenditionRefRole.ACTIVE_PACKAGE,
                        null,
                        HlsPackageRenditionRefRole.ROLLBACK_RETAINED
                );
            }
        }

        // Step B: Promote staged VIDEO_ONLY candidate PROCESSING -> READY
        TrackPackageRecord activeReadyVideo = trackPackagePort.activateProcessingPackageToReady(
                candidateVideoPackageId,
                verifiedVideoState,
                lockedNow
        );

        // Step C: Promote candidate rendition refs IN_PROGRESS_PUBLICATION -> ACTIVE_PACKAGE (fenced by token)
        ownershipService.transitionPackageReferenceRole(
                videoAssetId,
                candidateVideoPackageId,
                HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION,
                normalizedToken,
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE
        );

        // Step D: Atomically supersede prior READY AUDIO_ONLY packages & promote staged AUDIO_ONLY -> READY
        for (StagedAudioCandidate audioCand : sortedAudioCandidates) {
            TrackPackageRecord priorAudio = priorAudioToSupersedeByCandId.get(audioCand.audioPackageId());
            if (priorAudio != null) {
                trackPackagePort.markSupersededWithoutRemoteDelete(
                        priorAudio.id(),
                        lockedNow,
                        lockedNow.plus(HlsPackagingRetentionPolicy.SUPERSEDED_RETENTION_GRACE)
                );
            }
            trackPackagePort.activateProcessingPackageToReady(
                    audioCand.audioPackageId(),
                    audioCand.verifiedState(),
                    lockedNow
            );
        }

        // Step E: Abandon historical V100 tracking attempt package (if present) & mark job SUCCEEDED atomically!
        if (attemptPkg != null) {
            attemptPkg.markAbandoned(
                    INCREMENTAL_TRACKING_ATTEMPT_NOTE,
                    MediaVideoHlsPackage.computeAbandonedOnReclaimPurgeAfter(lockedNow),
                    lockedNow
            );
            hlsPackageRepositoryPort.save(attemptPkg);
        }
        job.markSucceeded(workerId.trim(), expectedLeaseGeneration, attemptPackageId, lockedNow);
        MediaVideoPackagingJob completedJob = packagingJobRepositoryPort.save(job);

        return new ActivationResult(activeReadyVideo, supersededVideoPkgId, 0, completedJob);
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
        HlsPackagingRetentionPolicy.validateCandidateVideoPackageAgainstLockedJob(
                job, expectedJobRenditions, verifiedReadyState
        );

        // T7-1: Lock historical tracking attempt package BEFORE T7-2 track packages when present
        MediaVideoHlsPackage attemptPkg = null;
        if (completeJobAtomically && attemptPackageId != null && hlsPackageRepositoryPort != null) {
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

        // Lock dependent READY AUDIO_ONLY packages targeting P1 ONLY for INCREMENTAL_ADD_RENDITIONS.
        // On EXPLICIT_DELIVERY_RECOVERY (e.g. rebuilding after expired/missing R2 objects), never blindly
        // rebind unverified prior AUDIO_ONLY rows onto the freshly rebuilt video package — leave them on
        // the superseded package so Stage 2 encodes and uploads fresh verified audio targeting the new package.
        TrackPackageRecord priorReadyPkg = currentReadyOpt.orElse(null);
        boolean shouldRebindPriorAudio = priorReadyPkg != null
                && job.effectiveJobIntent() == HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS;
        List<TrackPackageRecord> dependentAudioPackages = List.of();
        if (shouldRebindPriorAudio) {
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
                if (remoteVerificationService.isReceiptExpiredOnlyForLockedRendition(rendition, receipt, lockedNow)) {
                    throw new RemoteReceiptExpiredBeforeActivationException(
                            rendition.getId(),
                            "Remote verification receipt for reused rendition [" + rendition.getId()
                                    + "] expired before activation."
                    );
                }
                throw new StalePackagingLeaseException(
                        "Remote verification receipt for reused rendition [" + rendition.getId()
                                + "] diverged from current rendition generation before activation."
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
                    lockedNow.plus(HlsPackagingRetentionPolicy.SUPERSEDED_RETENTION_GRACE)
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
        if (shouldRebindPriorAudio && !dependentAudioPackages.isEmpty()) {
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
        if (completeJobAtomically) {
            if (attemptPkg != null) {
                attemptPkg.markAbandoned(
                        INCREMENTAL_TRACKING_ATTEMPT_NOTE,
                        MediaVideoHlsPackage.computeAbandonedOnReclaimPurgeAfter(lockedNow),
                        lockedNow
                );
                hlsPackageRepositoryPort.save(attemptPkg);
            }
            job.markSucceeded(workerId.trim(), expectedLeaseGeneration, attemptPackageId, lockedNow);
            completedJob = packagingJobRepositoryPort.save(job);
        }

        return new ActivationResult(activeReadyPkg, supersededPkgId, reboundAudioCount, completedJob);
    }

    /**
     * Completes a leased {@code HYBRID} job atomically once the active READY {@code VIDEO_ONLY}
     * package and all required audio tracks are verified READY.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public MediaVideoPackagingJob completeJobAfterAudioReady(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageIdOrNull,
            String workerId,
            long expectedLeaseGeneration,
            int expectedVideoVersionNumber,
            UUID activeVideoPackageId,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        Objects.requireNonNull(activeVideoPackageId, "activeVideoPackageId cannot be null.");

        MediaAsset videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));
        Instant lockedNow = clockPort.now();

        if (videoAsset.getStatus() != MediaAssetStatus.ACTIVE
                || videoAsset.getMediaType() != MediaType.VIDEO
                || videoAsset.getCurrentVersionNumber() != expectedVideoVersionNumber) {
            throw new StalePackagingLeaseException("Video asset [" + videoAssetId + "] changed before job completion.");
        }
        if (!videoAssetId.equals(job.getAssetId())
                || job.getPackagingMode() != MediaVideoPackagingMode.HYBRID
                || job.getSourceVersionNumber() != expectedVideoVersionNumber
                || job.getStatus() != MediaVideoPackagingJobStatus.LEASED
                || job.getLeaseGeneration() != expectedLeaseGeneration
                || !workerId.trim().equals(job.getLeaseOwner())
                || !job.isLeaseActiveAt(lockedNow)) {
            throw new StalePackagingLeaseException("Hybrid packaging lease is stale or expired for job [" + jobId + "].");
        }
        if (!Objects.equals(attemptPackageIdOrNull, job.getCurrentPackageId())) {
            throw new StalePackagingLeaseException("Attempt package mismatch for job [" + jobId + "].");
        }
        enforceCandidatePackagingFence(videoAsset, job, audioTrackTargetProviders);
        Optional<TrackPackageRecord> readyVideoOpt = trackPackagePort.findReadyPackageForUpdate(
                videoAssetId, expectedVideoVersionNumber, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
        );
        if (readyVideoOpt.isEmpty() || !activeVideoPackageId.equals(readyVideoOpt.get().id())) {
            throw new StalePackagingLeaseException("Active READY video package [" + activeVideoPackageId + "] no longer active.");
        }
        if (attemptPackageIdOrNull != null && hlsPackageRepositoryPort != null) {
            hlsPackageRepositoryPort.findByIdForUpdate(attemptPackageIdOrNull).ifPresent(attemptPkg -> {
                if (attemptPkg.getStatus() == MediaVideoHlsPackageStatus.PROCESSING) {
                    attemptPkg.markAbandoned(
                            INCREMENTAL_TRACKING_ATTEMPT_NOTE,
                            MediaVideoHlsPackage.computeAbandonedOnReclaimPurgeAfter(lockedNow),
                            lockedNow
                    );
                    hlsPackageRepositoryPort.save(attemptPkg);
                }
            });
        }
        job.markSucceeded(workerId.trim(), expectedLeaseGeneration, attemptPackageIdOrNull, lockedNow);
        return packagingJobRepositoryPort.save(job);
    }

    /**
     * Abandons all {@code PROCESSING} {@code VIDEO_ONLY} candidates owned by {@code jobId}
     * (excluding {@code preservePackageIdOrNull}), releases ONLY their {@code IN_PROGRESS_PUBLICATION}
     * rendition references, and abandons any {@code PROCESSING} {@code AUDIO_ONLY} candidates
     * targeting those abandoned video candidates. Never touches {@code READY} or {@code SUPERSEDED}
     * packages or shared objects still referenced elsewhere.
     */
    @Transactional
    public void abandonJobOwnedProcessingCandidates(
            UUID videoAssetId,
            UUID jobId,
            UUID preservePackageIdOrNull,
            String reason
    ) {
        if (videoAssetId == null || jobId == null) {
            return;
        }
        mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId);
        List<TrackPackageRecord> lockedPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(videoAssetId);
        abandonJobOwnedProcessingCandidatesInLockedTx(
                videoAssetId, lockedPackages, jobId, preservePackageIdOrNull, reason, clockPort.now()
        );
    }

    /**
     * Same cleanup helper for callers that already hold T1 ({@code MediaAsset}) and T7-2
     * ({@code media_hls_track_packages}) row locks in Global Lock Order.
     */
    public void abandonJobOwnedProcessingCandidatesInLockedTx(
            UUID videoAssetId,
            List<TrackPackageRecord> lockedVideoPackages,
            UUID jobId,
            UUID preservePackageIdOrNull,
            String reason,
            Instant lockedNow
    ) {
        if (videoAssetId == null || jobId == null || lockedVideoPackages == null || lockedVideoPackages.isEmpty()) {
            return;
        }
        String jobReservationPrefix = IncrementalHlsRenditionCoordinator.buildJobReservationPrefix(jobId);
        String jobIdJsonNeedle = "\"jobId\":\"" + jobId + "\"";
        String effectiveReason = (reason != null && !reason.isBlank())
                ? reason.trim()
                : "Job candidate abandoned before activation.";
        Instant purgeAfter = lockedNow.plus(HlsPackagingRetentionPolicy.SUPERSEDED_RETENTION_GRACE);

        for (TrackPackageRecord pkg : lockedVideoPackages) {
            if (!"PROCESSING".equals(pkg.status())
                    || pkg.packageMode() != HlsPackageMode.VIDEO_ONLY
                    || (preservePackageIdOrNull != null && preservePackageIdOrNull.equals(pkg.id()))) {
                continue;
            }
            List<MediaHlsPackageRenditionRef> preRefs =
                    renditionPort.findRefsByPackageIdOrderBySortOrderAsc(pkg.id());
            boolean ownedByJob = pkg.artifactsManifestJson() != null
                    && pkg.artifactsManifestJson().contains(jobIdJsonNeedle);
            if (!ownedByJob && !preRefs.isEmpty()) {
                for (MediaHlsPackageRenditionRef ref : preRefs) {
                    if (ref.refRole() == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION
                            && ref.reservationToken() != null
                            && ref.reservationToken().startsWith(jobReservationPrefix)) {
                        ownedByJob = true;
                        break;
                    }
                }
            }
            if (!ownedByJob) {
                continue;
            }
            // Global Lock Order T7 (video + staged audio packages in id ASC) -> T8 (renditions) -> T9 (refs).
            // Never acquire T7-2 locks AFTER T8/T9 locks!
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
                        tp.id(), effectiveReason, lockedNow, purgeAfter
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
                || !Objects.equals(attemptPackageId, job.getCurrentPackageId())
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
        verifyCurrentVersionUuidMatchesIfAvailable(videoAsset.getId(), expectedVideoVersionNumber, expectedSourceVersionId);
    }

    private void verifyCurrentVersionUuidMatchesIfAvailable(
            UUID assetId,
            int expectedVersionNumber,
            UUID expectedSourceVersionId
    ) {
        if (mediaAssetVersionRepositoryPort != null) {
            Optional<MediaAssetVersion> versionOpt = mediaAssetVersionRepositoryPort
                    .findByAssetIdAndVersionNumber(assetId, expectedVersionNumber);
            if (versionOpt.isEmpty() || !expectedSourceVersionId.equals(versionOpt.get().getId())) {
                throw new StalePackagingLeaseException(
                        "Authoritative version UUID mismatch for media asset [" + assetId + "]."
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
