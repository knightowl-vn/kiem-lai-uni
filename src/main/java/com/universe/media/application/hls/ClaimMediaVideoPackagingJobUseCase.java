package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobCandidate;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.CandidatePackagingFenceAssessment;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeStatus;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Claims or reclaims one eligible HLS packaging job using a bounded lock-free candidate scan
 * followed by strict Global Lock Order per candidate:
 * MediaAsset (FOR UPDATE) -> MediaVideoPackagingJob (FOR UPDATE) -> MediaVideoHlsPackage.
 */
@Service
public class ClaimMediaVideoPackagingJobUseCase {

    public static final int DEFAULT_CANDIDATE_BATCH_SIZE = 50;
    public static final int DEFAULT_SEGMENT_DURATION_SECONDS = 6;

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort;
    private final ClockPort clockPort;
    private final TransactionTemplate requiresNewTransactionTemplate;
    private final List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders;
    private final CompleteVerifiedIncrementalHlsPublicationUseCase incrementalPublicationUseCase;
    private final MediaSourceIntakeRepositoryPort sourceIntakeRepositoryPortOrNull;

    @Autowired
    public ClaimMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            ObjectProvider<MediaAssetVersionRepositoryPort> mediaAssetVersionRepositoryPortProvider,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager,
            ObjectProvider<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            ObjectProvider<CompleteVerifiedIncrementalHlsPublicationUseCase> incrementalPublicationUseCaseProvider,
            ObjectProvider<MediaSourceIntakeRepositoryPort> sourceIntakeRepositoryPortProvider
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPortProvider != null ? mediaAssetVersionRepositoryPortProvider.getIfAvailable() : null,
                packagingJobRepositoryPort,
                hlsPackageRepositoryPort,
                clockPort,
                transactionManager,
                audioTrackTargetProviders != null ? audioTrackTargetProviders.orderedStream().toList() : List.of(),
                incrementalPublicationUseCaseProvider != null ? incrementalPublicationUseCaseProvider.getIfAvailable() : null,
                sourceIntakeRepositoryPortProvider != null ? sourceIntakeRepositoryPortProvider.getIfAvailable() : null
        );
    }

    public ClaimMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager
    ) {
        this(
                mediaAssetRepositoryPort,
                null,
                packagingJobRepositoryPort,
                hlsPackageRepositoryPort,
                clockPort,
                transactionManager,
                List.of()
        );
    }

    public ClaimMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        this(
                mediaAssetRepositoryPort,
                null,
                packagingJobRepositoryPort,
                hlsPackageRepositoryPort,
                clockPort,
                transactionManager,
                audioTrackTargetProviders
        );
    }

    public ClaimMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                hlsPackageRepositoryPort,
                clockPort,
                transactionManager,
                audioTrackTargetProviders,
                null
        );
    }

    public ClaimMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            CompleteVerifiedIncrementalHlsPublicationUseCase incrementalPublicationUseCase
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                hlsPackageRepositoryPort,
                clockPort,
                transactionManager,
                audioTrackTargetProviders,
                incrementalPublicationUseCase,
                null
        );
    }

    public ClaimMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            CompleteVerifiedIncrementalHlsPublicationUseCase incrementalPublicationUseCase,
            MediaSourceIntakeRepositoryPort sourceIntakeRepositoryPortOrNull
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(mediaAssetRepositoryPort, "MediaAssetRepositoryPort cannot be null.");
        this.mediaAssetVersionRepositoryPort = mediaAssetVersionRepositoryPort;
        this.packagingJobRepositoryPort = Objects.requireNonNull(packagingJobRepositoryPort, "MediaVideoPackagingJobRepositoryPort cannot be null.");
        this.hlsPackageRepositoryPort = Objects.requireNonNull(hlsPackageRepositoryPort, "MediaVideoHlsPackageRepositoryPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
        Objects.requireNonNull(transactionManager, "PlatformTransactionManager cannot be null.");
        this.requiresNewTransactionTemplate = new TransactionTemplate(transactionManager);
        this.requiresNewTransactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.audioTrackTargetProviders = audioTrackTargetProviders != null ? List.copyOf(audioTrackTargetProviders) : List.of();
        this.incrementalPublicationUseCase = incrementalPublicationUseCase;
        this.sourceIntakeRepositoryPortOrNull = sourceIntakeRepositoryPortOrNull;
    }

    public Optional<ClaimedVideoPackagingLease> claimNext(
            String workerId,
            Duration leaseDuration,
            StorageProviderId outputProviderId,
            String outputBucketName
    ) {
        return claimNext(
                workerId,
                leaseDuration,
                outputProviderId,
                outputBucketName,
                DEFAULT_SEGMENT_DURATION_SECONDS
        );
    }

    public Optional<ClaimedVideoPackagingLease> claimNext(
            String workerId,
            Duration leaseDuration,
            StorageProviderId outputProviderId,
            String outputBucketName,
            int segmentDurationSeconds
    ) {
        return claimNext(
                workerId,
                leaseDuration,
                outputProviderId,
                outputBucketName,
                segmentDurationSeconds,
                MediaVideoPackagingMode.LEGACY
        );
    }

    public Optional<ClaimedVideoPackagingLease> claimNext(
            String workerId,
            Duration leaseDuration,
            StorageProviderId outputProviderId,
            String outputBucketName,
            int segmentDurationSeconds,
            MediaVideoPackagingMode expectedPackagingMode
    ) {
        return claimNext(
                workerId,
                leaseDuration,
                outputProviderId,
                outputBucketName,
                segmentDurationSeconds,
                expectedPackagingMode,
                HlsWorkerSourceLocalityFilter.any()
        );
    }

    public Optional<ClaimedVideoPackagingLease> claimNext(
            String workerId,
            Duration leaseDuration,
            StorageProviderId outputProviderId,
            String outputBucketName,
            int segmentDurationSeconds,
            MediaVideoPackagingMode expectedPackagingMode,
            HlsWorkerSourceLocalityFilter sourceLocalityFilter
    ) {
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        if (workerId.isBlank()) {
            throw new IllegalArgumentException("workerId cannot be blank.");
        }
        Objects.requireNonNull(leaseDuration, "leaseDuration cannot be null.");
        Objects.requireNonNull(outputProviderId, "outputProviderId cannot be null.");
        if (outputBucketName == null || outputBucketName.isBlank()) {
            throw new IllegalArgumentException("outputBucketName cannot be blank.");
        }
        validateSegmentDurationSeconds(segmentDurationSeconds);
        Objects.requireNonNull(expectedPackagingMode, "expectedPackagingMode cannot be null.");
        Objects.requireNonNull(sourceLocalityFilter, "sourceLocalityFilter cannot be null.");

        Instant scanNow = clockPort.now();
        List<MediaVideoPackagingJobCandidate> candidates = sourceLocalityFilter.isRestricted()
                ? packagingJobRepositoryPort.findClaimableCandidates(
                        expectedPackagingMode, sourceLocalityFilter, scanNow, DEFAULT_CANDIDATE_BATCH_SIZE
                )
                : packagingJobRepositoryPort.findClaimableCandidates(
                        expectedPackagingMode, scanNow, DEFAULT_CANDIDATE_BATCH_SIZE
                );

        for (MediaVideoPackagingJobCandidate candidate : candidates) {
            AtomicReference<FencedJobCancellationNotice> fencedCancellationRef = new AtomicReference<>();
            Optional<ClaimedVideoPackagingLease> claimed = requiresNewTransactionTemplate.execute(status ->
                    tryClaimCandidateInTransaction(
                            candidate,
                            workerId.trim(),
                            leaseDuration,
                            outputProviderId,
                            outputBucketName.trim(),
                            segmentDurationSeconds,
                            expectedPackagingMode,
                            sourceLocalityFilter,
                            fencedCancellationRef
                    )
            );
            FencedJobCancellationNotice fencedNotice = fencedCancellationRef.get();
            if (fencedNotice != null && expectedPackagingMode == MediaVideoPackagingMode.HYBRID
                    && !audioTrackTargetProviders.isEmpty()) {
                notifyPostCommitIntakeFenceCancellation(fencedNotice);
            }
            if (claimed != null && claimed.isPresent()) {
                return claimed;
            }
        }
        return Optional.empty();
    }

    private record FencedJobCancellationNotice(UUID assetId, UUID jobId, String reason) {
    }

    private void notifyPostCommitIntakeFenceCancellation(FencedJobCancellationNotice notice) {
        for (MediaHlsAudioTrackTargetProvider provider : audioTrackTargetProviders) {
            if (provider == null) {
                continue;
            }
            try {
                provider.onHybridJobPackagingOutcome(
                        notice.assetId(),
                        notice.jobId(),
                        false,
                        false,
                        false,
                        null,
                        true,
                        "INTAKE_CANCELLED",
                        notice.reason()
                );
            } catch (RuntimeException ignored) {
                // Best-effort post-commit notification; packaging job cancellation is already committed.
            }
        }
    }

    public static void validateSegmentDurationSeconds(int segmentDurationSeconds) {
        if (segmentDurationSeconds < MediaVideoHlsPackage.MIN_SEGMENT_DURATION_SECONDS
                || segmentDurationSeconds > MediaVideoHlsPackage.MAX_SEGMENT_DURATION_SECONDS) {
            throw new IllegalArgumentException(
                    "segmentDurationSeconds must be between "
                            + MediaVideoHlsPackage.MIN_SEGMENT_DURATION_SECONDS + " and "
                            + MediaVideoHlsPackage.MAX_SEGMENT_DURATION_SECONDS + ", got: " + segmentDurationSeconds
            );
        }
    }

    private Optional<ClaimedVideoPackagingLease> tryClaimCandidateInTransaction(
            MediaVideoPackagingJobCandidate candidate,
            String workerId,
            Duration leaseDuration,
            StorageProviderId outputProviderId,
            String outputBucketName,
            int segmentDurationSeconds,
            MediaVideoPackagingMode expectedPackagingMode,
            HlsWorkerSourceLocalityFilter sourceLocalityFilter,
            AtomicReference<FencedJobCancellationNotice> fencedCancellationOut
    ) {
        // STEP 1: MediaAsset lock FIRST (eliminates implicit InnoDB FK S-lock cycle on Package INSERT)
        Optional<MediaAsset> assetOpt = mediaAssetRepositoryPort.findByIdForUpdate(candidate.assetId());
        if (assetOpt.isEmpty()) {
            return Optional.empty();
        }
        MediaAsset asset = assetOpt.get();

        // STEP 2: Job lock SECOND
        Optional<MediaVideoPackagingJob> jobOpt = packagingJobRepositoryPort.findByIdForUpdate(candidate.jobId());
        if (jobOpt.isEmpty()) {
            return Optional.empty();
        }
        MediaVideoPackagingJob job = jobOpt.get();

        // Mode isolation gate under row lock: never consume or mutate a job belonging to the opposite mode
        if (job.getPackagingMode() != expectedPackagingMode) {
            return Optional.empty();
        }

        // Source-locality isolation gate under row lock (AUD-12): re-verify exact job.sourceVersionId
        // storage_provider_id strictly BEFORE any lease, attempt-count, exhaustion, or cancellation mutation.
        if (sourceLocalityFilter.isRestricted() && !matchesSourceLocalityUnderLock(job, sourceLocalityFilter)) {
            return Optional.empty();
        }

        // Capture authoritative time STRICTLY AFTER acquiring both DB row locks so lock waits
        // never issue already-shortened/expired leases or evaluate stale eligibility timestamps.
        Instant lockedNow = clockPort.now();

        if (!job.isClaimableAt(lockedNow)) {
            return Optional.empty();
        }

        // Source validity gate
        if (asset.getStatus() != MediaAssetStatus.ACTIVE
                || asset.getCurrentVersionNumber() != job.getSourceVersionNumber()) {
            abandonPreviousAttemptPackageIfProcessing(job, "Asset inactive or source version superseded.", lockedNow);
            abandonJobOwnedHybridCandidatesIfPresent(asset.getId(), job, "Asset inactive or source version superseded.");
            job.cancel("Asset inactive or source version superseded.", lockedNow);
            packagingJobRepositoryPort.save(job);
            return Optional.empty();
        }

        // Attempt exhaustion gate (expired lease on last allowed attempt)
        if (job.hasExhaustedAttempts()) {
            abandonPreviousAttemptPackageIfProcessing(job, "Expired lease on final allowed attempt.", lockedNow);
            abandonJobOwnedHybridCandidatesIfPresent(asset.getId(), job, "Expired lease on final allowed attempt.");
            job.markExhaustedFailure("Lease expired after maximum attempts (" + job.getMaxAttempts() + ").", lockedNow);
            packagingJobRepositoryPort.save(job);
            return Optional.empty();
        }

        // STEP 2.4 (FINAL-GUARDS01): Non-locking durable source-intake claim fence under T1 -> T2.
        // Never acquires a row lock on media_source_intakes (preserving T0 -> T1 -> T2 lock ordering).
        // Prevents any job linked to a cancelled, failed, or unfinalized intake from being claimed,
        // and deterministically self-heal-cancels ONLY this exact job if its intake was cancelled/failed.
        if (sourceIntakeRepositoryPortOrNull != null) {
            Optional<MediaSourceIntake> intakeOpt = sourceIntakeRepositoryPortOrNull.findByPackagingJobId(job.getId());
            if (intakeOpt.isPresent()) {
                MediaSourceIntake originatingIntake = intakeOpt.get();
                MediaSourceIntakeStatus intakeStatus = originatingIntake.getStatus();
                if (intakeStatus == MediaSourceIntakeStatus.CANCELLED
                        || intakeStatus == MediaSourceIntakeStatus.INTAKE_FAILED) {
                    String fenceReason = "Originating source intake [" + originatingIntake.getId()
                            + "] is " + intakeStatus + "; cancelling exact packaging job.";
                    abandonPreviousAttemptPackageIfProcessing(job, fenceReason, lockedNow);
                    abandonJobOwnedHybridCandidatesIfPresent(asset.getId(), job, fenceReason);
                    job.cancel(fenceReason, lockedNow);
                    packagingJobRepositoryPort.save(job);
                    if (fencedCancellationOut != null) {
                        fencedCancellationOut.set(new FencedJobCancellationNotice(asset.getId(), job.getId(), fenceReason));
                    }
                    return Optional.empty();
                }
                if (intakeStatus != MediaSourceIntakeStatus.PACKAGING_JOB_CREATED) {
                    // Handoff still in flight (READY_FOR_PACKAGING / SOURCE_VERIFIED / VALIDATING_SOURCE):
                    // defer cleanly without cancelling until finalization commits or cancels.
                    return Optional.empty();
                }
            }
        }

        // STEP 2.5 (CP04-B B5): Authoritative T5 candidate replacement fencing strictly AFTER
        // T1 MediaAsset and T2 Job locks and BEFORE T7 package locks. Never falls through to
        // ordinary live-entry processing for terminal or disabled candidate jobs.
        if (expectedPackagingMode == MediaVideoPackagingMode.HYBRID && !audioTrackTargetProviders.isEmpty()) {
            for (MediaHlsAudioTrackTargetProvider provider : audioTrackTargetProviders) {
                if (provider == null) {
                    continue;
                }
                CandidatePackagingFenceAssessment fence = provider.assessPackagingJobFence(
                        asset.getId(),
                        job.getId(),
                        asset.getClientTag()
                );
                if (fence == null || !fence.candidateOwned()) {
                    continue;
                }
                if (fence.deferWithoutCancelling()) {
                    return Optional.empty();
                }
                if (!fence.allowExecution()) {
                    String reason = fence.reason() != null && !fence.reason().isBlank()
                            ? fence.reason()
                            : "Candidate replacement is no longer active.";
                    abandonPreviousAttemptPackageIfProcessing(job, reason, lockedNow);
                    abandonJobOwnedHybridCandidatesIfPresent(asset.getId(), job, reason);
                    job.cancel(reason, lockedNow);
                    packagingJobRepositoryPort.save(job);
                    return Optional.empty();
                }
            }
        }

        // STEP 3: Abandon any historical PROCESSING tracking attempt on lease reclaim (if present).
        // Under V115 canonical immutable HLS decoupling, new HYBRID leases do NOT insert placeholder
        // rows into legacy media_video_hls_packages (current_package_id remains NULL).
        abandonPreviousAttemptPackageIfProcessing(job, "Reclaimed after lease expiry.", lockedNow);

        int effectiveSegmentDurationSeconds = job.getEffectiveSegmentDurationSeconds() != null
                ? job.getEffectiveSegmentDurationSeconds()
                : segmentDurationSeconds;
        validateSegmentDurationSeconds(effectiveSegmentDurationSeconds);

        long leaseGeneration = job.claimOrReclaimLease(workerId, null, leaseDuration, lockedNow);
        MediaVideoPackagingJob savedJob = packagingJobRepositoryPort.save(job);

        return Optional.of(new ClaimedVideoPackagingLease(
                savedJob.getId(),
                savedJob.getAssetId(),
                savedJob.getSourceVersionId(),
                savedJob.getSourceVersionNumber(),
                null,
                null,
                leaseGeneration,
                savedJob.getAttemptCount(),
                outputProviderId,
                outputBucketName,
                null,
                null,
                savedJob.getLeaseExpiresAt(),
                effectiveSegmentDurationSeconds,
                savedJob.getPackagingMode(),
                savedJob.getRequestedRenditions(),
                savedJob.getEncodingProfile(),
                savedJob.getEffectiveX264Preset(),
                savedJob.getJobIntent(),
                savedJob.getExpectedActiveVideoPackageId(),
                savedJob.getExpectedActiveVideoPackageVersion(),
                savedJob.getIncrementalIntentJson()
        ));
    }

    private boolean matchesSourceLocalityUnderLock(
            MediaVideoPackagingJob job,
            HlsWorkerSourceLocalityFilter sourceLocalityFilter
    ) {
        if (!sourceLocalityFilter.matchesStorageRoot(job.getTargetStorageRootId())) {
            return false;
        }
        if (sourceLocalityFilter.matchMode() == HlsWorkerSourceLocalityFilter.MatchMode.ANY) {
            return true;
        }
        if (mediaAssetVersionRepositoryPort == null) {
            // Fail closed: cannot prove source-locality eligibility without version repository access.
            return false;
        }
        Optional<MediaAssetVersion> versionOpt = mediaAssetVersionRepositoryPort.findById(job.getSourceVersionId());
        if (versionOpt.isEmpty()) {
            versionOpt = mediaAssetVersionRepositoryPort
                    .findByAssetIdAndVersionNumber(job.getAssetId(), job.getSourceVersionNumber())
                    .filter(v -> job.getSourceVersionId().equals(v.getId()));
        }
        return versionOpt
                .map(v -> sourceLocalityFilter.matches(v.getStorageLocation().providerId()))
                .orElse(false);
    }

    private void abandonJobOwnedHybridCandidatesIfPresent(UUID videoAssetId, MediaVideoPackagingJob job, String reason) {
        if (incrementalPublicationUseCase == null || job.getPackagingMode() != MediaVideoPackagingMode.HYBRID) {
            return;
        }
        incrementalPublicationUseCase.abandonJobOwnedProcessingCandidates(videoAssetId, job.getId(), null, reason);
    }

    private void abandonPreviousAttemptPackageIfProcessing(MediaVideoPackagingJob job, String reason, Instant now) {
        UUID previousPkgId = job.getCurrentPackageId();
        if (previousPkgId == null) {
            return;
        }
        hlsPackageRepositoryPort.findByIdForUpdate(previousPkgId).ifPresent(prevPkg -> {
            if (prevPkg.getStatus() == MediaVideoHlsPackageStatus.PROCESSING) {
                Instant purgeAfter = MediaVideoHlsPackage.computeAbandonedOnReclaimPurgeAfter(now);
                prevPkg.markAbandoned(reason, purgeAfter, now);
                hlsPackageRepositoryPort.save(prevPkg);
            }
        });
    }
}
