package com.universe.media.application.hls;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.MediaAssetVersionNotFoundException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.HybridHlsPackagingDisabledException;
import com.universe.media.contracts.exceptions.InvalidHlsRenditionSelectionException;
import com.universe.media.contracts.exceptions.MediaCandidatePackagingFencedException;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider.CandidatePackagingFenceAssessment;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Media-owned implementation of {@link MediaHlsHybridPackagingContract} providing
 * opt-in asynchronous durable {@link MediaVideoPackagingMode#HYBRID} job requests and
 * mode-scoped read-only status inspection without running FFmpeg or remote storage operations
 * inside HTTP requests.
 *
 * <p>Request admission is gated exclusively by {@code media.hls.hybrid.request.enabled}
 * (default {@code false}), independent of whether FFmpeg or worker execution is enabled in the
 * web process. Disabled requests fail closed before opening a DB transaction or creating any job.
 */
@Service
public class MediaHlsHybridPackagingContractService implements MediaHlsHybridPackagingContract {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final CreateMediaVideoPackagingJobUseCase createJobUseCase;
    private final CancelOrSupersedeMediaVideoPackagingUseCase cancelOrSupersedeUseCase;
    private final List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders;
    private final boolean hybridRequestEnabled;
    private final TransactionTemplate writeTransactionTemplate;
    private final HlsEncodingProfile defaultEncodingProfile;
    private final int defaultSegmentDurationSeconds;
    private final String defaultX264Preset;

    public MediaHlsHybridPackagingContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            CreateMediaVideoPackagingJobUseCase createJobUseCase,
            boolean hybridRequestEnabled
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                createJobUseCase,
                hybridRequestEnabled,
                (PlatformTransactionManager) null
        );
    }

    @Autowired
    public MediaHlsHybridPackagingContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            CreateMediaVideoPackagingJobUseCase createJobUseCase,
            ObjectProvider<CancelOrSupersedeMediaVideoPackagingUseCase> cancelOrSupersedeUseCaseProvider,
            ObjectProvider<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
            @Value("${media.hls.hybrid.packaging.enabled:true}") boolean hybridRequestEnabled,
            @Value("${media.hls.packaging.profile:compat-h264-v1}") String defaultEncodingProfile,
            @Value("${media.hls.packaging.segment-duration-seconds:6}") int defaultSegmentDurationSeconds,
            @Value("${media.hls.packaging.x264-preset:veryfast}") String defaultX264Preset
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                createJobUseCase,
                cancelOrSupersedeUseCaseProvider != null ? cancelOrSupersedeUseCaseProvider.getIfAvailable() : null,
                audioTrackTargetProviders != null ? audioTrackTargetProviders.orderedStream().toList() : List.of(),
                hybridRequestEnabled,
                transactionManagerProvider != null ? transactionManagerProvider.getIfAvailable() : null,
                HlsEncodingProfile.parseRequired(defaultEncodingProfile),
                defaultSegmentDurationSeconds,
                HlsEncodingProfile.validateX264PresetRequired(defaultX264Preset)
        );
    }

    public MediaHlsHybridPackagingContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            CreateMediaVideoPackagingJobUseCase createJobUseCase,
            boolean hybridRequestEnabled,
            PlatformTransactionManager transactionManager
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                createJobUseCase,
                null,
                List.of(),
                hybridRequestEnabled,
                transactionManager,
                HlsEncodingProfile.COMPAT_H264_V1,
                ClaimMediaVideoPackagingJobUseCase.DEFAULT_SEGMENT_DURATION_SECONDS,
                "veryfast"
        );
    }

    public MediaHlsHybridPackagingContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            CreateMediaVideoPackagingJobUseCase createJobUseCase,
            CancelOrSupersedeMediaVideoPackagingUseCase cancelOrSupersedeUseCase,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            boolean hybridRequestEnabled,
            PlatformTransactionManager transactionManager
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                createJobUseCase,
                cancelOrSupersedeUseCase,
                audioTrackTargetProviders,
                hybridRequestEnabled,
                transactionManager,
                HlsEncodingProfile.COMPAT_H264_V1,
                ClaimMediaVideoPackagingJobUseCase.DEFAULT_SEGMENT_DURATION_SECONDS,
                "veryfast"
        );
    }

    public MediaHlsHybridPackagingContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            CreateMediaVideoPackagingJobUseCase createJobUseCase,
            CancelOrSupersedeMediaVideoPackagingUseCase cancelOrSupersedeUseCase,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            boolean hybridRequestEnabled,
            PlatformTransactionManager transactionManager,
            HlsEncodingProfile defaultEncodingProfile,
            int defaultSegmentDurationSeconds
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                createJobUseCase,
                cancelOrSupersedeUseCase,
                audioTrackTargetProviders,
                hybridRequestEnabled,
                transactionManager,
                defaultEncodingProfile,
                defaultSegmentDurationSeconds,
                "veryfast"
        );
    }

    public MediaHlsHybridPackagingContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            CreateMediaVideoPackagingJobUseCase createJobUseCase,
            CancelOrSupersedeMediaVideoPackagingUseCase cancelOrSupersedeUseCase,
            List<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            boolean hybridRequestEnabled,
            PlatformTransactionManager transactionManager,
            HlsEncodingProfile defaultEncodingProfile,
            int defaultSegmentDurationSeconds,
            String defaultX264Preset
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort, "MediaAssetRepositoryPort cannot be null."
        );
        this.mediaAssetVersionRepositoryPort = Objects.requireNonNull(
                mediaAssetVersionRepositoryPort, "MediaAssetVersionRepositoryPort cannot be null."
        );
        this.packagingJobRepositoryPort = Objects.requireNonNull(
                packagingJobRepositoryPort, "MediaVideoPackagingJobRepositoryPort cannot be null."
        );
        this.trackPackagePort = Objects.requireNonNull(
                trackPackagePort, "MediaHlsTrackPackagePort cannot be null."
        );
        this.createJobUseCase = Objects.requireNonNull(
                createJobUseCase, "CreateMediaVideoPackagingJobUseCase cannot be null."
        );
        this.cancelOrSupersedeUseCase = cancelOrSupersedeUseCase;
        this.audioTrackTargetProviders = audioTrackTargetProviders != null ? List.copyOf(audioTrackTargetProviders) : List.of();
        this.hybridRequestEnabled = hybridRequestEnabled;
        this.defaultEncodingProfile = Objects.requireNonNull(defaultEncodingProfile, "defaultEncodingProfile cannot be null.");
        ClaimMediaVideoPackagingJobUseCase.validateSegmentDurationSeconds(defaultSegmentDurationSeconds);
        this.defaultSegmentDurationSeconds = defaultSegmentDurationSeconds;
        this.defaultX264Preset = HlsEncodingProfile.validateX264PresetRequired(defaultX264Preset);
        if (transactionManager != null) {
            TransactionTemplate tt = new TransactionTemplate(transactionManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            this.writeTransactionTemplate = tt;
        } else {
            this.writeTransactionTemplate = null;
        }
    }

    public boolean isHybridRequestAdmissionEnabled() {
        return hybridRequestEnabled;
    }

    @Override
    public HybridPackagingRequestResultDTO requestHybridPackaging(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
    ) {
        return doRequestHybridPackaging(null, videoMediaAssetId, expectedAudioTracks, null, null);
    }

    @Override
    public HybridPackagingRequestResultDTO requestHybridPackaging(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            List<String> requestedVideoRenditions
    ) {
        return doRequestHybridPackaging(null, videoMediaAssetId, expectedAudioTracks, requestedVideoRenditions, null);
    }

    @Override
    public HybridPackagingRequestResultDTO requestHybridPackaging(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        return doRequestHybridPackaging(
                null, videoMediaAssetId, expectedAudioTracks, requestedVideoRenditions, requestedEncodingProfileOrNull
        );
    }

    @Override
    public HybridPackagingRequestResultDTO requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
    ) {
        Objects.requireNonNull(preallocatedJobId, "preallocatedJobId cannot be null.");
        return doRequestHybridPackaging(preallocatedJobId, videoMediaAssetId, expectedAudioTracks, null, null);
    }

    @Override
    public HybridPackagingRequestResultDTO requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            List<String> requestedVideoRenditions
    ) {
        Objects.requireNonNull(preallocatedJobId, "preallocatedJobId cannot be null.");
        return doRequestHybridPackaging(preallocatedJobId, videoMediaAssetId, expectedAudioTracks, requestedVideoRenditions, null);
    }

    @Override
    public HybridPackagingRequestResultDTO requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        Objects.requireNonNull(preallocatedJobId, "preallocatedJobId cannot be null.");
        return doRequestHybridPackaging(
                preallocatedJobId, videoMediaAssetId, expectedAudioTracks, requestedVideoRenditions, requestedEncodingProfileOrNull
        );
    }

    private HybridPackagingRequestResultDTO doRequestHybridPackaging(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        // Fail closed BEFORE opening any DB transaction or acquiring any lock when admission is disabled.
        if (!hybridRequestEnabled) {
            throw new HybridHlsPackagingDisabledException(
                    "Hybrid HLS packaging request admission is disabled (media.hls.hybrid.request.enabled=false)."
            );
        }
        Objects.requireNonNull(videoMediaAssetId, "videoMediaAssetId cannot be null.");
        HlsEncodingProfile effectiveProfile = (requestedEncodingProfileOrNull != null
                && !requestedEncodingProfileOrNull.isBlank())
                ? HlsEncodingProfile.parseRequired(requestedEncodingProfileOrNull)
                : defaultEncodingProfile;
        HlsRequestedRenditions normalizedRenditions;
        try {
            normalizedRenditions = HlsRequestedRenditions.fromRequestOrNull(requestedVideoRenditions);
        } catch (IllegalArgumentException ex) {
            throw new InvalidHlsRenditionSelectionException(
                    ex.getMessage(),
                    requestedVideoRenditions != null ? requestedVideoRenditions : List.of(),
                    List.of("2160p", "1080p", "720p")
            );
        }
        String canonicalRequestedRenditions = normalizedRenditions != null ? normalizedRenditions.toCanonicalCsv() : null;

        List<ExpectedAudioTrackDTO> safeTracks = expectedAudioTracks != null ? expectedAudioTracks : List.of();
        for (ExpectedAudioTrackDTO track : safeTracks) {
            if (track == null) {
                throw new IllegalArgumentException("expectedAudioTracks cannot contain null elements.");
            }
            ProcessClaimedHybridHlsPackagingLeaseUseCase.resolveDestinationForAccessMode(track.accessMode());
        }

        if (writeTransactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return writeTransactionTemplate.execute(status ->
                    executeRequestHybridPackagingInTx(
                            preallocatedJobId, videoMediaAssetId, safeTracks, normalizedRenditions, canonicalRequestedRenditions, effectiveProfile
                    )
            );
        }
        return executeRequestHybridPackagingInTx(
                preallocatedJobId, videoMediaAssetId, safeTracks, normalizedRenditions, canonicalRequestedRenditions, effectiveProfile
        );
    }

    private HybridPackagingRequestResultDTO executeRequestHybridPackagingInTx(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> safeTracks,
            HlsRequestedRenditions normalizedRenditions,
            String canonicalRequestedRenditions,
            HlsEncodingProfile effectiveProfile
    ) {
        // STEP 1: Acquire MediaAsset lock FIRST (Global Lock Order) and validate eligibility
        MediaAsset videoAsset = mediaAssetRepositoryPort.findByIdForUpdate(videoMediaAssetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(videoMediaAssetId));
        if (videoAsset.getStatus() != MediaAssetStatus.ACTIVE) {
            throw new IllegalStateException(
                    "Cannot request Hybrid HLS packaging for non-ACTIVE video asset ["
                            + videoMediaAssetId + "]: " + videoAsset.getStatus()
            );
        }
        if (videoAsset.getMediaType() != MediaType.VIDEO) {
            throw new IllegalArgumentException(
                    "Hybrid HLS packaging requires MediaType.VIDEO, found: " + videoAsset.getMediaType()
            );
        }

        int currentVideoVersionNumber = videoAsset.getCurrentVersionNumber();
        MediaAssetVersion currentVideoVersion = mediaAssetVersionRepositoryPort
                .findByAssetIdAndVersionNumber(videoMediaAssetId, currentVideoVersionNumber)
                .orElseThrow(() -> new MediaAssetVersionNotFoundException(videoMediaAssetId, currentVideoVersionNumber));

        // STEP 2A (B4): If a durable preallocatedJobId was provided, reconcile by primary key FIRST
        // so already-terminal (SUCCEEDED/FAILED/CANCELLED) jobs are returned authoritatively without
        // creating duplicate packaging jobs.
        if (preallocatedJobId != null) {
            Optional<MediaVideoPackagingJob> existingById =
                    packagingJobRepositoryPort.findByIdForUpdate(preallocatedJobId);
            if (existingById.isPresent()) {
                MediaVideoPackagingJob existingJob = existingById.get();
                if (existingJob.getPackagingMode() != MediaVideoPackagingMode.HYBRID) {
                    throw new MediaPackagingModeConflictException(
                            videoMediaAssetId,
                            currentVideoVersion.getId(),
                            MediaVideoPackagingMode.HYBRID.name(),
                            existingJob.getPackagingMode().name(),
                            existingJob.getId(),
                            "Preallocated packaging job [" + preallocatedJobId
                                    + "] belongs to incompatible mode " + existingJob.getPackagingMode() + "."
                    );
                }
                if (!videoMediaAssetId.equals(existingJob.getAssetId())
                        || !currentVideoVersion.getId().equals(existingJob.getSourceVersionId())) {
                    throw new IllegalStateException(
                            "Preallocated HYBRID packaging job [" + preallocatedJobId
                                    + "] mismatches target video asset [" + videoMediaAssetId + "]."
                    );
                }
                if (!Objects.equals(existingJob.getRequestedRenditions(), canonicalRequestedRenditions)) {
                    throw new IllegalStateException(
                            "Preallocated HYBRID packaging job [" + preallocatedJobId
                                    + "] mismatches requestedRenditions (persisted=" + existingJob.getRequestedRenditions()
                                    + ", requested=" + canonicalRequestedRenditions + ")."
                    );
                }
                // Preserve safe idempotent replay by durable preallocatedJobId even if global
                // profile/segment/preset configuration changed after the job was originally created.
                HybridPackagingStatusDTO status = buildStatusSnapshot(
                        videoAsset, currentVideoVersion, existingJob, safeTracks, false
                );
                Optional<TrackPackageRecord> readyVideoRecOpt = trackPackagePort.findReadyPackage(
                        videoAsset.getId(),
                        currentVideoVersionNumber,
                        HlsPackageMode.VIDEO_ONLY,
                        HlsStorageDestination.PUBLIC_HLS
                );
                int jobExpectedSegDur = existingJob.getEffectiveSegmentDurationSeconds() != null
                        ? existingJob.getEffectiveSegmentDurationSeconds()
                        : existingJob.effectiveEncodingProfile().effectiveSegmentDurationSeconds(defaultSegmentDurationSeconds);
                boolean profileCompatible = readyVideoRecOpt.isPresent()
                        && HlsPackagingRetentionPolicy.matchesEncodingProfileAndSegmentDuration(
                                readyVideoRecOpt.get(),
                                existingJob.effectiveEncodingProfile(),
                                jobExpectedSegDur,
                                existingJob.getEffectiveX264Preset()
                        );
                PackagingRequestOutcome outcome = (profileCompatible
                        && isFullyReadyForRequestedTracksAndRenditions(status, normalizedRenditions))
                        ? PackagingRequestOutcome.ALREADY_READY
                        : PackagingRequestOutcome.REUSED_ACTIVE_JOB;
                return new HybridPackagingRequestResultDTO(
                        outcome,
                        existingJob.getId(),
                        existingJob.getStatus().name(),
                        videoMediaAssetId,
                        currentVideoVersionNumber,
                        status
                );
            }
        }

        // STEP 2B: Reuse an active HYBRID job idempotently; FAIL CLOSED if an opposite-mode (LEGACY) job is active
        Optional<MediaVideoPackagingJob> existingActive =
                packagingJobRepositoryPort.findActiveBySourceVersionIdForUpdate(currentVideoVersion.getId());
        if (existingActive.isPresent()) {
            MediaVideoPackagingJob activeJob = existingActive.get();
            if (activeJob.getPackagingMode() != MediaVideoPackagingMode.HYBRID) {
                throw new MediaPackagingModeConflictException(
                        videoMediaAssetId,
                        currentVideoVersion.getId(),
                        MediaVideoPackagingMode.HYBRID.name(),
                        activeJob.getPackagingMode().name(),
                        activeJob.getId(),
                        "Cannot request HYBRID HLS packaging for video asset [" + videoMediaAssetId
                                + "] v" + currentVideoVersionNumber + ": active " + activeJob.getPackagingMode()
                                + " job [" + activeJob.getId() + "] (" + activeJob.getStatus() + ") already exists."
                );
            }
            if (!Objects.equals(activeJob.getRequestedRenditions(), canonicalRequestedRenditions)) {
                throw new MediaPackagingModeConflictException(
                        videoMediaAssetId,
                        currentVideoVersion.getId(),
                        MediaVideoPackagingMode.HYBRID.name(),
                        activeJob.getPackagingMode().name(),
                        activeJob.getId(),
                        "Cannot request HYBRID HLS packaging with requestedRenditions=" + canonicalRequestedRenditions
                                + " for video asset [" + videoMediaAssetId + "] v" + currentVideoVersionNumber
                                + ": active HYBRID job [" + activeJob.getId() + "] already running with requestedRenditions="
                                + activeJob.getRequestedRenditions() + "."
                );
            }
            int expectedActiveSegDur = effectiveProfile.effectiveSegmentDurationSeconds(defaultSegmentDurationSeconds);
            String expectedActivePreset = effectiveProfile.resolveX264Preset(defaultX264Preset);
            if (activeJob.effectiveEncodingProfile() != effectiveProfile) {
                throw new MediaPackagingModeConflictException(
                        videoMediaAssetId,
                        currentVideoVersion.getId(),
                        MediaVideoPackagingMode.HYBRID.name(),
                        activeJob.getPackagingMode().name(),
                        activeJob.getId(),
                        "Cannot request HYBRID HLS packaging with encodingProfile=" + effectiveProfile.id()
                                + " for video asset [" + videoMediaAssetId + "] v" + currentVideoVersionNumber
                                + ": active HYBRID job [" + activeJob.getId() + "] already running with encodingProfile="
                                + activeJob.effectiveEncodingProfile().id() + "."
                );
            }
            if (activeJob.getEffectiveSegmentDurationSeconds() != null
                    && !activeJob.getEffectiveSegmentDurationSeconds().equals(expectedActiveSegDur)) {
                throw new MediaPackagingModeConflictException(
                        videoMediaAssetId,
                        currentVideoVersion.getId(),
                        MediaVideoPackagingMode.HYBRID.name(),
                        activeJob.getPackagingMode().name(),
                        activeJob.getId(),
                        "Cannot request HYBRID HLS packaging with effectiveSegmentDurationSeconds=" + expectedActiveSegDur
                                + " for video asset [" + videoMediaAssetId + "] v" + currentVideoVersionNumber
                                + ": active HYBRID job [" + activeJob.getId() + "] already running with effectiveSegmentDurationSeconds="
                                + activeJob.getEffectiveSegmentDurationSeconds() + "."
                );
            }
            if (activeJob.getEffectiveX264Preset() != null
                    && !activeJob.getEffectiveX264Preset().equals(expectedActivePreset)) {
                throw new MediaPackagingModeConflictException(
                        videoMediaAssetId,
                        currentVideoVersion.getId(),
                        MediaVideoPackagingMode.HYBRID.name(),
                        activeJob.getPackagingMode().name(),
                        activeJob.getId(),
                        "Cannot request HYBRID HLS packaging with effectiveX264Preset=" + expectedActivePreset
                                + " for video asset [" + videoMediaAssetId + "] v" + currentVideoVersionNumber
                                + ": active HYBRID job [" + activeJob.getId() + "] already running with effectiveX264Preset="
                                + activeJob.getEffectiveX264Preset() + "."
                );
            }
            HybridPackagingStatusDTO status = buildStatusSnapshot(
                    videoAsset, currentVideoVersion, activeJob, safeTracks, false
            );
            return new HybridPackagingRequestResultDTO(
                    PackagingRequestOutcome.REUSED_ACTIVE_JOB,
                    activeJob.getId(),
                    activeJob.getStatus().name(),
                    videoMediaAssetId,
                    currentVideoVersionNumber,
                    status
            );
        }

        // STEP 2C (CP04-B R5-A): Authoritative in-TX candidate fence strictly AFTER T1 (MediaAsset)
        // and T2 (Job) locks and BEFORE STEP 3/4 job creation, preventing a concurrent replacement
        // cancellation/supersession/disablement from racing into a brand-new active packaging job.
        for (MediaHlsAudioTrackTargetProvider provider : audioTrackTargetProviders) {
            if (provider == null) {
                continue;
            }
            CandidatePackagingFenceAssessment fence = provider.assessPackagingJobFence(
                    videoMediaAssetId,
                    preallocatedJobId,
                    videoAsset.getClientTag()
            );
            if (fence != null && fence.candidateOwned() && !fence.allowExecution()) {
                throw new MediaCandidatePackagingFencedException(
                        videoMediaAssetId,
                        preallocatedJobId,
                        fence.deferWithoutCancelling(),
                        fence.reason() != null
                                ? fence.reason()
                                : "Candidate packaging enqueue fenced for video asset [" + videoMediaAssetId + "]."
                );
            }
        }

        // STEP 3: If VIDEO_ONLY and every expected audio track already have compatible READY packages
        // matching requested renditions, encodingProfile, and effective segment duration, avoid redundant job.
        Optional<MediaVideoPackagingJob> latestHybridJobOpt =
                packagingJobRepositoryPort.findLatestBySourceVersionIdAndPackagingMode(
                        currentVideoVersion.getId(),
                        MediaVideoPackagingMode.HYBRID
                );
        Optional<TrackPackageRecord> existingReadyVideoOpt = trackPackagePort.findReadyPackage(
                videoAsset.getId(),
                currentVideoVersionNumber,
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        int expectedSegDur = effectiveProfile.effectiveSegmentDurationSeconds(defaultSegmentDurationSeconds);
        String expectedPreset = effectiveProfile.resolveX264Preset(defaultX264Preset);
        boolean existingVideoMatchesProfileAndSegDur = existingReadyVideoOpt.isPresent()
                && HlsPackagingRetentionPolicy.matchesEncodingProfileAndSegmentDuration(
                        existingReadyVideoOpt.get(), effectiveProfile, expectedSegDur, expectedPreset
                );
        HybridPackagingStatusDTO preStatus = buildStatusSnapshot(
                videoAsset, currentVideoVersion, latestHybridJobOpt.orElse(null), safeTracks, false
        );
        if (preallocatedJobId == null
                && existingVideoMatchesProfileAndSegDur
                && isFullyReadyForRequestedTracksAndRenditions(preStatus, normalizedRenditions)) {
            return new HybridPackagingRequestResultDTO(
                    PackagingRequestOutcome.ALREADY_READY,
                    preStatus.latestJobId(),
                    preStatus.latestJobStatus(),
                    videoMediaAssetId,
                    currentVideoVersionNumber,
                    preStatus
            );
        }

        // STEP 3B (Corrective01 R4 / OPTIMIZATION03): Preserve live Video + Audio playback continuity.
        // Reject rendition-changing OR profile/segment-duration-changing in-place repackaging of an
        // actively audio-backed READY VIDEO_ONLY package and require the existing staged replacement workflow.
        boolean renditionsDiffer = normalizedRenditions != null
                && !normalizedRenditions.matchesActualRenditionIds(preStatus.readyVideoRenditions());
        boolean profileOrSegDurDiffer = preStatus.videoOnlyReady() && !existingVideoMatchesProfileAndSegDur;
        if (preallocatedJobId == null
                && preStatus.videoOnlyReady()
                && preStatus.readyVideoPackageId() != null
                && (renditionsDiffer || profileOrSegDurDiffer)
                && (preStatus.hybridPlaybackArtifactsReady()
                        || trackPackagePort.existsReadyAudioPackageTargetingVideoPackage(preStatus.readyVideoPackageId()))) {
            throw new MediaPackagingModeConflictException(
                    videoMediaAssetId,
                    currentVideoVersion.getId(),
                    MediaVideoPackagingMode.HYBRID.name(),
                    MediaVideoPackagingMode.HYBRID.name(),
                    preStatus.latestJobId(),
                    "Cannot repackage active READY VIDEO_ONLY package [" + preStatus.readyVideoPackageId()
                            + "] in-place to renditions [" + canonicalRequestedRenditions
                            + "] / profile [" + effectiveProfile.id()
                            + "] while compatible READY AUDIO_ONLY tracks depend on it; use staged video replacement "
                            + "to preserve live playback continuity."
            );
        }

        // STEP 4: Delegate durable HYBRID job creation to CreateMediaVideoPackagingJobUseCase (joins current TX cleanly)
        MediaVideoPackagingJob createdJob = preallocatedJobId != null
                ? createJobUseCase.executeWithPreallocatedJobId(
                        preallocatedJobId,
                        videoMediaAssetId,
                        MediaVideoPackagingMode.HYBRID,
                        canonicalRequestedRenditions,
                        effectiveProfile,
                        MediaVideoPackagingJob.DEFAULT_MAX_ATTEMPTS
                )
                : createJobUseCase.execute(
                        videoMediaAssetId,
                        MediaVideoPackagingMode.HYBRID,
                        canonicalRequestedRenditions,
                        effectiveProfile,
                        MediaVideoPackagingJob.DEFAULT_MAX_ATTEMPTS
                );
        PackagingRequestOutcome outcome = (createdJob.getStatus() == MediaVideoPackagingJobStatus.PENDING
                && createdJob.getAttemptCount() == 0)
                ? PackagingRequestOutcome.ENQUEUED
                : PackagingRequestOutcome.REUSED_ACTIVE_JOB;
        HybridPackagingStatusDTO postStatus = buildStatusSnapshot(
                videoAsset, currentVideoVersion, createdJob, safeTracks, false
        );
        return new HybridPackagingRequestResultDTO(
                outcome,
                createdJob.getId(),
                createdJob.getStatus().name(),
                videoMediaAssetId,
                currentVideoVersionNumber,
                postStatus
        );
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PackagingJobSnapshotDTO> findPackagingJobById(UUID jobId) {
        if (jobId == null) {
            return Optional.empty();
        }
        return packagingJobRepositoryPort.findById(jobId)
                .map(job -> new PackagingJobSnapshotDTO(
                        job.getId(),
                        job.getAssetId(),
                        job.getSourceVersionNumber(),
                        job.getPackagingMode().name(),
                        job.getStatus().name(),
                        job.getAttemptCount(),
                        job.getMaxAttempts(),
                        job.getLastError(),
                        job.getCreatedAt(),
                        job.getUpdatedAt(),
                        job.getCompletedAt(),
                        HlsRequestedRenditions.toCanonicalIdsOrNull(job.getRequestedRenditions()),
                        job.getHeartbeatAt(),
                        job.getLeaseExpiresAt(),
                        toProgressDto(job)
                ));
    }

    @Override
    public void cancelPackagingForAsset(UUID videoMediaAssetId, String reason) {
        if (videoMediaAssetId == null || cancelOrSupersedeUseCase == null) {
            return;
        }
        cancelOrSupersedeUseCase.cancelAllForAssetDeletion(videoMediaAssetId, reason);
    }

    @Override
    public boolean cancelExactPackagingJob(UUID videoMediaAssetId, UUID jobId, String reason) {
        if (videoMediaAssetId == null || jobId == null || cancelOrSupersedeUseCase == null) {
            return false;
        }
        boolean cancelled = cancelOrSupersedeUseCase.cancelExactPackagingJob(videoMediaAssetId, jobId, reason);
        if (cancelled && !audioTrackTargetProviders.isEmpty()) {
            String effectiveReason = (reason != null && !reason.isBlank())
                    ? reason.trim()
                    : "Packaging job cancelled.";
            for (MediaHlsAudioTrackTargetProvider provider : audioTrackTargetProviders) {
                if (provider == null) {
                    continue;
                }
                try {
                    provider.onHybridJobPackagingOutcome(
                            videoMediaAssetId,
                            jobId,
                            false,
                            false,
                            false,
                            null,
                            true,
                            "PACKAGING_JOB_CANCELLED",
                            effectiveReason
                    );
                } catch (RuntimeException ignored) {
                    // Best-effort post-commit consumer notification; job cancellation is already durable.
                }
            }
        }
        return cancelled;
    }

    @Override
    public void preLockPackagingJobsForAssetInCurrentTransaction(UUID videoMediaAssetId) {
        if (videoMediaAssetId == null || cancelOrSupersedeUseCase == null) {
            return;
        }
        cancelOrSupersedeUseCase.preLockPackagingJobsForAssetInCurrentTransaction(videoMediaAssetId);
    }

    @Override
    public void cancelActivePackagingJobsForAssetInCurrentTransaction(UUID videoMediaAssetId, String reason) {
        if (videoMediaAssetId == null || cancelOrSupersedeUseCase == null) {
            return;
        }
        cancelOrSupersedeUseCase.cancelActivePackagingForArchiveInCurrentTransaction(videoMediaAssetId, reason);
    }

    @Override
    @Transactional(readOnly = true)
    public HybridPackagingStatusDTO getHybridPackagingStatus(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
    ) {
        return readHybridPackagingStatus(videoMediaAssetId, expectedAudioTracks, false);
    }

    @Override
    @Transactional
    public HybridPackagingStatusDTO getHybridPackagingStatusForShare(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
    ) {
        return readHybridPackagingStatus(videoMediaAssetId, expectedAudioTracks, true);
    }

    private HybridPackagingStatusDTO readHybridPackagingStatus(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            boolean currentReadLock
    ) {
        Objects.requireNonNull(videoMediaAssetId, "videoMediaAssetId cannot be null.");
        List<ExpectedAudioTrackDTO> safeTracks = expectedAudioTracks != null ? expectedAudioTracks : List.of();

        Optional<MediaAsset> videoAssetOpt = mediaAssetRepositoryPort.findById(videoMediaAssetId);
        if (videoAssetOpt.isEmpty()) {
            return new HybridPackagingStatusDTO(
                    videoMediaAssetId, null, false, null,
                    null, "NONE", 0, 0, null, null,
                    List.of(), false
            );
        }
        MediaAsset videoAsset = videoAssetOpt.get();
        Optional<MediaAssetVersion> currentVersionOpt = videoAsset.getCurrentVersionNumber() >= 1
                ? mediaAssetVersionRepositoryPort.findByAssetIdAndVersionNumber(
                        videoMediaAssetId, videoAsset.getCurrentVersionNumber())
                : Optional.empty();
        if (currentVersionOpt.isEmpty()) {
            return new HybridPackagingStatusDTO(
                    videoMediaAssetId, null, false, null,
                    null, "NONE", 0, 0, null, null,
                    List.of(), false
            );
        }
        MediaAssetVersion currentVersion = currentVersionOpt.get();
        Optional<MediaVideoPackagingJob> latestHybridJobOpt =
                packagingJobRepositoryPort.findLatestBySourceVersionIdAndPackagingMode(
                        currentVersion.getId(),
                        MediaVideoPackagingMode.HYBRID
                );
        return buildStatusSnapshot(videoAsset, currentVersion, latestHybridJobOpt.orElse(null), safeTracks, currentReadLock);
    }

    private HybridPackagingStatusDTO buildStatusSnapshot(
            MediaAsset videoAsset,
            MediaAssetVersion currentVideoVersion,
            MediaVideoPackagingJob latestHybridJob,
            List<ExpectedAudioTrackDTO> expectedAudioTracks,
            boolean currentReadLock
    ) {
        int videoVerNum = currentVideoVersion.getVersionNumber();
        Optional<TrackPackageRecord> readyVideoOpt = currentReadLock
                ? trackPackagePort.findReadyPackageForUpdate(
                        videoAsset.getId(),
                        videoVerNum,
                        HlsPackageMode.VIDEO_ONLY,
                        HlsStorageDestination.PUBLIC_HLS
                )
                : trackPackagePort.findReadyPackage(
                        videoAsset.getId(),
                        videoVerNum,
                        HlsPackageMode.VIDEO_ONLY,
                        HlsStorageDestination.PUBLIC_HLS
                );
        boolean videoOnlyReady = readyVideoOpt.isPresent();
        UUID readyVideoPkgId = readyVideoOpt.map(TrackPackageRecord::id).orElse(null);

        List<AudioTrackPackagingStatusDTO> audioStatuses = new ArrayList<>(expectedAudioTracks.size());
        boolean anyCompatibleAudioReady = false;
        for (ExpectedAudioTrackDTO expected : expectedAudioTracks) {
            HlsStorageDestination dest =
                    ProcessClaimedHybridHlsPackagingLeaseUseCase.resolveDestinationForAccessMode(expected.accessMode());
            Optional<MediaAsset> audioAssetOpt = mediaAssetRepositoryPort.findById(expected.audioMediaAssetId());
            if (audioAssetOpt.isEmpty()
                    || audioAssetOpt.get().getStatus() != MediaAssetStatus.ACTIVE
                    || audioAssetOpt.get().getMediaType() != MediaType.AUDIO
                    || audioAssetOpt.get().getCurrentVersionNumber() < 1) {
                audioStatuses.add(new AudioTrackPackagingStatusDTO(
                        expected.audioMediaAssetId(),
                        expected.accessMode(),
                        dest.name(),
                        null,
                        false,
                        false,
                        null
                ));
                continue;
            }
            int audioVerNum = audioAssetOpt.get().getCurrentVersionNumber();
            Optional<TrackPackageRecord> audioPkgOpt = currentReadLock
                    ? trackPackagePort.findReadyPackageForUpdate(
                            expected.audioMediaAssetId(),
                            audioVerNum,
                            HlsPackageMode.AUDIO_ONLY,
                            dest
                    )
                    : trackPackagePort.findReadyPackage(
                            expected.audioMediaAssetId(),
                            audioVerNum,
                            HlsPackageMode.AUDIO_ONLY,
                            dest
                    );
            boolean ready = audioPkgOpt.isPresent();
            boolean compatible = ready
                    && readyVideoPkgId != null
                    && readyVideoPkgId.equals(audioPkgOpt.get().targetVideoPackageId());
            if (compatible) {
                anyCompatibleAudioReady = true;
            }
            audioStatuses.add(new AudioTrackPackagingStatusDTO(
                    expected.audioMediaAssetId(),
                    expected.accessMode(),
                    dest.name(),
                    audioVerNum,
                    ready,
                    compatible,
                    audioPkgOpt.map(TrackPackageRecord::id).orElse(null)
            ));
        }

        List<String> readyVideoRenditions = readyVideoOpt
                .map(pkg -> extractReadyVideoRenditionIds(pkg.renditionsJson()))
                .orElse(List.of());
        String readyVideoBasePrefix = readyVideoOpt
                .map(TrackPackageRecord::basePrefix)
                .orElse(null);

        return new HybridPackagingStatusDTO(
                videoAsset.getId(),
                videoVerNum,
                videoOnlyReady,
                readyVideoPkgId,
                latestHybridJob != null ? latestHybridJob.getId() : null,
                latestHybridJob != null ? latestHybridJob.getStatus().name() : "NONE",
                latestHybridJob != null ? latestHybridJob.getAttemptCount() : 0,
                latestHybridJob != null ? latestHybridJob.getMaxAttempts() : 0,
                latestHybridJob != null ? latestHybridJob.getLastError() : null,
                latestHybridJob != null ? latestHybridJob.getUpdatedAt() : null,
                List.copyOf(audioStatuses),
                videoOnlyReady && anyCompatibleAudioReady,
                latestHybridJob != null ? HlsRequestedRenditions.toCanonicalIdsOrNull(latestHybridJob.getRequestedRenditions()) : null,
                readyVideoRenditions,
                readyVideoBasePrefix,
                latestHybridJob != null ? latestHybridJob.getHeartbeatAt() : null,
                latestHybridJob != null ? latestHybridJob.getLeaseExpiresAt() : null,
                toProgressDto(latestHybridJob)
        );
    }

    private static boolean isFullyReadyForRequestedTracksAndRenditions(
            HybridPackagingStatusDTO status,
            HlsRequestedRenditions requestedRenditions
    ) {
        if (!status.videoOnlyReady()) {
            return false;
        }
        if (requestedRenditions != null && !requestedRenditions.matchesActualRenditionIds(status.readyVideoRenditions())) {
            return false;
        }
        for (AudioTrackPackagingStatusDTO audio : status.audioTracks()) {
            if (!audio.ready() || !audio.compatibleWithReadyVideo()) {
                return false;
            }
        }
        return true;
    }

    static List<String> extractReadyVideoRenditionIds(String renditionsJson) {
        if (renditionsJson == null || renditionsJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(renditionsJson);
            JsonNode arrayNode = root.isArray() ? root : root.path("video");
            if (!arrayNode.isArray()) {
                return List.of();
            }
            List<String> ids = new ArrayList<>();
            for (JsonNode item : arrayNode) {
                String label = item.has("tier") && item.get("tier").isTextual()
                        ? item.get("tier").asText()
                        : (item.has("label") && item.get("label").isTextual()
                                ? item.get("label").asText()
                                : (item.has("id") && item.get("id").isTextual() ? item.get("id").asText() : null));
                if (label != null && !label.isBlank() && !ids.contains(label.trim())) {
                    ids.add(label.trim());
                }
            }
            return List.copyOf(ids);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static PackagingProgressDTO toProgressDto(MediaVideoPackagingJob job) {
        if (job == null) {
            return null;
        }
        HlsPackagingProgressSnapshot snap = null;
        if (job.getProgressJson() != null && !job.getProgressJson().isBlank()) {
            try {
                snap = HlsPackagingProgressSnapshot.fromJsonOrNull(job.getProgressJson());
            } catch (RuntimeException ignored) {
                snap = null;
            }
        }
        List<String> req = HlsRequestedRenditions.toCanonicalIdsOrNull(job.getRequestedRenditions());
        List<String> resolvedReq = (snap != null && !snap.requestedRenditions().isEmpty())
                ? snap.requestedRenditions()
                : (req != null ? req : List.of());

        // Terminal jobs MUST never present stale in-progress phase/ETA/in-flight activity as current activity.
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
                                    t.id(),
                                    t.completedSegments(),
                                    t.uploadedSegments(),
                                    status == MediaVideoPackagingJobStatus.SUCCEEDED ? "DONE" : terminalPhase
                            ))
                            .toList()
                    : List.of();
            boolean effectiveCheckpointRetained = status == MediaVideoPackagingJobStatus.FAILED
                    && snap != null
                    && snap.checkpointRetained();
            String effectiveDetailStage = (status == MediaVideoPackagingJobStatus.SUCCEEDED
                    || status == MediaVideoPackagingJobStatus.CANCELLED)
                    ? null
                    : (snap != null ? snap.detailStage() : null);
            return new PackagingProgressDTO(
                    terminalPhase,
                    terminalOverallPct,
                    terminalEncodePct,
                    snap != null ? snap.encodedSeconds() : null,
                    snap != null ? snap.totalDurationSeconds() : null,
                    null,
                    null,
                    null,
                    resolvedReq,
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
                    .map(t -> new PackagingTierProgressDTO(
                            t.id(),
                            t.completedSegments(),
                            t.uploadedSegments(),
                            t.state()
                    ))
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
                    resolvedReq,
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
                resolvedReq,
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
}
