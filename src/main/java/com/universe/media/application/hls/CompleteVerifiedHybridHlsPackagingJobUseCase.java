package com.universe.media.application.hls;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.AudioTrackReferenceAssessment;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoHlsPackage;
import com.universe.media.domain.MediaVideoHlsPackageStatus;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.MediaVisibility;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Atomic fenced metadata publication and job completion service for Hybrid HLS packaging jobs.
 *
 * <p>Enforces the Global Lock Order established across Media &amp; Screen:
 * <ul>
 *   <li>{@code VIDEO_ONLY} publication:
 *       {@code MediaAsset(video) FOR UPDATE -> MediaVideoPackagingJob FOR UPDATE -> media_hls_track_packages FOR UPDATE}.</li>
 *   <li>{@code AUDIO_ONLY} publication:
 *       {@code MediaAsset(min(video,audio)) FOR UPDATE -> MediaAsset(max(video,audio)) FOR UPDATE
 *       -> MediaVideoPackagingJob FOR UPDATE -> ScreenEntryAudioTrack(ORDER BY id ASC) FOR UPDATE
 *       -> media_hls_track_packages FOR UPDATE}.</li>
 *   <li>Job completion:
 *       {@code MediaAsset(video) FOR UPDATE -> MediaVideoPackagingJob FOR UPDATE -> MediaVideoHlsPackage FOR UPDATE}.</li>
 * </ul>
 *
 * <p>Never holds DB transactions across FFmpeg, source download, R2 upload, or remote verification.
 * Never fabricates a legacy READY row in {@code media_video_hls_packages}.
 */
@Service
public class CompleteVerifiedHybridHlsPackagingJobUseCase {

    public static final Duration SUPERSEDED_RETENTION_GRACE = Duration.ofDays(7);

    private static final String HYBRID_TRACKING_ATTEMPT_NOTE =
            "Completed via Hybrid HLS typed track packages (media_hls_track_packages); no legacy combined artifacts written.";

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final ClockPort clockPort;

    public CompleteVerifiedHybridHlsPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            ClockPort clockPort
    ) {
        this(
                mediaAssetRepositoryPort,
                null,
                packagingJobRepositoryPort,
                hlsPackageRepositoryPort,
                trackPackagePort,
                clockPort
        );
    }

    @Autowired
    public CompleteVerifiedHybridHlsPackagingJobUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            ClockPort clockPort
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort, "MediaAssetRepositoryPort cannot be null."
        );
        this.mediaAssetVersionRepositoryPort = mediaAssetVersionRepositoryPort;
        this.packagingJobRepositoryPort = Objects.requireNonNull(
                packagingJobRepositoryPort, "MediaVideoPackagingJobRepositoryPort cannot be null."
        );
        this.hlsPackageRepositoryPort = Objects.requireNonNull(
                hlsPackageRepositoryPort, "MediaVideoHlsPackageRepositoryPort cannot be null."
        );
        this.trackPackagePort = Objects.requireNonNull(
                trackPackagePort, "MediaHlsTrackPackagePort cannot be null."
        );
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
    }

    /**
     * Advisory read-only DB fencing check used to fail fast before expensive FFmpeg/R2 work.
     * Authoritative READY publication fencing is enforced atomically under {@code FOR UPDATE} locks
     * in {@link #publishVerifiedVideoOnlyReadyPackage} and {@link #publishVerifiedAudioOnlyReadyPackage}.
     */
    @Transactional(readOnly = true)
    public boolean isVideoLeaseStillAuthoritativelyHeld(
            UUID videoAssetId,
            UUID jobId,
            String workerId,
            long expectedLeaseGeneration,
            int expectedVideoVersionNumber
    ) {
        if (videoAssetId == null || jobId == null || workerId == null || workerId.isBlank()
                || expectedLeaseGeneration < 1L || expectedVideoVersionNumber < 1) {
            return false;
        }
        Optional<MediaAsset> assetOpt = mediaAssetRepositoryPort.findById(videoAssetId);
        if (assetOpt.isEmpty()) {
            return false;
        }
        MediaAsset asset = assetOpt.get();
        if (asset.getStatus() != MediaAssetStatus.ACTIVE
                || asset.getMediaType() != MediaType.VIDEO
                || asset.getCurrentVersionNumber() != expectedVideoVersionNumber) {
            return false;
        }
        Optional<MediaVideoPackagingJob> jobOpt = packagingJobRepositoryPort.findById(jobId);
        if (jobOpt.isEmpty()) {
            return false;
        }
        MediaVideoPackagingJob job = jobOpt.get();
        Instant now = clockPort.now();
        return videoAssetId.equals(job.getAssetId())
                && job.getPackagingMode() == MediaVideoPackagingMode.HYBRID
                && job.getSourceVersionNumber() == expectedVideoVersionNumber
                && job.getStatus() == MediaVideoPackagingJobStatus.LEASED
                && job.getLeaseGeneration() == expectedLeaseGeneration
                && workerId.trim().equals(job.getLeaseOwner())
                && job.isLeaseActiveAt(now);
    }

    /**
     * Advisory read-only DB fencing check verifying BOTH the Hybrid video packaging job lease AND
     * that the pinned audio source asset remains ACTIVE at {@code expectedAudioVersionNumber} with
     * destination-safe visibility before FFmpeg/R2 upload.
     */
    @Transactional(readOnly = true)
    public boolean isAudioLeaseAndSourceStillAuthoritativelyHeld(
            UUID videoAssetId,
            UUID jobId,
            String workerId,
            long expectedLeaseGeneration,
            int expectedVideoVersionNumber,
            UUID audioAssetId,
            int expectedAudioVersionNumber,
            HlsStorageDestination destination
    ) {
        if (!isVideoLeaseStillAuthoritativelyHeld(
                videoAssetId, jobId, workerId, expectedLeaseGeneration, expectedVideoVersionNumber)) {
            return false;
        }
        if (audioAssetId == null || expectedAudioVersionNumber < 1 || destination == null) {
            return false;
        }
        Optional<MediaAsset> audioOpt = mediaAssetRepositoryPort.findById(audioAssetId);
        if (audioOpt.isEmpty()) {
            return false;
        }
        MediaAsset audio = audioOpt.get();
        if (audio.getStatus() != MediaAssetStatus.ACTIVE
                || audio.getMediaType() != MediaType.AUDIO
                || audio.getCurrentVersionNumber() != expectedAudioVersionNumber) {
            return false;
        }
        if (destination == HlsStorageDestination.PUBLIC_HLS && audio.getVisibility() != MediaVisibility.PUBLIC) {
            return false;
        }
        return true;
    }

    /**
     * Atomically validates the active Hybrid worker lease, pinned video source version, and
     * {@code HYBRID} job mode under row locks before publishing a verified {@code VIDEO_ONLY}
     * READY record into {@code media_hls_track_packages}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public TrackPackageRecord publishVerifiedVideoOnlyReadyPackage(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedSourceVersionId,
            int expectedVideoVersionNumber,
            TrackPackageRecord candidateRecord
    ) {
        return publishVerifiedVideoOnlyReadyPackage(
                videoAssetId,
                jobId,
                attemptPackageId,
                workerId,
                expectedLeaseGeneration,
                expectedSourceVersionId,
                expectedVideoVersionNumber,
                candidateRecord,
                List.of()
        );
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public TrackPackageRecord publishVerifiedVideoOnlyReadyPackage(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID expectedSourceVersionId,
            int expectedVideoVersionNumber,
            TrackPackageRecord candidateRecord,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(attemptPackageId, "attemptPackageId cannot be null.");
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        Objects.requireNonNull(expectedSourceVersionId, "expectedSourceVersionId cannot be null.");
        Objects.requireNonNull(candidateRecord, "candidateRecord cannot be null.");

        if (candidateRecord.packageMode() != HlsPackageMode.VIDEO_ONLY
                || candidateRecord.destination() != HlsStorageDestination.PUBLIC_HLS
                || !videoAssetId.equals(candidateRecord.assetId())
                || !expectedSourceVersionId.equals(candidateRecord.sourceVersionId())
                || candidateRecord.sourceVersionNumber() != expectedVideoVersionNumber) {
            throw new IllegalArgumentException("VIDEO_ONLY candidate record identity mismatch.");
        }

        // STEP 1: MediaAsset(video) lock FIRST (T1)
        MediaAsset videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoAssetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(videoAssetId));

        // STEP 2: Job lock SECOND (T2)
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));

        Instant lockedNow = clockPort.now();
        validateAuthoritativeHybridLeaseAndVideoAsset(
                videoAsset,
                job,
                attemptPackageId,
                workerId,
                expectedLeaseGeneration,
                expectedVideoVersionNumber,
                lockedNow
        );
        if (!expectedSourceVersionId.equals(job.getSourceVersionId())) {
            throw new StalePackagingLeaseException(
                    "Job [" + jobId + "] sourceVersionId mismatch: expected=" + expectedSourceVersionId
                            + ", actual=" + job.getSourceVersionId() + "."
            );
        }
        verifyCurrentVersionUuidMatchesIfAvailable(videoAssetId, expectedVideoVersionNumber, expectedSourceVersionId);

        // STEP 2.5 (T5): Candidate replacement fencing strictly AFTER T1 & T2 and BEFORE T7
        enforceCandidatePackagingFence(videoAsset, job, audioTrackTargetProviders);

        // STEP 3: Track package lock THIRD (T7)
        HlsRequestedRenditions requestedRenditions =
                HlsRequestedRenditions.fromCanonicalCsvOrNull(job.getRequestedRenditions());
        Optional<TrackPackageRecord> existingReadyOpt = trackPackagePort.findReadyPackageForUpdate(
                videoAssetId,
                expectedVideoVersionNumber,
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        if (existingReadyOpt.isPresent()) {
            TrackPackageRecord existing = existingReadyOpt.get();
            if (isCompatibleReadyVideoPackage(
                    existing, videoAssetId, expectedSourceVersionId, expectedVideoVersionNumber, requestedRenditions)) {
                return existing;
            }
            // CP06-B2 / Corrective01 R4: Safe in-place repackaging supersession ONLY when existing
            // READY VIDEO_ONLY package belongs to the exact same (videoAssetId, sourceVersionId,
            // sourceVersionNumber), differs in renditions from an explicit requestedRenditions
            // selection, AND has ZERO dependent READY AUDIO_ONLY packages (preserving live playback
            // continuity; audio-backed published/playable videos must use staged replacement).
            if (requestedRenditions != null
                    && isCompatibleReadyVideoPackage(existing, videoAssetId, expectedSourceVersionId, expectedVideoVersionNumber)) {
                if (trackPackagePort.existsReadyAudioPackageTargetingVideoPackage(existing.id())) {
                    throw new MediaPackagingModeConflictException(
                            videoAssetId,
                            expectedSourceVersionId,
                            MediaVideoPackagingMode.HYBRID.name(),
                            MediaVideoPackagingMode.HYBRID.name(),
                            jobId,
                            "Refusing in-place VIDEO_ONLY supersession of READY package [" + existing.id()
                                    + "] for asset [" + videoAssetId + "] v" + expectedVideoVersionNumber
                                    + " because compatible READY AUDIO_ONLY packages depend on it; "
                                    + "use staged video replacement to preserve live playback continuity."
                    );
                }
                trackPackagePort.markSupersededWithoutRemoteDelete(
                        existing.id(),
                        lockedNow,
                        lockedNow.plus(SUPERSEDED_RETENTION_GRACE)
                );
            } else {
                throw new IllegalStateException(
                        "Incompatible READY VIDEO_ONLY package [" + existing.id() + "] already exists for asset ["
                                + videoAssetId + "] v" + expectedVideoVersionNumber + "."
                );
            }
        }

        TrackPackageRecord timestamped = withLockedTimestamps(candidateRecord, lockedNow);
        return trackPackagePort.saveNewReadyPackage(timestamped);
    }

    /**
     * Atomically validates the active Hybrid worker lease, pinned video &amp; audio versions,
     * destination visibility, authoritative consumer references, and target video compatibility
     * under deterministic row locks before publishing (and, only when proven unreferenced,
     * atomically superseding) a verified {@code AUDIO_ONLY} READY record.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public TrackPackageRecord publishVerifiedAudioOnlyReadyPackage(
            UUID videoAssetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            int expectedVideoVersionNumber,
            UUID expectedTargetVideoPackageId,
            UUID audioAssetId,
            UUID expectedAudioSourceVersionId,
            int expectedAudioVersionNumber,
            HlsStorageDestination destination,
            TrackPackageRecord candidateRecord,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        Objects.requireNonNull(attemptPackageId, "attemptPackageId cannot be null.");
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        Objects.requireNonNull(expectedTargetVideoPackageId, "expectedTargetVideoPackageId cannot be null.");
        Objects.requireNonNull(audioAssetId, "audioAssetId cannot be null.");
        Objects.requireNonNull(expectedAudioSourceVersionId, "expectedAudioSourceVersionId cannot be null.");
        Objects.requireNonNull(destination, "destination cannot be null.");
        Objects.requireNonNull(candidateRecord, "candidateRecord cannot be null.");
        if (videoAssetId.equals(audioAssetId)) {
            throw new IllegalArgumentException("videoAssetId and audioAssetId cannot be identical.");
        }
        if (candidateRecord.packageMode() != HlsPackageMode.AUDIO_ONLY
                || candidateRecord.destination() != destination
                || !audioAssetId.equals(candidateRecord.assetId())
                || !expectedAudioSourceVersionId.equals(candidateRecord.sourceVersionId())
                || candidateRecord.sourceVersionNumber() != expectedAudioVersionNumber
                || !expectedTargetVideoPackageId.equals(candidateRecord.targetVideoPackageId())) {
            throw new IllegalArgumentException("AUDIO_ONLY candidate record identity mismatch.");
        }

        // STEP 1: Deterministic MediaAsset lock ordering by UUID string ascending (matches CHAR(36) PK order)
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

        // STEP 2: Job lock SECOND
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));

        Instant lockedNow = clockPort.now();
        validateAuthoritativeHybridLeaseAndVideoAsset(
                videoAsset,
                job,
                attemptPackageId,
                workerId,
                expectedLeaseGeneration,
                expectedVideoVersionNumber,
                lockedNow
        );

        // Authoritative audio asset lifecycle, type, version, and destination visibility checks
        if (audioAsset.getStatus() != MediaAssetStatus.ACTIVE
                || audioAsset.getMediaType() != MediaType.AUDIO
                || audioAsset.getCurrentVersionNumber() != expectedAudioVersionNumber) {
            throw new StalePackagingLeaseException(
                    "Audio asset [" + audioAssetId + "] changed or became inactive before READY publication (status="
                            + audioAsset.getStatus() + ", currentVersion=" + audioAsset.getCurrentVersionNumber()
                            + ", expectedVersion=" + expectedAudioVersionNumber + ")."
            );
        }
        verifyCurrentVersionUuidMatchesIfAvailable(audioAssetId, expectedAudioVersionNumber, expectedAudioSourceVersionId);

        if (destination == HlsStorageDestination.PUBLIC_HLS && audioAsset.getVisibility() != MediaVisibility.PUBLIC) {
            throw new UnsupportedHlsSourceMediaException(
                    "Protected audio asset [" + audioAssetId + "] with visibility " + audioAsset.getVisibility()
                            + " cannot be published to PUBLIC_HLS."
            );
        }

        // STEP 3: Candidate fencing (T5) & consumer track reference assessment (T6) strictly AFTER T1 & T2
        List<MediaHlsAudioTrackTargetProvider> providers = audioTrackTargetProviders != null
                ? audioTrackTargetProviders
                : List.of();
        enforceCandidatePackagingFence(videoAsset, job, providers);
        String logicalAccessMode = destination == HlsStorageDestination.PRIVATE_HLS ? "PRIVATE" : "PUBLIC";
        boolean anyTargetVideoEligible = false;
        boolean anyOtherActiveVideoRef = false;
        boolean anyAmbiguousRef = false;
        for (MediaHlsAudioTrackTargetProvider provider : providers) {
            if (provider == null) {
                continue;
            }
            AudioTrackReferenceAssessment assessment = provider.assessAudioTrackReferencesForPublication(
                    videoAssetId,
                    jobId,
                    videoAsset.getClientTag(),
                    audioAssetId,
                    logicalAccessMode
            );
            if (assessment == null) {
                anyAmbiguousRef = true;
            } else {
                anyTargetVideoEligible |= assessment.targetVideoEligible();
                anyOtherActiveVideoRef |= assessment.referencedByOtherActiveVideoTarget();
                anyAmbiguousRef |= assessment.ambiguousOrUnattachedReference();
            }
        }
        if (!providers.isEmpty() && !anyTargetVideoEligible) {
            throw new StalePackagingLeaseException(
                    "Audio asset [" + audioAssetId + "] is no longer an active " + logicalAccessMode
                            + " track for video asset [" + videoAssetId + "] at publication commit."
            );
        }

        // STEP 4: Verify target VIDEO_ONLY READY package and lock any existing READY AUDIO_ONLY package
        Optional<TrackPackageRecord> readyVideoOpt = trackPackagePort.findReadyPackageForUpdate(
                videoAssetId,
                expectedVideoVersionNumber,
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        if (readyVideoOpt.isEmpty() || !expectedTargetVideoPackageId.equals(readyVideoOpt.get().id())) {
            throw new StalePackagingLeaseException(
                    "Authoritative READY VIDEO_ONLY target package [" + expectedTargetVideoPackageId
                            + "] is no longer active for video asset [" + videoAssetId + "] v"
                            + expectedVideoVersionNumber + "."
            );
        }

        Optional<TrackPackageRecord> existingAudioOpt = trackPackagePort.findReadyPackageForUpdate(
                audioAssetId,
                expectedAudioVersionNumber,
                HlsPackageMode.AUDIO_ONLY,
                destination
        );
        if (existingAudioOpt.isPresent()) {
            TrackPackageRecord existing = existingAudioOpt.get();
            if (isCompatibleReadyAudioPackage(
                    existing, audioAssetId, expectedAudioSourceVersionId, expectedAudioVersionNumber, destination, expectedTargetVideoPackageId)) {
                return existing;
            }

            // Fail-closed RI-03 reference guard before supersession under V101 single-target uq_hls_track_pkg_one_ready
            assertSafeToSupersedeExistingAudioPackage(
                    videoAssetId,
                    expectedVideoVersionNumber,
                    expectedTargetVideoPackageId,
                    audioAssetId,
                    existing,
                    providers.isEmpty(),
                    anyOtherActiveVideoRef,
                    anyAmbiguousRef
            );

            // Atomic supersession + replacement READY insert inside THIS SAME REQUIRES_NEW transaction.
            // Any failure in saveNewReadyPackage rolls back markSupersededWithoutRemoteDelete cleanly.
            trackPackagePort.markSupersededWithoutRemoteDelete(
                    existing.id(),
                    lockedNow,
                    lockedNow.plus(SUPERSEDED_RETENTION_GRACE)
            );
        }

        TrackPackageRecord timestamped = withLockedTimestamps(candidateRecord, lockedNow);
        return trackPackagePort.saveNewReadyPackage(timestamped);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public MediaVideoPackagingJob completeVerifiedHybridJob(
            UUID assetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID verifiedVideoTrackPackageId
    ) {
        return completeVerifiedHybridJob(
                assetId,
                jobId,
                attemptPackageId,
                workerId,
                expectedLeaseGeneration,
                verifiedVideoTrackPackageId,
                List.of()
        );
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public MediaVideoPackagingJob completeVerifiedHybridJob(
            UUID assetId,
            UUID jobId,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
            UUID verifiedVideoTrackPackageId,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders
    ) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");
        Objects.requireNonNull(jobId, "Job ID cannot be null.");
        Objects.requireNonNull(attemptPackageId, "attemptPackageId cannot be null.");
        Objects.requireNonNull(workerId, "workerId cannot be null.");
        Objects.requireNonNull(verifiedVideoTrackPackageId, "verifiedVideoTrackPackageId cannot be null.");

        // STEP 1: MediaAsset lock FIRST (T1)
        MediaAsset asset = mediaAssetRepositoryPort.findByIdForUpdate(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));

        // STEP 2: Job lock SECOND (T2)
        MediaVideoPackagingJob job = packagingJobRepositoryPort.findByIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Packaging job not found: " + jobId));

        Instant now = clockPort.now();
        String trimmedWorker = workerId.trim();

        validateAuthoritativeHybridLeaseAndVideoAsset(
                asset,
                job,
                attemptPackageId,
                trimmedWorker,
                expectedLeaseGeneration,
                job.getSourceVersionNumber(),
                now
        );

        // STEP 2.5 (T5): Enforce candidate replacement fencing before T7 package locks
        enforceCandidatePackagingFence(asset, job, audioTrackTargetProviders);

        // STEP 3A (T7-1): Lock legacy media_video_hls_packages FIRST (matches CancelOrSupersedeMediaVideoPackagingUseCase)
        MediaVideoHlsPackage attemptPkg = hlsPackageRepositoryPort.findByIdForUpdate(attemptPackageId)
                .orElseThrow(() -> new IllegalStateException("Tracking attempt package not found: " + attemptPackageId));
        if (attemptPkg.getStatus() != MediaVideoHlsPackageStatus.PROCESSING) {
            throw new StalePackagingLeaseException(
                    "Tracking attempt package [" + attemptPackageId + "] is not PROCESSING (status="
                            + attemptPkg.getStatus() + ")."
            );
        }

        // STEP 3B (T7-2): Lock Hybrid media_hls_track_packages SECOND (strict intra-tier T7 order!)
        Optional<TrackPackageRecord> readyVideoOpt = trackPackagePort.findReadyPackageForUpdate(
                assetId,
                job.getSourceVersionNumber(),
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        if (readyVideoOpt.isEmpty() || !verifiedVideoTrackPackageId.equals(readyVideoOpt.get().id())) {
            throw new IllegalStateException(
                    "Verified READY VIDEO_ONLY track package [" + verifiedVideoTrackPackageId
                            + "] not found for asset [" + assetId + "] v" + job.getSourceVersionNumber() + "."
            );
        }

        attemptPkg.markAbandoned(
                HYBRID_TRACKING_ATTEMPT_NOTE,
                MediaVideoHlsPackage.computeAbandonedOnReclaimPurgeAfter(now),
                now
        );
        hlsPackageRepositoryPort.save(attemptPkg);

        job.markSucceeded(trimmedWorker, expectedLeaseGeneration, attemptPackageId, now);
        return packagingJobRepositoryPort.save(job);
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
            MediaHlsAudioTrackTargetProvider.CandidatePackagingFenceAssessment fence =
                    provider.assessPackagingJobFence(videoAsset.getId(), job.getId(), videoAsset.getClientTag());
            if (fence != null && fence.candidateOwned() && !fence.allowExecution()) {
                throw new StalePackagingLeaseException(
                        fence.reason() != null && !fence.reason().isBlank()
                                ? fence.reason()
                                : "Candidate replacement for video [" + videoAsset.getId()
                                        + "] job [" + job.getId() + "] is no longer eligible for packaging."
                );
            }
        }
    }

    private void validateAuthoritativeHybridLeaseAndVideoAsset(
            MediaAsset videoAsset,
            MediaVideoPackagingJob job,
            UUID attemptPackageId,
            String workerId,
            long expectedLeaseGeneration,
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
                    "Hybrid publication/completion rejected for non-HYBRID job [" + job.getId()
                            + "] (mode=" + job.getPackagingMode() + ")."
            );
        }
        String trimmedWorker = workerId.trim();
        if (job.getStatus() != MediaVideoPackagingJobStatus.LEASED
                || job.getLeaseGeneration() != expectedLeaseGeneration
                || !trimmedWorker.equals(job.getLeaseOwner())
                || !attemptPackageId.equals(job.getCurrentPackageId())
                || !job.isLeaseActiveAt(lockedNow)) {
            throw new StalePackagingLeaseException(
                    "Stale or expired lease for hybrid packaging job [" + job.getId() + "] (worker=" + workerId
                            + ", expectedGen=" + expectedLeaseGeneration + ", actualGen=" + job.getLeaseGeneration()
                            + ", leaseExpiresAt=" + job.getLeaseExpiresAt() + ", now=" + lockedNow + ")."
            );
        }
        if (videoAsset.getStatus() != MediaAssetStatus.ACTIVE || videoAsset.getMediaType() != MediaType.VIDEO) {
            throw new StalePackagingLeaseException(
                    "Cannot publish/complete hybrid packaging for ineligible video asset [" + videoAsset.getId()
                            + "] (status=" + videoAsset.getStatus() + ", type=" + videoAsset.getMediaType() + ")."
            );
        }
        if (videoAsset.getCurrentVersionNumber() != expectedVideoVersionNumber
                || job.getSourceVersionNumber() != expectedVideoVersionNumber) {
            throw new StalePackagingLeaseException(
                    "Stale source version for video asset [" + videoAsset.getId() + "]: expected="
                            + expectedVideoVersionNumber + ", jobVersion=" + job.getSourceVersionNumber()
                            + ", current=" + videoAsset.getCurrentVersionNumber() + "."
            );
        }
    }

    private void verifyCurrentVersionUuidMatchesIfAvailable(
            UUID assetId,
            int expectedVersionNumber,
            UUID expectedVersionId
    ) {
        if (mediaAssetVersionRepositoryPort == null) {
            return;
        }
        Optional<MediaAssetVersion> versionOpt =
                mediaAssetVersionRepositoryPort.findByAssetIdAndVersionNumber(assetId, expectedVersionNumber);
        if (versionOpt.isEmpty() || !expectedVersionId.equals(versionOpt.get().getId())) {
            throw new StalePackagingLeaseException(
                    "Authoritative version UUID mismatch for asset [" + assetId + "] v" + expectedVersionNumber
                            + ": expected=" + expectedVersionId + "."
            );
        }
    }

    private void assertSafeToSupersedeExistingAudioPackage(
            UUID videoAssetId,
            int expectedVideoVersionNumber,
            UUID expectedTargetVideoPackageId,
            UUID audioAssetId,
            TrackPackageRecord existingAudio,
            boolean noReferenceProvidersConfigured,
            boolean referencedByOtherActiveVideoTarget,
            boolean ambiguousOrUnattachedReference
    ) {
        if (noReferenceProvidersConfigured || referencedByOtherActiveVideoTarget || ambiguousOrUnattachedReference) {
            throw new HybridAudioPackageTargetConflictException(
                    audioAssetId,
                    existingAudio.id(),
                    existingAudio.targetVideoPackageId(),
                    expectedTargetVideoPackageId,
                    "Refusing to supersede READY AUDIO_ONLY package [" + existingAudio.id()
                            + "] (targetVideoPackageId=" + existingAudio.targetVideoPackageId()
                            + ") for audio asset [" + audioAssetId
                            + "]: active or ambiguous references exist across another video target under V101 single-target constraint."
            );
        }
        UUID existingTargetVideoId = existingAudio.targetVideoPackageId();
        if (existingTargetVideoId == null) {
            throw new HybridAudioPackageTargetConflictException(
                    audioAssetId,
                    existingAudio.id(),
                    null,
                    expectedTargetVideoPackageId,
                    "Refusing to supersede READY AUDIO_ONLY package [" + existingAudio.id()
                            + "] with null targetVideoPackageId."
            );
        }
        Optional<TrackPackageRecord> priorVideoPkgOpt = trackPackagePort.findById(existingTargetVideoId);
        if (priorVideoPkgOpt.isEmpty()) {
            throw new HybridAudioPackageTargetConflictException(
                    audioAssetId,
                    existingAudio.id(),
                    existingTargetVideoId,
                    expectedTargetVideoPackageId,
                    "Refusing to supersede READY AUDIO_ONLY package [" + existingAudio.id()
                            + "]: prior target video package [" + existingTargetVideoId + "] could not be verified."
            );
        }
        TrackPackageRecord priorVideoPkg = priorVideoPkgOpt.get();
        if (!videoAssetId.equals(priorVideoPkg.assetId()) && "READY".equals(priorVideoPkg.status())) {
            throw new HybridAudioPackageTargetConflictException(
                    audioAssetId,
                    existingAudio.id(),
                    existingTargetVideoId,
                    expectedTargetVideoPackageId,
                    "Refusing to supersede READY AUDIO_ONLY package [" + existingAudio.id()
                            + "]: bound to active READY video package [" + existingTargetVideoId
                            + "] of different video asset [" + priorVideoPkg.assetId() + "]."
            );
        }
        if (videoAssetId.equals(priorVideoPkg.assetId())
                && priorVideoPkg.sourceVersionNumber() >= expectedVideoVersionNumber
                && "READY".equals(priorVideoPkg.status())) {
            throw new HybridAudioPackageTargetConflictException(
                    audioAssetId,
                    existingAudio.id(),
                    existingTargetVideoId,
                    expectedTargetVideoPackageId,
                    "Refusing to supersede READY AUDIO_ONLY package [" + existingAudio.id()
                            + "]: bound to current/newer READY video package [" + existingTargetVideoId + "]."
            );
        }
    }

    public static boolean isCompatibleReadyVideoPackage(
            TrackPackageRecord record,
            UUID videoAssetId,
            UUID sourceVersionId,
            int sourceVersionNumber
    ) {
        return isCompatibleReadyVideoPackage(record, videoAssetId, sourceVersionId, sourceVersionNumber, null);
    }

    public static boolean isCompatibleReadyVideoPackage(
            TrackPackageRecord record,
            UUID videoAssetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            HlsRequestedRenditions requestedRenditions
    ) {
        boolean baseMatch = record != null
                && "READY".equals(record.status())
                && record.packageMode() == HlsPackageMode.VIDEO_ONLY
                && record.destination() == HlsStorageDestination.PUBLIC_HLS
                && videoAssetId.equals(record.assetId())
                && sourceVersionId.equals(record.sourceVersionId())
                && record.sourceVersionNumber() == sourceVersionNumber;
        if (!baseMatch) {
            return false;
        }
        if (requestedRenditions == null) {
            return true;
        }
        List<String> actualRenditions =
                MediaHlsHybridPackagingContractService.extractReadyVideoRenditionIds(record.renditionsJson());
        return requestedRenditions.matchesActualRenditionIds(actualRenditions);
    }

    public static boolean isCompatibleReadyAudioPackage(
            TrackPackageRecord record,
            UUID audioAssetId,
            UUID audioSourceVersionId,
            int audioSourceVersionNumber,
            HlsStorageDestination destination,
            UUID targetVideoPackageId
    ) {
        return record != null
                && "READY".equals(record.status())
                && record.packageMode() == HlsPackageMode.AUDIO_ONLY
                && record.destination() == destination
                && audioAssetId.equals(record.assetId())
                && audioSourceVersionId.equals(record.sourceVersionId())
                && record.sourceVersionNumber() == audioSourceVersionNumber
                && targetVideoPackageId.equals(record.targetVideoPackageId());
    }

    private static TrackPackageRecord withLockedTimestamps(TrackPackageRecord c, Instant lockedNow) {
        return new TrackPackageRecord(
                c.id(),
                c.assetId(),
                c.sourceVersionId(),
                c.sourceVersionNumber(),
                c.packageUuid(),
                c.packageMode(),
                c.destination(),
                c.storageProviderId(),
                c.storageBucketName(),
                c.basePrefix(),
                c.entryManifestKey(),
                c.entryManifestSha256(),
                c.targetVideoPackageId(),
                c.segmentDurationSeconds(),
                c.durationSeconds(),
                c.sampleRateHz(),
                c.channels(),
                c.renditionsJson(),
                c.artifactsManifestJson(),
                c.totalSizeBytes(),
                c.objectCount(),
                "READY",
                lockedNow,
                c.verifiedAt() != null ? c.verifiedAt() : lockedNow,
                lockedNow
        );
    }
}
