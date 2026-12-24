package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobCandidate;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.CandidatePackagingFenceAssessment;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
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

/**
 * Claims or reclaims one eligible HLS packaging job using a bounded lock-free candidate scan
 * followed by strict Global Lock Order per candidate:
 * MediaAsset (FOR UPDATE) -> MediaVideoPackagingJob (FOR UPDATE) -> MediaVideoHlsPackage.
 */
@Service
public class ClaimMediaVideoPackagingJobUseCase {

    public static final int DEFAULT_CANDIDATE_BATCH_SIZE = 10;
    public static final int DEFAULT_SEGMENT_DURATION_SECONDS = 6;

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort;
    private final ClockPort clockPort;
    private final TransactionTemplate requiresNewTransactionTemplate;
    private final List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders;

    @Autowired
    public ClaimMediaVideoPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            ObjectProvider<MediaAssetVersionRepositoryPort> mediaAssetVersionRepositoryPortProvider,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            ClockPort clockPort,
            PlatformTransactionManager transactionManager,
            ObjectProvider<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPortProvider != null ? mediaAssetVersionRepositoryPortProvider.getIfAvailable() : null,
                packagingJobRepositoryPort,
                hlsPackageRepositoryPort,
                clockPort,
                transactionManager,
                audioTrackTargetProviders != null ? audioTrackTargetProviders.orderedStream().toList() : List.of()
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
        this.mediaAssetRepositoryPort = Objects.requireNonNull(mediaAssetRepositoryPort, "MediaAssetRepositoryPort cannot be null.");
        this.mediaAssetVersionRepositoryPort = mediaAssetVersionRepositoryPort;
        this.packagingJobRepositoryPort = Objects.requireNonNull(packagingJobRepositoryPort, "MediaVideoPackagingJobRepositoryPort cannot be null.");
        this.hlsPackageRepositoryPort = Objects.requireNonNull(hlsPackageRepositoryPort, "MediaVideoHlsPackageRepositoryPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
        Objects.requireNonNull(transactionManager, "PlatformTransactionManager cannot be null.");
        this.requiresNewTransactionTemplate = new TransactionTemplate(transactionManager);
        this.requiresNewTransactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.audioTrackTargetProviders = audioTrackTargetProviders != null ? List.copyOf(audioTrackTargetProviders) : List.of();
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
            Optional<ClaimedVideoPackagingLease> claimed = requiresNewTransactionTemplate.execute(status ->
                    tryClaimCandidateInTransaction(
                            candidate,
                            workerId.trim(),
                            leaseDuration,
                            outputProviderId,
                            outputBucketName.trim(),
                            segmentDurationSeconds,
                            expectedPackagingMode,
                            sourceLocalityFilter
                    )
            );
            if (claimed != null && claimed.isPresent()) {
                return claimed;
            }
        }
        return Optional.empty();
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
            HlsWorkerSourceLocalityFilter sourceLocalityFilter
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
            job.cancel("Asset inactive or source version superseded.", lockedNow);
            packagingJobRepositoryPort.save(job);
            return Optional.empty();
        }

        // Attempt exhaustion gate (expired lease on last allowed attempt)
        if (job.hasExhaustedAttempts()) {
            abandonPreviousAttemptPackageIfProcessing(job, "Expired lease on final allowed attempt.", lockedNow);
            job.markExhaustedFailure("Lease expired after maximum attempts (" + job.getMaxAttempts() + ").", lockedNow);
            packagingJobRepositoryPort.save(job);
            return Optional.empty();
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
                    job.cancel(reason, lockedNow);
                    packagingJobRepositoryPort.save(job);
                    return Optional.empty();
                }
            }
        }

        // STEP 3: Package lock THIRD — abandon old PROCESSING attempt on lease reclaim, then insert isolated new attempt
        abandonPreviousAttemptPackageIfProcessing(job, "Reclaimed after lease expiry.", lockedNow);

        UUID attemptPackageId = UUID.randomUUID();
        UUID packageUuid = UUID.randomUUID();
        int nextAttemptNumber = job.getAttemptCount() + 1;
        StorageKey basePrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                job.getAssetId(),
                job.getSourceVersionNumber(),
                packageUuid
        );

        int effectiveSegmentDurationSeconds = job.getEffectiveSegmentDurationSeconds() != null
                ? job.getEffectiveSegmentDurationSeconds()
                : segmentDurationSeconds;
        validateSegmentDurationSeconds(effectiveSegmentDurationSeconds);

        MediaVideoHlsPackage attemptPackage = MediaVideoHlsPackage.startProcessing(
                attemptPackageId,
                job.getAssetId(),
                job.getSourceVersionId(),
                job.getSourceVersionNumber(),
                packageUuid,
                nextAttemptNumber,
                outputProviderId,
                outputBucketName,
                basePrefix,
                effectiveSegmentDurationSeconds,
                lockedNow
        );
        MediaVideoHlsPackage savedPackage = hlsPackageRepositoryPort.save(attemptPackage);

        long leaseGeneration = job.claimOrReclaimLease(workerId, attemptPackageId, leaseDuration, lockedNow);
        MediaVideoPackagingJob savedJob = packagingJobRepositoryPort.save(job);

        return Optional.of(new ClaimedVideoPackagingLease(
                savedJob.getId(),
                savedJob.getAssetId(),
                savedJob.getSourceVersionId(),
                savedJob.getSourceVersionNumber(),
                savedPackage.getId(),
                savedPackage.getPackageUuid(),
                leaseGeneration,
                savedJob.getAttemptCount(),
                savedPackage.getStorageProviderId(),
                savedPackage.getStorageBucketName(),
                savedPackage.getBasePrefix(),
                savedPackage.getMasterManifestKey(),
                savedJob.getLeaseExpiresAt(),
                savedPackage.getSegmentDurationSeconds(),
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
