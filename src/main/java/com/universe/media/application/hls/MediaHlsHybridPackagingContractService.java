package com.universe.media.application.hls;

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
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract;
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

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final CreateMediaVideoPackagingJobUseCase createJobUseCase;
    private final boolean hybridRequestEnabled;
    private final TransactionTemplate writeTransactionTemplate;

    public MediaHlsHybridPackagingContractService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            CreateMediaVideoPackagingJobUseCase createJobUseCase
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                createJobUseCase,
                false,
                (PlatformTransactionManager) null
        );
    }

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
            @Value("${media.hls.hybrid.request.enabled:false}") boolean hybridRequestEnabled,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                createJobUseCase,
                hybridRequestEnabled,
                transactionManagerProvider != null ? transactionManagerProvider.getIfAvailable() : null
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
        this.hybridRequestEnabled = hybridRequestEnabled;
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
        // Fail closed BEFORE opening any DB transaction or acquiring any lock when admission is disabled.
        if (!hybridRequestEnabled) {
            throw new HybridHlsPackagingDisabledException(
                    "Hybrid HLS packaging request admission is disabled (media.hls.hybrid.request.enabled=false)."
            );
        }
        Objects.requireNonNull(videoMediaAssetId, "videoMediaAssetId cannot be null.");
        List<ExpectedAudioTrackDTO> safeTracks = expectedAudioTracks != null ? expectedAudioTracks : List.of();
        for (ExpectedAudioTrackDTO track : safeTracks) {
            if (track == null) {
                throw new IllegalArgumentException("expectedAudioTracks cannot contain null elements.");
            }
            ProcessClaimedHybridHlsPackagingLeaseUseCase.resolveDestinationForAccessMode(track.accessMode());
        }

        if (writeTransactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            return writeTransactionTemplate.execute(status ->
                    executeRequestHybridPackagingInTx(videoMediaAssetId, safeTracks)
            );
        }
        return executeRequestHybridPackagingInTx(videoMediaAssetId, safeTracks);
    }

    private HybridPackagingRequestResultDTO executeRequestHybridPackagingInTx(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> safeTracks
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

        // STEP 2: Reuse an active HYBRID job idempotently; FAIL CLOSED if an opposite-mode (LEGACY) job is active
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
            HybridPackagingStatusDTO status = buildStatusSnapshot(videoAsset, currentVideoVersion, activeJob, safeTracks);
            return new HybridPackagingRequestResultDTO(
                    PackagingRequestOutcome.REUSED_ACTIVE_JOB,
                    activeJob.getId(),
                    activeJob.getStatus().name(),
                    videoMediaAssetId,
                    currentVideoVersionNumber,
                    status
            );
        }

        // STEP 3: If VIDEO_ONLY and every expected audio track already have compatible READY packages, avoid redundant job.
        // Scope latest-job resolution strictly to HYBRID so a prior SUCCEEDED LEGACY job never masks Hybrid status.
        Optional<MediaVideoPackagingJob> latestHybridJobOpt =
                packagingJobRepositoryPort.findLatestBySourceVersionIdAndPackagingMode(
                        currentVideoVersion.getId(),
                        MediaVideoPackagingMode.HYBRID
                );
        HybridPackagingStatusDTO preStatus = buildStatusSnapshot(
                videoAsset, currentVideoVersion, latestHybridJobOpt.orElse(null), safeTracks
        );
        if (isFullyReadyForRequestedTracks(preStatus)) {
            return new HybridPackagingRequestResultDTO(
                    PackagingRequestOutcome.ALREADY_READY,
                    preStatus.latestJobId(),
                    preStatus.latestJobStatus(),
                    videoMediaAssetId,
                    currentVideoVersionNumber,
                    preStatus
            );
        }

        // STEP 4: Delegate durable HYBRID job creation to CreateMediaVideoPackagingJobUseCase (joins current TX cleanly)
        MediaVideoPackagingJob createdJob = createJobUseCase.execute(
                videoMediaAssetId,
                MediaVideoPackagingMode.HYBRID
        );
        PackagingRequestOutcome outcome = (createdJob.getStatus() == MediaVideoPackagingJobStatus.PENDING
                && createdJob.getAttemptCount() == 0)
                ? PackagingRequestOutcome.ENQUEUED
                : PackagingRequestOutcome.REUSED_ACTIVE_JOB;
        HybridPackagingStatusDTO postStatus = buildStatusSnapshot(videoAsset, currentVideoVersion, createdJob, safeTracks);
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
    public HybridPackagingStatusDTO getHybridPackagingStatus(
            UUID videoMediaAssetId,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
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
        return buildStatusSnapshot(videoAsset, currentVersion, latestHybridJobOpt.orElse(null), safeTracks);
    }

    private HybridPackagingStatusDTO buildStatusSnapshot(
            MediaAsset videoAsset,
            MediaAssetVersion currentVideoVersion,
            MediaVideoPackagingJob latestHybridJob,
            List<ExpectedAudioTrackDTO> expectedAudioTracks
    ) {
        int videoVerNum = currentVideoVersion.getVersionNumber();
        Optional<TrackPackageRecord> readyVideoOpt = trackPackagePort.findReadyPackage(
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
            Optional<TrackPackageRecord> audioPkgOpt = trackPackagePort.findReadyPackage(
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
                videoOnlyReady && anyCompatibleAudioReady
        );
    }

    private static boolean isFullyReadyForRequestedTracks(HybridPackagingStatusDTO status) {
        if (!status.videoOnlyReady()) {
            return false;
        }
        for (AudioTrackPackagingStatusDTO audio : status.audioTracks()) {
            if (!audio.ready() || !audio.compatibleWithReadyVideo()) {
                return false;
            }
        }
        return true;
    }
}
