package com.universe.media.application.hls;

import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort.OperationsJobPage;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort.PackagingJobStatusCounts;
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

    @Autowired
    public MediaHlsOperationsQueueContractService(
            MediaVideoPackagingJobRepositoryPort packagingJobRepository,
            MediaAssetVersionRepositoryPort assetVersionRepository,
            MediaHlsIncrementalRenditionContract incrementalContract,
            ClockPort clockPort,
            ObjectProvider<HlsPackagingWorkerScheduler> workerSchedulerProvider,
            ObjectProvider<HlsStorageHealthGate> storageHealthGateProvider
    ) {
        this(
                packagingJobRepository,
                assetVersionRepository,
                incrementalContract,
                clockPort,
                workerSchedulerProvider != null ? workerSchedulerProvider.getIfAvailable() : null,
                storageHealthGateProvider != null ? storageHealthGateProvider.getIfAvailable() : null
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
        this.packagingJobRepository = Objects.requireNonNull(packagingJobRepository, "packagingJobRepository cannot be null.");
        this.assetVersionRepository = Objects.requireNonNull(assetVersionRepository, "assetVersionRepository cannot be null.");
        this.incrementalContract = Objects.requireNonNull(incrementalContract, "incrementalContract cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        this.workerSchedulerOrNull = workerSchedulerOrNull;
        this.storageHealthGateOrNull = storageHealthGateOrNull;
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

        if (workerSchedulerOrNull != null) {
            workerId = workerSchedulerOrNull.workerId();
            lastHeartbeatAt = workerSchedulerOrNull.lastTickCompletedAt().orElse(null);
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
                if (Duration.between(lastHeartbeatAt, now).compareTo(staleThreshold) <= 0) {
                    workerState = WorkerHealthState.ONLINE;
                } else {
                    workerState = WorkerHealthState.STALE;
                }
            } else {
                workerState = WorkerHealthState.STALE;
            }
        } else {
            // Standalone / external worker mode: evaluate strictly from real DB active lease heartbeat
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

        StorageHealthState storageState = StorageHealthState.UNKNOWN;
        String storageReason = null;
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
                1, // Default encoding concurrency remains strictly 1
                counts.waitingCount(),
                counts.activeCount(),
                counts.failedCount(),
                counts.recentCompletedCount(),
                counts.cancelledCount(),
                storageState,
                storageReason
        );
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

    private static List<String> parseRequestedTiers(String csv) {
        HlsRequestedRenditions parsed = HlsRequestedRenditions.fromCanonicalCsvOrNull(csv);
        if (parsed == null) {
            return List.of();
        }
        return parsed.tiers().stream().map(com.universe.media.domain.HlsVideoRenditionTier::id).toList();
    }
}
