package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort.OperationsJobPage;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort.PackagingJobStatusCounts;
import com.universe.media.application.ports.MediaWorkerNodeRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackageBatchReadPort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.domain.MediaWorkerNode;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingProgressDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridPackagingContract.PackagingTierProgressDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.AddMissingRenditionsRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.ExplicitDeliveryRecoveryRequest;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalJobRequestResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRenditionStatusDTO;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.IncrementalRequestOutcome;
import com.universe.media.contracts.interfaces.MediaHlsIncrementalRenditionContract.InitialImmutablePublicationRequest;
import com.universe.media.contracts.interfaces.MediaHlsOperationsQueueContract;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.HlsRequestedRenditions;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Media-owned implementation of {@link MediaHlsOperationsQueueContract} backed exclusively by the
 * existing persistent {@code media_video_packaging_jobs} queue (Phase D).
 *
 * <p>Performance &amp; Truthfulness Guarantees:
 * <ul>
 *   <li>Bounded pagination (1..50 items per page); never loads full job history into memory.</li>
 *   <li>Single GROUP BY summary query + single paginated job query + single batched filename query (ZERO N+1).</li>
 *   <li>Zero filesystem scratch scans and zero remote R2 calls per request.</li>
 *   <li>Worker status reflects actual {@link HlsPackagingWorkerScheduler} heartbeat/tick evidence or recent
 *       active lease heartbeats, never fabricated from Web process uptime.</li>
 * </ul>
 */
@Service
public class MediaHlsOperationsQueueContractService implements MediaHlsOperationsQueueContract {

    private static final Duration RECENT_COMPLETED_WINDOW = Duration.ofHours(24);
    private static final Duration EXTERNAL_WORKER_STALE_THRESHOLD = Duration.ofMinutes(2);

    private final MediaVideoPackagingJobRepositoryPort packagingJobRepository;
    private final MediaAssetVersionRepositoryPort assetVersionRepository;
    private final MediaHlsIncrementalRenditionContract incrementalContract;
    private final ClockPort clockPort;
    private final HlsPackagingWorkerScheduler workerSchedulerOrNull;
    private final HlsStorageHealthGate storageHealthGateOrNull;
    private final MediaWorkerNodeRepositoryPort workerNodeRepositoryOrNull;
    private final MediaHlsTrackPackageBatchReadPort trackPackageBatchReadPortOrNull;

    @Autowired
    public MediaHlsOperationsQueueContractService(
            MediaVideoPackagingJobRepositoryPort packagingJobRepository,
            MediaAssetVersionRepositoryPort assetVersionRepository,
            MediaHlsIncrementalRenditionContract incrementalContract,
            ClockPort clockPort,
            ObjectProvider<HlsPackagingWorkerScheduler> workerSchedulerProvider,
            ObjectProvider<HlsStorageHealthGate> storageHealthGateProvider,
            ObjectProvider<MediaWorkerNodeRepositoryPort> workerNodeRepositoryProvider,
            ObjectProvider<MediaHlsTrackPackageBatchReadPort> trackPackageBatchReadPortProvider
    ) {
        this(
                packagingJobRepository,
                assetVersionRepository,
                incrementalContract,
                clockPort,
                workerSchedulerProvider != null ? workerSchedulerProvider.getIfAvailable() : null,
                storageHealthGateProvider != null ? storageHealthGateProvider.getIfAvailable() : null,
                workerNodeRepositoryProvider != null ? workerNodeRepositoryProvider.getIfAvailable() : null,
                trackPackageBatchReadPortProvider != null ? trackPackageBatchReadPortProvider.getIfAvailable() : null
        );
    }

    public MediaHlsOperationsQueueContractService(
            MediaVideoPackagingJobRepositoryPort packagingJobRepository,
            MediaAssetVersionRepositoryPort assetVersionRepository,
            MediaHlsIncrementalRenditionContract incrementalContract,
            ClockPort clockPort,
            HlsPackagingWorkerScheduler workerSchedulerOrNull,
            HlsStorageHealthGate storageHealthGateOrNull
    ) {
        this(
                packagingJobRepository,
                assetVersionRepository,
                incrementalContract,
                clockPort,
                workerSchedulerOrNull,
                storageHealthGateOrNull,
                null,
                null
        );
    }

    public MediaHlsOperationsQueueContractService(
            MediaVideoPackagingJobRepositoryPort packagingJobRepository,
            MediaAssetVersionRepositoryPort assetVersionRepository,
            MediaHlsIncrementalRenditionContract incrementalContract,
            ClockPort clockPort,
            HlsPackagingWorkerScheduler workerSchedulerOrNull,
            HlsStorageHealthGate storageHealthGateOrNull,
            MediaWorkerNodeRepositoryPort workerNodeRepositoryOrNull
    ) {
        this(
                packagingJobRepository,
                assetVersionRepository,
                incrementalContract,
                clockPort,
                workerSchedulerOrNull,
                storageHealthGateOrNull,
                workerNodeRepositoryOrNull,
                null
        );
    }

    public MediaHlsOperationsQueueContractService(
            MediaVideoPackagingJobRepositoryPort packagingJobRepository,
            MediaAssetVersionRepositoryPort assetVersionRepository,
            MediaHlsIncrementalRenditionContract incrementalContract,
            ClockPort clockPort,
            HlsPackagingWorkerScheduler workerSchedulerOrNull,
            HlsStorageHealthGate storageHealthGateOrNull,
            MediaWorkerNodeRepositoryPort workerNodeRepositoryOrNull,
            MediaHlsTrackPackageBatchReadPort trackPackageBatchReadPortOrNull
    ) {
        this.packagingJobRepository = Objects.requireNonNull(packagingJobRepository, "packagingJobRepository cannot be null.");
        this.assetVersionRepository = Objects.requireNonNull(assetVersionRepository, "assetVersionRepository cannot be null.");
        this.incrementalContract = Objects.requireNonNull(incrementalContract, "incrementalContract cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        this.workerSchedulerOrNull = workerSchedulerOrNull;
        this.storageHealthGateOrNull = storageHealthGateOrNull;
        this.workerNodeRepositoryOrNull = workerNodeRepositoryOrNull;
        this.trackPackageBatchReadPortOrNull = trackPackageBatchReadPortOrNull;
    }

    @Override
    public OperationsQueuePageDTO getOperationsQueuePage(
            String statusFilter,
            Collection<UUID> assetIdsOrNull,
            int page,
            int size
    ) {
        Instant now = clockPort.now();
        int safePage = Math.max(0, page);
        int safeSize = Math.max(1, Math.min(50, size));

        PackagingJobStatusCounts counts = packagingJobRepository.summarizeStatusCounts(
                MediaVideoPackagingMode.HYBRID,
                now.minus(RECENT_COMPLETED_WINDOW)
        );
        OperationsQueueSummaryDTO summary = buildSummary(counts, now);

        Set<MediaVideoPackagingJobStatus> filterStatuses = resolveStatusFilter(statusFilter);
        OperationsJobPage rawPage = packagingJobRepository.findOperationsPage(
                MediaVideoPackagingMode.HYBRID,
                filterStatuses,
                assetIdsOrNull,
                safePage,
                safeSize
        );

        List<UUID> versionIds = rawPage.items().stream()
                .map(MediaVideoPackagingJob::getSourceVersionId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<UUID, String> filenamesByVersionId = assetVersionRepository.findOriginalFilenamesByIds(versionIds);

        List<OperationsQueueJobDTO> items = rawPage.items().stream()
                .map(job -> toJobDto(job, filenamesByVersionId.get(job.getSourceVersionId())))
                .toList();

        return new OperationsQueuePageDTO(
                summary,
                items,
                rawPage.page(),
                rawPage.size(),
                rawPage.totalElements(),
                rawPage.totalPages()
        );
    }

    @Override
    public WorkspacePackagingWindowDTO getWorkspacePackagingWindow(
            String statusFilter,
            Collection<UUID> assetIdsOrNull,
            int limit
    ) {
        Instant now = clockPort.now();
        int safeLimit = Math.max(1, Math.min(200, limit));
        PackagingJobStatusCounts counts = packagingJobRepository.summarizeStatusCounts(
                MediaVideoPackagingMode.HYBRID,
                now.minus(RECENT_COMPLETED_WINDOW)
        );
        Set<MediaVideoPackagingJobStatus> filterStatuses = resolveStatusFilter(statusFilter);
        OperationsJobPage rawWindow = packagingJobRepository.findWorkspaceOperationsWindow(
                MediaVideoPackagingMode.HYBRID,
                filterStatuses,
                assetIdsOrNull,
                safeLimit
        );
        List<UUID> versionIds = rawWindow.items().stream()
                .map(MediaVideoPackagingJob::getSourceVersionId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<UUID, String> filenamesByVersionId = assetVersionRepository.findOriginalFilenamesByIds(versionIds);
        List<OperationsQueueJobDTO> items = rawWindow.items().stream()
                .map(job -> toJobDto(job, filenamesByVersionId.get(job.getSourceVersionId())))
                .toList();
        return new WorkspacePackagingWindowDTO(
                counts.waitingCount(),
                counts.activeCount(),
                counts.failedCount(),
                counts.recentCompletedCount(),
                counts.cancelledCount(),
                items,
                rawWindow.totalElements()
        );
    }

    @Override
    public List<JobStatusSummaryDTO> summarizeJobStatusesByIds(Collection<UUID> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) {
            return List.of();
        }
        return packagingJobRepository.findJobStatusSummariesByIds(jobIds).stream()
                .map(s -> new JobStatusSummaryDTO(s.jobId(), s.status() != null ? s.status().name() : null, s.completedAt()))
                .toList();
    }

    @Override
    public List<OperationsQueueJobDTO> findJobsByIds(Collection<UUID> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) {
            return List.of();
        }
        List<MediaVideoPackagingJob> jobs = packagingJobRepository.findAllByIdIn(jobIds);
        if (jobs.isEmpty()) {
            return List.of();
        }
        List<UUID> versionIds = jobs.stream()
                .map(MediaVideoPackagingJob::getSourceVersionId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        Map<UUID, String> filenamesByVersionId = assetVersionRepository.findOriginalFilenamesByIds(versionIds);
        return jobs.stream()
                .map(job -> toJobDto(job, filenamesByVersionId.get(job.getSourceVersionId())))
                .toList();
    }

    @Override
    public boolean cancelJobById(UUID jobId, String reason) {
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        MediaVideoPackagingJob job = packagingJobRepository.findById(jobId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tác vụ xử lý media: " + jobId));
        return incrementalContract.cancelActiveIncrementalJob(job.getAssetId(), jobId, reason);
    }

    @Override
    public IncrementalJobRequestResultDTO retryFailedJobById(UUID jobId, String idempotencyKey) {
        Objects.requireNonNull(jobId, "jobId cannot be null.");
        MediaVideoPackagingJob job = packagingJobRepository.findById(jobId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy tác vụ xử lý media: " + jobId));
        if (job.getStatus() != MediaVideoPackagingJobStatus.FAILED) {
            throw new IllegalStateException("Chỉ có thể thử lại tác vụ ở trạng thái Thất bại (FAILED).");
        }
        String effectiveKey = (idempotencyKey != null && !idempotencyKey.isBlank())
                ? idempotencyKey.trim()
                : ("ops-retry-" + jobId + "-" + clockPort.now().toEpochMilli());

        List<String> requestedTiers = parseRequestedTiers(job.getRequestedRenditions());
        if (requestedTiers.isEmpty()) {
            requestedTiers = List.of("2160p", "1080p");
        }
        String profileId = job.getEncodingProfile() != null
                ? job.getEncodingProfile().id()
                : HlsEncodingProfile.EFFICIENT_H264_V1.id();

        IncrementalRenditionStatusDTO status = incrementalContract.getIncrementalRenditionStatus(job.getAssetId(), false);

        // Authoritative source-identity fencing: NEVER silently reinterpret a stale failed job from an older
        // source version as permission to repackage or overwrite a newer healthy source.
        UUID currentSourceVersionId = status.sourceVersionId();
        Integer currentSourceVersionNumber = status.sourceVersionNumber();
        if (currentSourceVersionId == null
                || job.getSourceVersionId() == null
                || !currentSourceVersionId.equals(job.getSourceVersionId())
                || (currentSourceVersionNumber != null && currentSourceVersionNumber != job.getSourceVersionNumber())) {
            throw new MediaPackagingModeConflictException(
                    job.getAssetId(),
                    job.getSourceVersionId(),
                    HlsPackagingJobIntent.effectiveOrDefault(job.getJobIntent()).name(),
                    "CURRENT_SOURCE_VERSION_MISMATCH",
                    job.getId(),
                    "Tác vụ thất bại này thuộc phiên bản nguồn video cũ (v" + job.getSourceVersionNumber()
                            + ") và không còn khớp với phiên bản nguồn hiện tại — không thể thử lại để tránh ghi đè nguồn mới."
            );
        }

        int authoritativeSourceVersionNumber = currentSourceVersionNumber != null
                ? currentSourceVersionNumber
                : job.getSourceVersionNumber();
        HlsPackagingJobIntent intent = HlsPackagingJobIntent.effectiveOrDefault(job.getJobIntent());

        if (status.activeVideoPackageId() != null) {
            List<String> current = status.currentAvailableTiers() != null ? status.currentAvailableTiers() : List.of();
            List<String> missingRequested = requestedTiers.stream()
                    .filter(t -> !current.contains(t))
                    .toList();

            if (intent == HlsPackagingJobIntent.INCREMENTAL_ADD_RENDITIONS) {
                if (missingRequested.isEmpty()) {
                    return new IncrementalJobRequestResultDTO(
                            IncrementalRequestOutcome.ALREADY_SATISFIED,
                            null,
                            intent.name(),
                            null,
                            job.getAssetId(),
                            authoritativeSourceVersionNumber,
                            requestedTiers,
                            List.of(),
                            requestedTiers,
                            "Tất cả mức chất lượng yêu cầu đã sẵn sàng trên gói HLS hiện tại — không cần xử lý lại."
                    );
                }
                return incrementalContract.requestAddMissingRenditions(new AddMissingRenditionsRequest(
                        job.getAssetId(),
                        status.activeVideoPackageId(),
                        status.activeVideoPackageVersion(),
                        missingRequested,
                        effectiveKey
                ));
            }

            if (intent == HlsPackagingJobIntent.INITIAL_OR_FULL) {
                if (missingRequested.isEmpty()) {
                    return new IncrementalJobRequestResultDTO(
                            IncrementalRequestOutcome.ALREADY_SATISFIED,
                            null,
                            intent.name(),
                            null,
                            job.getAssetId(),
                            authoritativeSourceVersionNumber,
                            requestedTiers,
                            List.of(),
                            requestedTiers,
                            "Gói HLS hiện tại đã có đầy đủ các mức chất lượng yêu cầu — giữ nguyên bản phát hiện tại."
                    );
                }
                if (HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS.name().equals(status.activeStorageLayout())) {
                    return incrementalContract.requestAddMissingRenditions(new AddMissingRenditionsRequest(
                            job.getAssetId(),
                            status.activeVideoPackageId(),
                            status.activeVideoPackageVersion(),
                            missingRequested,
                            effectiveKey
                    ));
                }
                throw new MediaPackagingModeConflictException(
                        job.getAssetId(),
                        job.getSourceVersionId(),
                        intent.name(),
                        status.activeStorageLayout() != null ? status.activeStorageLayout() : "ACTIVE_PACKAGE",
                        job.getId(),
                        "Tập phim đã có gói HLS đang hoạt động; vui lòng mở chi tiết tập để xác nhận đóng gói lại thay vì thử lại tác vụ cũ."
                );
            }

            // Only an explicitly requested EXPLICIT_DELIVERY_RECOVERY job matching the authoritative
            // current source version may retry explicit delivery recovery.
            return incrementalContract.requestExplicitDeliveryRecovery(new ExplicitDeliveryRecoveryRequest(
                    job.getAssetId(),
                    job.getSourceVersionId(),
                    requestedTiers,
                    profileId,
                    effectiveKey
            ));
        }

        return incrementalContract.requestInitialImmutablePublication(new InitialImmutablePublicationRequest(
                job.getAssetId(),
                requestedTiers,
                profileId,
                effectiveKey
        ));
    }

    private OperationsQueueSummaryDTO buildSummary(PackagingJobStatusCounts counts, Instant now) {
        WorkerHealthState workerState;
        String workerId = null;
        Instant lastHeartbeatAt = null;
        int concurrency = 1;
        StorageHealthState storageState = StorageHealthState.UNKNOWN;
        String storageReason = null;

        // First consult durable media_worker_nodes heartbeat (truthful across both remote idle and active encodes)
        MediaWorkerNode latestNode = null;
        if (workerNodeRepositoryOrNull != null) {
            List<MediaWorkerNode> nodes = workerNodeRepositoryOrNull.findAllOrderedByHeartbeatDesc();
            if (!nodes.isEmpty()) {
                latestNode = nodes.get(0);
            }
        }

        if (workerSchedulerOrNull != null) {
            workerId = workerSchedulerOrNull.workerId();
            Instant tickAt = workerSchedulerOrNull.lastTickCompletedAt().orElse(null);
            Instant nodeAt = (latestNode != null && Objects.equals(latestNode.workerId(), workerId))
                    ? latestNode.lastHeartbeatAt()
                    : null;
            // During a multi-hour encode (isInTick()==true), lastTickCompletedAt freezes; prefer live lease or 30s node heartbeat!
            if (workerSchedulerOrNull.isInTick()) {
                Instant activeLeaseAt = packagingJobRepository.findLatestActiveLeaseHeartbeatAt(MediaVideoPackagingMode.HYBRID).orElse(null);
                lastHeartbeatAt = maxInstant(maxInstant(nodeAt, activeLeaseAt), tickAt);
            } else {
                lastHeartbeatAt = maxInstant(nodeAt, tickAt);
            }

            if (workerSchedulerOrNull.isHaltedUnhealthy()) {
                workerState = WorkerHealthState.HALTED;
            } else if (!workerSchedulerOrNull.isRunning()) {
                workerState = WorkerHealthState.OFFLINE;
            } else if (workerSchedulerOrNull.isInTick()) {
                workerState = WorkerHealthState.ONLINE;
                if (lastHeartbeatAt == null) {
                    lastHeartbeatAt = now;
                }
            } else if (lastHeartbeatAt != null) {
                Duration staleThreshold = workerSchedulerOrNull.maxIdleBackoffInterval()
                        .multipliedBy(2)
                        .plusSeconds(30);
                workerState = Duration.between(lastHeartbeatAt, now).compareTo(staleThreshold) <= 0
                        ? WorkerHealthState.ONLINE
                        : WorkerHealthState.STALE;
            } else {
                workerState = WorkerHealthState.STALE;
            }
        } else if (latestNode != null) {
            workerId = latestNode.workerId();
            lastHeartbeatAt = latestNode.lastHeartbeatAt();
            concurrency = Math.max(1, latestNode.maxPackagingConcurrency());
            Duration age = Duration.between(lastHeartbeatAt, now);
            if (age.compareTo(Duration.ofSeconds(180)) > 0) {
                workerState = WorkerHealthState.OFFLINE;
            } else if (age.compareTo(Duration.ofSeconds(90)) > 0) {
                workerState = WorkerHealthState.STALE;
            } else {
                workerState = WorkerHealthState.ONLINE;
            }
            if ("DEGRADED_OPEN".equals(latestNode.r2HealthState())) {
                storageState = StorageHealthState.DEGRADED_OPEN;
                storageReason = latestNode.r2HealthReason();
            } else if ("HEALTHY".equals(latestNode.r2HealthState())) {
                storageState = StorageHealthState.HEALTHY;
            }
        } else {
            // Legacy fallback when no media_worker_nodes row has been registered yet
            Optional<Instant> dbHeartbeat = packagingJobRepository.findLatestActiveLeaseHeartbeatAt(MediaVideoPackagingMode.HYBRID);
            if (dbHeartbeat.isPresent()) {
                lastHeartbeatAt = dbHeartbeat.get();
                workerState = Duration.between(lastHeartbeatAt, now).compareTo(EXTERNAL_WORKER_STALE_THRESHOLD) <= 0
                        ? WorkerHealthState.ONLINE
                        : WorkerHealthState.STALE;
            } else {
                workerState = WorkerHealthState.OFFLINE;
            }
        }

        if (storageHealthGateOrNull != null) {
            HlsStorageHealthGate.StorageHealthSnapshot gateSnap = storageHealthGateOrNull.snapshot();
            if (gateSnap.open()) {
                storageState = StorageHealthState.DEGRADED_OPEN;
                storageReason = gateSnap.reason();
            } else {
                storageState = StorageHealthState.HEALTHY;
            }
        }

        return new OperationsQueueSummaryDTO(
                workerState,
                workerId,
                lastHeartbeatAt,
                concurrency,
                counts.waitingCount(),
                counts.activeCount(),
                counts.failedCount(),
                counts.recentCompletedCount(),
                counts.cancelledCount(),
                storageState,
                storageReason
        );
    }

    private static Instant maxInstant(Instant a, Instant b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isAfter(b) ? a : b;
    }

    private static Set<MediaVideoPackagingJobStatus> resolveStatusFilter(String rawFilter) {
        if (rawFilter == null || rawFilter.isBlank()) {
            return null;
        }
        return switch (rawFilter.trim().toUpperCase(Locale.ROOT)) {
            case "ACTIVE", "LEASED", "RUNNING" -> Set.of(MediaVideoPackagingJobStatus.LEASED);
            case "WAITING", "PENDING", "QUEUED" -> Set.of(MediaVideoPackagingJobStatus.PENDING);
            case "IN_FLIGHT" -> Set.of(MediaVideoPackagingJobStatus.LEASED, MediaVideoPackagingJobStatus.PENDING);
            case "FAILED" -> Set.of(MediaVideoPackagingJobStatus.FAILED);
            case "COMPLETED", "SUCCEEDED" -> Set.of(MediaVideoPackagingJobStatus.SUCCEEDED);
            case "CANCELLED" -> Set.of(MediaVideoPackagingJobStatus.CANCELLED);
            default -> null;
        };
    }

    private static OperationsQueueJobDTO toJobDto(MediaVideoPackagingJob job, String sourceFilename) {
        HlsPackagingProgressSnapshot snap = HlsPackagingProgressSnapshot.fromJsonOrNull(job.getProgressJson());
        PackagingProgressDTO progressDto = toProgressDto(job, snap);
        boolean checkpointRetained = job.getStatus() == MediaVideoPackagingJobStatus.FAILED
                && snap != null
                && Boolean.TRUE.equals(snap.checkpointRetained());
        boolean cancellable = job.getStatus() == MediaVideoPackagingJobStatus.PENDING
                || job.getStatus() == MediaVideoPackagingJobStatus.LEASED;
        boolean retryEligible = job.getStatus() == MediaVideoPackagingJobStatus.FAILED;
        return new OperationsQueueJobDTO(
                job.getId(),
                job.getAssetId(),
                job.getSourceVersionId(),
                job.getSourceVersionNumber(),
                sourceFilename,
                job.getJobIntent() != null ? job.getJobIntent().name() : HlsPackagingJobIntent.INITIAL_OR_FULL.name(),
                job.getStatus().name(),
                parseRequestedTiers(job.getRequestedRenditions()),
                job.getEncodingProfile() != null ? job.getEncodingProfile().id() : null,
                job.getAttemptCount(),
                job.getMaxAttempts(),
                cancellable,
                retryEligible,
                checkpointRetained,
                progressDto,
                job.getLastError(),
                job.getCreatedAt(),
                job.getUpdatedAt(),
                job.getHeartbeatAt(),
                job.getAttemptStartedAt(),
                job.getNextAttemptAt(),
                job.getCompletedAt()
        );
    }

    private static PackagingProgressDTO toProgressDto(MediaVideoPackagingJob job, HlsPackagingProgressSnapshot snap) {
        if (snap == null) {
            return new PackagingProgressDTO(
                    job.getProgressPhase() != null ? job.getProgressPhase().name() : null,
                    job.getProgressPercent(),
                    null, null, null, null, null, null,
                    parseRequestedTiers(job.getRequestedRenditions()),
                    List.of(),
                    0, 0L, 0, 0L, 0, false,
                    job.getUpdatedAt() != null ? job.getUpdatedAt().toEpochMilli() : null,
                    null, null, false, null
            );
        }
        List<PackagingTierProgressDTO> tiers = snap.tiers() != null
                ? snap.tiers().stream()
                .map(t -> new PackagingTierProgressDTO(
                        t.id(), t.completedSegments(), t.uploadedSegments(), t.state()
                ))
                .toList()
                : List.of();
        return new PackagingProgressDTO(
                snap.phase() != null ? snap.phase().name() : (job.getProgressPhase() != null ? job.getProgressPhase().name() : null),
                snap.overallPercent(),
                snap.encodePercent(),
                snap.encodedSeconds(),
                snap.totalDurationSeconds(),
                snap.encodeSpeed(),
                snap.encodeFps(),
                snap.etaSeconds(),
                snap.requestedRenditions() != null ? snap.requestedRenditions() : parseRequestedTiers(job.getRequestedRenditions()),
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

    @Override
    public Map<UUID, AssetMediaReadinessSummaryDTO> summarizeAssetMediaStates(Collection<UUID> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) {
            return Map.of();
        }
        List<UUID> uniqueAssetIds = assetIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (uniqueAssetIds.isEmpty()) {
            return Map.of();
        }

        Map<UUID, List<String>> readyTiersByAsset = new java.util.LinkedHashMap<>();
        if (trackPackageBatchReadPortOrNull != null) {
            List<TrackPackageRecord> readyPackages = trackPackageBatchReadPortOrNull.findReadyPackagesByAssetIds(
                    uniqueAssetIds,
                    HlsPackageMode.VIDEO_ONLY,
                    HlsStorageDestination.PUBLIC_HLS
            );
            for (TrackPackageRecord pkg : readyPackages) {
                if (pkg == null || pkg.assetId() == null) {
                    continue;
                }
                readyTiersByAsset.computeIfAbsent(pkg.assetId(), k -> extractTiersFromRenditionsJson(pkg.renditionsJson()));
            }
        }

        Map<UUID, MediaVideoPackagingJob> latestJobByAsset = new java.util.LinkedHashMap<>();
        int jobLimit = Math.min(200, Math.max(50, uniqueAssetIds.size() * 2));
        OperationsJobPage jobPage = packagingJobRepository.findOperationsPage(
                MediaVideoPackagingMode.HYBRID,
                Set.of(
                        MediaVideoPackagingJobStatus.LEASED,
                        MediaVideoPackagingJobStatus.PENDING,
                        MediaVideoPackagingJobStatus.FAILED
                ),
                uniqueAssetIds,
                0,
                jobLimit
        );
        for (MediaVideoPackagingJob job : jobPage.items()) {
            if (job != null && job.getAssetId() != null) {
                latestJobByAsset.putIfAbsent(job.getAssetId(), job);
            }
        }

        Map<UUID, AssetMediaReadinessSummaryDTO> result = new java.util.LinkedHashMap<>();
        for (UUID assetId : uniqueAssetIds) {
            List<String> readyTiers = readyTiersByAsset.getOrDefault(assetId, List.of());
            boolean hlsReady = readyTiersByAsset.containsKey(assetId);
            MediaVideoPackagingJob job = latestJobByAsset.get(assetId);
            String processingState;
            String activeJobStatus = job != null ? job.getStatus().name() : null;
            String lastError = job != null && job.getStatus() == MediaVideoPackagingJobStatus.FAILED
                    ? job.getLastError()
                    : null;
            if (job != null && job.getStatus() == MediaVideoPackagingJobStatus.LEASED) {
                processingState = "ENCODING";
            } else if (job != null && job.getStatus() == MediaVideoPackagingJobStatus.PENDING) {
                processingState = "QUEUED";
            } else if (job != null && job.getStatus() == MediaVideoPackagingJobStatus.FAILED && !hlsReady) {
                processingState = "FAILED";
            } else if (hlsReady) {
                processingState = "READY";
            } else {
                processingState = "SOURCE_REGISTERED";
            }
            result.put(assetId, new AssetMediaReadinessSummaryDTO(
                    assetId,
                    hlsReady,
                    readyTiers,
                    processingState,
                    activeJobStatus,
                    lastError
            ));
        }
        return result;
    }

    private static List<String> extractTiersFromRenditionsJson(String renditionsJson) {
        if (renditionsJson == null || renditionsJson.isBlank()) {
            return List.of();
        }
        List<String> tiers = new java.util.ArrayList<>(3);
        if (renditionsJson.contains("2160p")) tiers.add("2160p");
        if (renditionsJson.contains("1080p")) tiers.add("1080p");
        if (renditionsJson.contains("720p")) tiers.add("720p");
        return List.copyOf(tiers);
    }

    private static List<String> parseRequestedTiers(String csv) {
        HlsRequestedRenditions parsed = HlsRequestedRenditions.fromCanonicalCsvOrNull(csv);
        if (parsed == null) {
            return List.of();
        }
        return parsed.tiers().stream().map(com.universe.media.domain.HlsVideoRenditionTier::id).toList();
    }
}
