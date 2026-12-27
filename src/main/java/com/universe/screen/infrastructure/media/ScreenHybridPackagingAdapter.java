package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.exceptions.HybridHlsPackagingDisabledException;
import com.universe.media.contracts.exceptions.InvalidHlsRenditionSelectionException;
import com.universe.media.contracts.exceptions.MediaCandidatePackagingFencedException;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.ExpectedAudioTrackDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.HybridPackagingRequestResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.HybridPackagingStatusDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingProgressDTO;
import com.universe.screen.application.exceptions.ScreenHybridPackagingConflictException;
import com.universe.screen.application.exceptions.ScreenHybridPackagingDisabledException;
import com.universe.screen.application.exceptions.ScreenInvalidHlsRenditionSelectionException;
import com.universe.screen.application.ports.ScreenHybridPackagingPort;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Component
public class ScreenHybridPackagingAdapter implements ScreenHybridPackagingPort {

    private final MediaHlsHybridPackagingContract packagingContract;

    public ScreenHybridPackagingAdapter(MediaHlsHybridPackagingContract packagingContract) {
        this.packagingContract = Objects.requireNonNull(
                packagingContract, "MediaHlsHybridPackagingContract cannot be null."
        );
    }

    @Override
    public HybridPackagingRequestOutcomeView requestHybridPackaging(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks
    ) {
        return requestHybridPackaging(videoMediaAssetId, expectedAudioTracks, null);
    }

    @Override
    public HybridPackagingRequestOutcomeView requestHybridPackaging(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks,
            List<String> requestedVideoRenditions
    ) {
        return requestHybridPackaging(videoMediaAssetId, expectedAudioTracks, requestedVideoRenditions, null);
    }

    @Override
    public HybridPackagingRequestOutcomeView requestHybridPackaging(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        HybridPackagingRequestResultDTO res;
        boolean hasExplicitProfile = requestedEncodingProfileOrNull != null && !requestedEncodingProfileOrNull.isBlank();
        try {
            if (hasExplicitProfile) {
                res = packagingContract.requestHybridPackaging(
                        videoMediaAssetId,
                        mapExpectations(expectedAudioTracks),
                        requestedVideoRenditions,
                        requestedEncodingProfileOrNull.trim()
                );
            } else {
                res = requestedVideoRenditions != null
                        ? packagingContract.requestHybridPackaging(
                                videoMediaAssetId,
                                mapExpectations(expectedAudioTracks),
                                requestedVideoRenditions
                        )
                        : packagingContract.requestHybridPackaging(
                                videoMediaAssetId,
                                mapExpectations(expectedAudioTracks)
                        );
            }
        } catch (HybridHlsPackagingDisabledException ex) {
            throw new ScreenHybridPackagingDisabledException(ex.getMessage(), ex);
        } catch (InvalidHlsRenditionSelectionException ex) {
            throw new ScreenInvalidHlsRenditionSelectionException(
                    ex.getMessage(), ex.getRequestedRenditions(), ex.getSupportedRenditions(), ex
            );
        } catch (MediaCandidatePackagingFencedException ex) {
            throw new ScreenHybridPackagingConflictException(ex.getMessage(), ex, true);
        } catch (MediaPackagingModeConflictException ex) {
            throw new ScreenHybridPackagingConflictException(ex.getMessage(), ex);
        }
        return new HybridPackagingRequestOutcomeView(
                res.outcome().name(),
                res.jobId(),
                res.jobStatus(),
                res.videoMediaAssetId(),
                res.videoSourceVersionNumber(),
                mapStatus(res.status())
        );
    }

    @Override
    public HybridPackagingRequestOutcomeView requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks
    ) {
        return requestHybridPackagingWithJobId(preallocatedJobId, videoMediaAssetId, expectedAudioTracks, null);
    }

    @Override
    public HybridPackagingRequestOutcomeView requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks,
            List<String> requestedVideoRenditions
    ) {
        return requestHybridPackagingWithJobId(
                preallocatedJobId, videoMediaAssetId, expectedAudioTracks, requestedVideoRenditions, null
        );
    }

    @Override
    public HybridPackagingRequestOutcomeView requestHybridPackagingWithJobId(
            UUID preallocatedJobId,
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks,
            List<String> requestedVideoRenditions,
            String requestedEncodingProfileOrNull
    ) {
        HybridPackagingRequestResultDTO res;
        boolean hasExplicitProfile = requestedEncodingProfileOrNull != null && !requestedEncodingProfileOrNull.isBlank();
        try {
            if (hasExplicitProfile) {
                res = packagingContract.requestHybridPackagingWithJobId(
                        preallocatedJobId,
                        videoMediaAssetId,
                        mapExpectations(expectedAudioTracks),
                        requestedVideoRenditions,
                        requestedEncodingProfileOrNull.trim()
                );
            } else {
                res = requestedVideoRenditions != null
                        ? packagingContract.requestHybridPackagingWithJobId(
                                preallocatedJobId,
                                videoMediaAssetId,
                                mapExpectations(expectedAudioTracks),
                                requestedVideoRenditions
                        )
                        : packagingContract.requestHybridPackagingWithJobId(
                                preallocatedJobId,
                                videoMediaAssetId,
                                mapExpectations(expectedAudioTracks)
                        );
            }
        } catch (HybridHlsPackagingDisabledException ex) {
            throw new ScreenHybridPackagingDisabledException(ex.getMessage(), ex);
        } catch (InvalidHlsRenditionSelectionException ex) {
            throw new ScreenInvalidHlsRenditionSelectionException(
                    ex.getMessage(), ex.getRequestedRenditions(), ex.getSupportedRenditions(), ex
            );
        } catch (MediaCandidatePackagingFencedException ex) {
            throw new ScreenHybridPackagingConflictException(ex.getMessage(), ex, true);
        } catch (MediaPackagingModeConflictException ex) {
            throw new ScreenHybridPackagingConflictException(ex.getMessage(), ex);
        }
        return new HybridPackagingRequestOutcomeView(
                res.outcome().name(),
                res.jobId(),
                res.jobStatus(),
                res.videoMediaAssetId(),
                res.videoSourceVersionNumber(),
                mapStatus(res.status())
        );
    }

    @Override
    public java.util.Optional<PackagingJobView> findPackagingJobById(UUID jobId) {
        return packagingContract.findPackagingJobById(jobId)
                .map(j -> new PackagingJobView(
                        j.jobId(),
                        j.videoMediaAssetId(),
                        j.sourceVersionNumber(),
                        j.packagingMode(),
                        j.status(),
                        j.attemptCount(),
                        j.maxAttempts(),
                        j.lastError(),
                        j.createdAt(),
                        j.updatedAt(),
                        j.completedAt(),
                        j.requestedVideoRenditions(),
                        j.heartbeatAt(),
                        j.leaseExpiresAt(),
                        mapProgress(j.progress())
                ));
    }

    @Override
    public void cancelPackagingForAsset(UUID videoMediaAssetId, String reason) {
        packagingContract.cancelPackagingForAsset(videoMediaAssetId, reason);
    }

    @Override
    public HybridPackagingStatusView getHybridPackagingStatus(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks
    ) {
        HybridPackagingStatusDTO dto = packagingContract.getHybridPackagingStatus(
                videoMediaAssetId,
                mapExpectations(expectedAudioTracks)
        );
        return mapStatus(dto);
    }

    @Override
    public HybridPackagingStatusView getHybridPackagingStatusForShare(
            UUID videoMediaAssetId,
            List<AudioTrackPackagingExpectation> expectedAudioTracks
    ) {
        HybridPackagingStatusDTO dto = packagingContract.getHybridPackagingStatusForShare(
                videoMediaAssetId,
                mapExpectations(expectedAudioTracks)
        );
        return mapStatus(dto);
    }

    private static List<ExpectedAudioTrackDTO> mapExpectations(List<AudioTrackPackagingExpectation> tracks) {
        if (tracks == null || tracks.isEmpty()) {
            return List.of();
        }
        return tracks.stream()
                .filter(Objects::nonNull)
                .map(t -> new ExpectedAudioTrackDTO(t.audioMediaAssetId(), t.accessMode().name()))
                .toList();
    }

    private static HybridPackagingStatusView mapStatus(HybridPackagingStatusDTO dto) {
        List<AudioTrackPackagingStatusView> tracks = dto.audioTracks().stream()
                .map(a -> new AudioTrackPackagingStatusView(
                        a.audioMediaAssetId(),
                        a.accessMode(),
                        a.expectedDestination(),
                        a.currentAudioVersionNumber(),
                        a.ready(),
                        a.compatibleWithReadyVideo(),
                        a.readyPackageId()
                ))
                .toList();
        return new HybridPackagingStatusView(
                dto.videoMediaAssetId(),
                dto.currentVideoVersionNumber(),
                dto.videoOnlyReady(),
                dto.readyVideoPackageId(),
                dto.latestJobId(),
                dto.latestJobStatus(),
                dto.latestJobAttemptCount(),
                dto.latestJobMaxAttempts(),
                dto.latestJobLastError(),
                dto.latestJobUpdatedAt(),
                tracks,
                dto.hybridPlaybackArtifactsReady(),
                false,
                null,
                false,
                false,
                dto.latestJobRequestedRenditions(),
                dto.readyVideoRenditions() != null ? dto.readyVideoRenditions() : List.of(),
                dto.readyVideoBasePrefix(),
                dto.latestJobHeartbeatAt(),
                dto.latestJobLeaseExpiresAt(),
                mapProgress(dto.latestJobProgress())
        );
    }

    private static PackagingProgressView mapProgress(PackagingProgressDTO dto) {
        if (dto == null) {
            return null;
        }
        List<PackagingTierProgressView> tiers = dto.tiers() != null
                ? dto.tiers().stream()
                        .map(t -> new PackagingTierProgressView(
                                t.id(),
                                t.completedSegments(),
                                t.uploadedSegments(),
                                t.state()
                        ))
                        .toList()
                : List.of();
        return new PackagingProgressView(
                dto.phase(),
                dto.overallPercent(),
                dto.encodePercent(),
                dto.encodedSeconds(),
                dto.totalDurationSeconds(),
                dto.encodeSpeed(),
                dto.encodeFps(),
                dto.etaSeconds(),
                dto.requestedRenditions() != null ? dto.requestedRenditions() : List.of(),
                tiers,
                dto.uploadedFiles(),
                dto.uploadedBytes(),
                dto.spoolPendingFiles(),
                dto.spoolPendingBytes(),
                dto.inFlightUploads(),
                dto.sourceFenced(),
                dto.updatedAtEpochMs(),
                dto.encodeProgressUpdatedAtEpochMs(),
                dto.detailStage(),
                dto.checkpointRetained(),
                dto.failedPhase()
        );
    }
}
