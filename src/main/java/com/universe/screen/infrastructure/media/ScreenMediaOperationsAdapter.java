package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.exceptions.HybridHlsPackagingDisabledException;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingProgressDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalJobRequestResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsOperationsQueueContract;
import com.universe.media.contracts.interfaces.MediaHlsOperationsQueueContract.OperationsQueueJobDTO;
import com.universe.media.contracts.interfaces.MediaHlsOperationsQueueContract.OperationsQueuePageDTO;
import com.universe.media.contracts.interfaces.MediaHlsOperationsQueueContract.OperationsQueueSummaryDTO;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsConflictException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsDisabledException;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingProgressView;
import com.universe.screen.application.ports.ScreenHybridPackagingPort.PackagingTierProgressView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenMediaOperationsPort;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Component
public class ScreenMediaOperationsAdapter implements ScreenMediaOperationsPort {

    private final MediaHlsOperationsQueueContract queueContract;

    public ScreenMediaOperationsAdapter(MediaHlsOperationsQueueContract queueContract) {
        this.queueContract = Objects.requireNonNull(queueContract, "MediaHlsOperationsQueueContract cannot be null.");
    }

    @Override
    public MediaQueuePageView getOperationsQueuePage(
            String statusFilter,
            Collection<UUID> assetIdsOrNull,
            int page,
            int size
    ) {
        OperationsQueuePageDTO dto = queueContract.getOperationsQueuePage(statusFilter, assetIdsOrNull, page, size);
        OperationsQueueSummaryDTO s = dto.summary();
        WorkerAndQueueSummaryView summary = new WorkerAndQueueSummaryView(
                s.workerHealthState() != null ? s.workerHealthState().name() : "OFFLINE",
                s.workerId(),
                s.lastWorkerHeartbeatAt(),
                s.workerConcurrency(),
                s.waitingCount(),
                s.activeCount(),
                s.failedCount(),
                s.recentCompletedCount(),
                s.cancelledCount(),
                s.storageHealthState() != null ? s.storageHealthState().name() : "UNKNOWN",
                s.storageHealthReason()
        );
        List<MediaQueueJobView> items = dto.items().stream().map(this::mapJob).toList();
        return new MediaQueuePageView(summary, items, dto.page(), dto.size(), dto.totalElements(), dto.totalPages());
    }

    @Override
    public WorkspacePackagingWindowView getWorkspacePackagingWindow(
            String statusFilter,
            Collection<UUID> assetIdsOrNull,
            int limit
    ) {
        MediaHlsOperationsQueueContract.WorkspacePackagingWindowDTO dto =
                queueContract.getWorkspacePackagingWindow(statusFilter, assetIdsOrNull, limit);
        List<MediaQueueJobView> items = dto.items().stream().map(this::mapJob).toList();
        return new WorkspacePackagingWindowView(
                dto.waitingCount(),
                dto.activeCount(),
                dto.failedCount(),
                dto.recentCompletedCount(),
                dto.cancelledCount(),
                items,
                dto.totalElements()
        );
    }

    @Override
    public List<JobStatusSummaryView> summarizeJobStatusesByIds(Collection<UUID> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) {
            return List.of();
        }
        return queueContract.summarizeJobStatusesByIds(jobIds).stream()
                .map(s -> new JobStatusSummaryView(s.jobId(), s.status(), s.completedAt()))
                .toList();
    }

    @Override
    public List<MediaQueueJobView> findJobsByIds(Collection<UUID> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) {
            return List.of();
        }
        return queueContract.findJobsByIds(jobIds).stream().map(this::mapJob).toList();
    }

    @Override
    public java.util.Map<UUID, EpisodeMediaReadinessView> summarizeEpisodeMediaStates(Collection<UUID> videoAssetIds) {
        if (videoAssetIds == null || videoAssetIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<UUID, MediaHlsOperationsQueueContract.AssetMediaReadinessSummaryDTO> raw =
                queueContract.summarizeAssetMediaStates(videoAssetIds);
        java.util.Map<UUID, EpisodeMediaReadinessView> out = new java.util.LinkedHashMap<>();
        raw.forEach((id, dto) -> out.put(id, new EpisodeMediaReadinessView(
                dto.assetId(),
                dto.hlsReady(),
                dto.readyTiers(),
                dto.processingState(),
                dto.activeJobStatus(),
                dto.lastError()
        )));
        return out;
    }

    @Override
    public boolean cancelJobById(UUID jobId, String reason) {
        try {
            return queueContract.cancelJobById(jobId, reason);
        } catch (HybridHlsPackagingDisabledException ex) {
            throw new ScreenIncrementalHlsDisabledException(ex.getMessage(), ex);
        } catch (MediaPackagingModeConflictException ex) {
            throw new ScreenIncrementalHlsConflictException("ACTIVE_JOB_CONFLICT", ex.getMessage(), ex);
        }
    }

    @Override
    public IncrementalJobRequestOutcomeView retryFailedJobById(UUID jobId, String idempotencyKey) {
        try {
            IncrementalJobRequestResultDTO res = queueContract.retryFailedJobById(jobId, idempotencyKey);
            return new IncrementalJobRequestOutcomeView(
                    res.outcome() != null ? res.outcome().name() : "ENQUEUED",
                    res.jobId(),
                    res.jobIntent(),
                    res.jobStatus(),
                    res.videoAssetId(),
                    res.sourceVersionNumber(),
                    res.targetRenditions() != null ? res.targetRenditions() : List.of(),
                    res.encodeOnlyTiers() != null ? res.encodeOnlyTiers() : List.of(),
                    res.reuseTiers() != null ? res.reuseTiers() : List.of(),
                    res.detail()
            );
        } catch (HybridHlsPackagingDisabledException ex) {
            throw new ScreenIncrementalHlsDisabledException(ex.getMessage(), ex);
        } catch (MediaPackagingModeConflictException ex) {
            throw new ScreenIncrementalHlsConflictException("ACTIVE_JOB_CONFLICT", ex.getMessage(), ex);
        }
    }

    private MediaQueueJobView mapJob(OperationsQueueJobDTO j) {
        return new MediaQueueJobView(
                j.jobId(),
                j.assetId(),
                j.sourceVersionId(),
                j.sourceVersionNumber(),
                j.sourceFilename(),
                j.jobIntent(),
                j.status(),
                j.requestedRenditions() != null ? j.requestedRenditions() : List.of(),
                j.encodingProfile(),
                j.attemptCount(),
                j.maxAttempts(),
                j.cancellable(),
                j.retryEligible(),
                j.checkpointRetained(),
                mapProgress(j.progress()),
                j.lastError(),
                j.createdAt(),
                j.updatedAt(),
                j.heartbeatAt(),
                j.attemptStartedAt(),
                j.nextAttemptAt(),
                j.completedAt()
        );
    }

    private static PackagingProgressView mapProgress(PackagingProgressDTO p) {
        if (p == null) {
            return null;
        }
        List<PackagingTierProgressView> tiers = p.tiers() != null
                ? p.tiers().stream()
                .map(t -> new PackagingTierProgressView(
                        t.id(), t.completedSegments(), t.uploadedSegments(), t.state()
                ))
                .toList()
                : List.of();
        return new PackagingProgressView(
                p.phase(),
                p.overallPercent(),
                p.encodePercent(),
                p.encodedSeconds(),
                p.totalDurationSeconds(),
                p.encodeSpeed(),
                p.encodeFps(),
                p.etaSeconds(),
                p.requestedRenditions() != null ? p.requestedRenditions() : List.of(),
                tiers,
                p.uploadedFiles(),
                p.uploadedBytes(),
                p.spoolPendingFiles(),
                p.spoolPendingBytes(),
                p.inFlightUploads(),
                p.sourceFenced(),
                p.updatedAtEpochMs(),
                p.encodeProgressUpdatedAtEpochMs(),
                p.detailStage(),
                p.checkpointRetained(),
                p.failedPhase()
        );
    }
}
