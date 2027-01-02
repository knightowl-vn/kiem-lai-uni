package com.universe.media.infrastructure.persistence;

import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.ports.MediaVideoPackagingJobCandidate;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackagingJobIntent;
import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
public class MediaVideoPackagingJobPersistenceAdapter implements MediaVideoPackagingJobRepositoryPort {

    private final SpringDataMediaVideoPackagingJobJpaRepository repository;

    @PersistenceContext
    private EntityManager entityManager;

    public MediaVideoPackagingJobPersistenceAdapter(SpringDataMediaVideoPackagingJobJpaRepository repository) {
        this.repository = Objects.requireNonNull(repository, "SpringDataMediaVideoPackagingJobJpaRepository cannot be null.");
    }

    @Override
    public MediaVideoPackagingJob save(MediaVideoPackagingJob job) {
        Objects.requireNonNull(job, "MediaVideoPackagingJob cannot be null.");
        String id = job.getId().toString();

        MediaVideoPackagingJobJpaEntity entity;
        if (job.getPersistenceVersion() == null) {
            entity = new MediaVideoPackagingJobJpaEntity();
            entity.setId(id);
            entity.setAssetId(job.getAssetId().toString());
            entity.setSourceVersionId(job.getSourceVersionId().toString());
            entity.setSourceVersionNumber(job.getSourceVersionNumber());
            entity.setPackagingMode(job.getPackagingMode());
            entity.setTargetStorageRootId(job.getTargetStorageRootId());
            entity.setRequestedRenditions(job.getRequestedRenditions());
            entity.setEncodingProfile(job.getEncodingProfile() != null ? job.getEncodingProfile().id() : null);
            entity.setEffectiveSegmentDurationSeconds(job.getEffectiveSegmentDurationSeconds());
            entity.setEffectiveX264Preset(job.getEffectiveX264Preset());
            entity.setJobIntent(job.getJobIntent() != null ? job.getJobIntent().name() : null);
            entity.setExpectedActiveVideoPackageId(
                    job.getExpectedActiveVideoPackageId() != null ? job.getExpectedActiveVideoPackageId().toString() : null
            );
            entity.setExpectedActiveVideoPackageVersion(job.getExpectedActiveVideoPackageVersion());
            entity.setIncrementalIntentJson(job.getIncrementalIntentJson());
            entity.setRequestIdempotencyKey(job.getRequestIdempotencyKey());
            entity.setMaxAttempts(job.getMaxAttempts());
            entity.setCreatedAt(job.getCreatedAt());
        } else {
            entity = repository.findById(id)
                    .orElseThrow(() -> new OptimisticLockingFailureException("Packaging job not found for update: " + id));
            if (entity.getPackagingMode() != job.getPackagingMode()) {
                throw new IllegalStateException(
                        "Packaging mode is immutable on job [" + id + "]: persisted="
                                + entity.getPackagingMode() + ", attempted=" + job.getPackagingMode()
                );
            }
            if (!Objects.equals(entity.getRequestedRenditions(), job.getRequestedRenditions())) {
                throw new IllegalStateException(
                        "Requested renditions are immutable on job [" + id + "]: persisted="
                                + entity.getRequestedRenditions() + ", attempted=" + job.getRequestedRenditions()
                );
            }
            String attemptedProfileId = job.getEncodingProfile() != null ? job.getEncodingProfile().id() : null;
            if (!Objects.equals(entity.getEncodingProfile(), attemptedProfileId)) {
                throw new IllegalStateException(
                        "Encoding profile is immutable on job [" + id + "]: persisted="
                                + entity.getEncodingProfile() + ", attempted=" + attemptedProfileId
                );
            }
            if (!Objects.equals(entity.getEffectiveSegmentDurationSeconds(), job.getEffectiveSegmentDurationSeconds())) {
                throw new IllegalStateException(
                        "Effective segment duration is immutable on job [" + id + "]: persisted="
                                + entity.getEffectiveSegmentDurationSeconds() + ", attempted="
                                + job.getEffectiveSegmentDurationSeconds()
                );
            }
            if (!Objects.equals(entity.getEffectiveX264Preset(), job.getEffectiveX264Preset())) {
                throw new IllegalStateException(
                        "Effective x264 preset is immutable on job [" + id + "]: persisted="
                                + entity.getEffectiveX264Preset() + ", attempted="
                                + job.getEffectiveX264Preset()
                );
            }
            String attemptedIntent = job.getJobIntent() != null ? job.getJobIntent().name() : null;
            String attemptedExpectedPkgId = job.getExpectedActiveVideoPackageId() != null
                    ? job.getExpectedActiveVideoPackageId().toString()
                    : null;
            if (!Objects.equals(entity.getJobIntent(), attemptedIntent)
                    || !Objects.equals(entity.getExpectedActiveVideoPackageId(), attemptedExpectedPkgId)
                    || !Objects.equals(entity.getExpectedActiveVideoPackageVersion(), job.getExpectedActiveVideoPackageVersion())
                    || !Objects.equals(entity.getIncrementalIntentJson(), job.getIncrementalIntentJson())
                    || !Objects.equals(entity.getRequestIdempotencyKey(), job.getRequestIdempotencyKey())) {
                throw new IllegalStateException(
                        "Incremental job intent metadata is immutable on job [" + id + "]."
                );
            }
            if (!Objects.equals(job.getPersistenceVersion(), entity.getPersistenceVersion())) {
                throw new OptimisticLockingFailureException(
                        "Concurrent modification detected on packaging job [" + id + "]: expected version "
                                + job.getPersistenceVersion() + ", found " + entity.getPersistenceVersion()
                );
            }
        }

        entity.setStatus(job.getStatus());
        entity.setLeaseGeneration(job.getLeaseGeneration());
        entity.setCurrentPackageId(job.getCurrentPackageId() != null ? job.getCurrentPackageId().toString() : null);
        entity.setAttemptCount(job.getAttemptCount());
        entity.setLeaseOwner(job.getLeaseOwner());
        entity.setLeaseExpiresAt(job.getLeaseExpiresAt());
        entity.setHeartbeatAt(job.getHeartbeatAt());
        entity.setAttemptStartedAt(job.getAttemptStartedAt());
        entity.setProgressPhase(job.getProgressPhase());
        entity.setProgressPercent(job.getProgressPercent());
        entity.setProgressJson(job.getProgressJson());
        entity.setNextAttemptAt(job.getNextAttemptAt());
        entity.setLastError(job.getLastError());
        entity.setUpdatedAt(job.getUpdatedAt());
        entity.setCompletedAt(job.getCompletedAt());

        MediaVideoPackagingJobJpaEntity saved = repository.saveAndFlush(entity);
        return toDomain(saved);
    }

    @Override
    public Optional<MediaVideoPackagingJob> findById(UUID id) {
        Objects.requireNonNull(id, "Job ID cannot be null.");
        return repository.findById(id.toString()).map(this::toDomain);
    }

    @Override
    public List<MediaVideoPackagingJob> findAllByIdIn(java.util.Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<String> idStrings = ids.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) {
            return List.of();
        }
        return repository.findAllById(idStrings).stream().map(this::toDomain).toList();
    }

    @Override
    public Optional<MediaVideoPackagingJob> findByIdForUpdate(UUID id) {
        Objects.requireNonNull(id, "Job ID cannot be null.");
        String idStr = id.toString();
        evictSingleJobFromL1BeforeCurrentRead(idStr);
        return repository.findByIdForUpdate(idStr).map(this::toDomain);
    }

    @Override
    public Optional<MediaVideoPackagingJob> findActiveBySourceVersionIdForUpdate(UUID sourceVersionId) {
        Objects.requireNonNull(sourceVersionId, "Source version ID cannot be null.");
        evictJobsFromL1BeforeCurrentRead();
        return repository.findActiveBySourceVersionIdForUpdate(sourceVersionId.toString()).map(this::toDomain);
    }

    @Override
    public Optional<MediaVideoPackagingJob> findBySourceVersionIdAndRequestIdempotencyKeyForUpdate(
            UUID sourceVersionId,
            String requestIdempotencyKey
    ) {
        Objects.requireNonNull(sourceVersionId, "Source version ID cannot be null.");
        if (requestIdempotencyKey == null || requestIdempotencyKey.isBlank()) {
            return Optional.empty();
        }
        evictJobsFromL1BeforeCurrentRead();
        return repository.findBySourceVersionIdAndRequestIdempotencyKeyForUpdate(
                        sourceVersionId.toString(),
                        requestIdempotencyKey.trim()
                )
                .map(this::toDomain);
    }

    @Override
    public Optional<MediaVideoPackagingJob> findLatestBySourceVersionId(UUID sourceVersionId) {
        Objects.requireNonNull(sourceVersionId, "Source version ID cannot be null.");
        return repository.findFirstBySourceVersionIdOrderByCreatedAtDescIdDesc(sourceVersionId.toString())
                .map(this::toDomain);
    }

    @Override
    public Optional<MediaVideoPackagingJob> findLatestBySourceVersionIdAndPackagingMode(
            UUID sourceVersionId,
            MediaVideoPackagingMode packagingMode
    ) {
        Objects.requireNonNull(sourceVersionId, "Source version ID cannot be null.");
        Objects.requireNonNull(packagingMode, "MediaVideoPackagingMode cannot be null.");
        return repository.findFirstBySourceVersionIdAndPackagingModeOrderByCreatedAtDescIdDesc(
                        sourceVersionId.toString(),
                        packagingMode
                )
                .map(this::toDomain);
    }

    @Override
    public Optional<MediaVideoPackagingJobStatus> findHighestPriorityTerminalStatusBySourceVersionId(UUID sourceVersionId) {
        Objects.requireNonNull(sourceVersionId, "Source version ID cannot be null.");
        List<MediaVideoPackagingJobStatus> statuses = repository.findDistinctTerminalStatusesBySourceVersionId(
                sourceVersionId.toString()
        );
        return highestPriorityTerminalStatus(statuses);
    }

    @Override
    public Optional<MediaVideoPackagingJobStatus> findHighestPriorityTerminalStatusBySourceVersionIdAndPackagingMode(
            UUID sourceVersionId,
            MediaVideoPackagingMode packagingMode
    ) {
        Objects.requireNonNull(sourceVersionId, "Source version ID cannot be null.");
        Objects.requireNonNull(packagingMode, "MediaVideoPackagingMode cannot be null.");
        List<MediaVideoPackagingJobStatus> statuses =
                repository.findDistinctTerminalStatusesBySourceVersionIdAndPackagingMode(
                        sourceVersionId.toString(),
                        packagingMode
                );
        return highestPriorityTerminalStatus(statuses);
    }

    private static Optional<MediaVideoPackagingJobStatus> highestPriorityTerminalStatus(
            List<MediaVideoPackagingJobStatus> statuses
    ) {
        if (statuses.contains(MediaVideoPackagingJobStatus.SUCCEEDED)) {
            return Optional.of(MediaVideoPackagingJobStatus.SUCCEEDED);
        }
        if (statuses.contains(MediaVideoPackagingJobStatus.FAILED)) {
            return Optional.of(MediaVideoPackagingJobStatus.FAILED);
        }
        if (statuses.contains(MediaVideoPackagingJobStatus.CANCELLED)) {
            return Optional.of(MediaVideoPackagingJobStatus.CANCELLED);
        }
        return Optional.empty();
    }

    @Override
    public List<MediaVideoPackagingJob> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");
        evictJobsFromL1BeforeCurrentRead();
        return repository.findByAssetIdForUpdateOrderByIdAsc(assetId.toString())
                .stream()
                .map(this::toDomain)
                .toList();
    }

    private void flushPendingChangesIfInWriteTransaction() {
        if (entityManager != null
                && TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            entityManager.flush();
        }
    }

    private void evictSingleJobFromL1BeforeCurrentRead(String id) {
        if (entityManager != null && id != null) {
            flushPendingChangesIfInWriteTransaction();
            MediaVideoPackagingJobJpaEntity ref = entityManager.getReference(MediaVideoPackagingJobJpaEntity.class, id);
            entityManager.detach(ref);
        }
    }

    private void evictJobsFromL1BeforeCurrentRead() {
        if (entityManager == null) {
            return;
        }
        flushPendingChangesIfInWriteTransaction();
        try {
            SessionImplementor session = entityManager.unwrap(SessionImplementor.class);
            if (session != null && session.getPersistenceContextInternal() != null) {
                List<Object> toDetach = new ArrayList<>();
                for (Object managed : session.getPersistenceContextInternal().getEntitiesByKey().values()) {
                    if (managed instanceof MediaVideoPackagingJobJpaEntity) {
                        toDetach.add(managed);
                    }
                }
                for (Object managed : toDetach) {
                    entityManager.detach(managed);
                }
            }
        } catch (RuntimeException ignored) {
            // Non-Hibernate or mock EntityManager: no-op.
        }
    }

    @Override
    public List<MediaVideoPackagingJobCandidate> findClaimableCandidates(Instant now, int limit) {
        return findClaimableCandidates(MediaVideoPackagingMode.LEGACY, now, limit);
    }

    @Override
    public List<MediaVideoPackagingJobCandidate> findClaimableCandidates(
            MediaVideoPackagingMode packagingMode,
            Instant now,
            int limit
    ) {
        return findClaimableCandidates(packagingMode, HlsWorkerSourceLocalityFilter.any(), now, limit);
    }

    @Override
    public List<MediaVideoPackagingJobCandidate> findClaimableCandidates(
            MediaVideoPackagingMode packagingMode,
            HlsWorkerSourceLocalityFilter sourceLocalityFilter,
            Instant now,
            int limit
    ) {
        Objects.requireNonNull(packagingMode, "MediaVideoPackagingMode cannot be null.");
        Objects.requireNonNull(sourceLocalityFilter, "HlsWorkerSourceLocalityFilter cannot be null.");
        Objects.requireNonNull(now, "Timestamp cannot be null.");
        if (limit <= 0 || limit > 100) {
            throw new IllegalArgumentException("Limit must be between 1 and 100: " + limit);
        }
        PageRequest page = PageRequest.of(0, limit);
        List<SpringDataMediaVideoPackagingJobJpaRepository.CandidateProjection> rows = switch (sourceLocalityFilter.matchMode()) {
            case ANY -> repository.findClaimableCandidatesByMode(packagingMode, now, page);
            case INCLUDE_ONLY -> sourceLocalityFilter.requiredStorageRootId() != null
                    ? repository.findClaimableCandidatesByModeAndIncludedSourceProvidersAndStorageRoot(
                            packagingMode,
                            sourceLocalityFilter.providerValues(),
                            sourceLocalityFilter.requiredStorageRootId().trim().toLowerCase(java.util.Locale.ROOT),
                            now,
                            page
                    )
                    : repository.findClaimableCandidatesByModeAndIncludedSourceProviders(
                            packagingMode, sourceLocalityFilter.providerValues(), now, page
                    );
            case EXCLUDE -> repository.findClaimableCandidatesByModeAndExcludedSourceProviders(
                    packagingMode, sourceLocalityFilter.providerValues(), now, page
            );
        };
        return rows.stream()
                .map(p -> new MediaVideoPackagingJobCandidate(UUID.fromString(p.getId()), UUID.fromString(p.getAssetId())))
                .toList();
    }

    @Override
    public int rebindUnleasedPendingJobsStorageRoot(
            UUID sourceVersionId,
            String newStorageRootId,
            Instant updatedAt
    ) {
        Objects.requireNonNull(sourceVersionId, "sourceVersionId cannot be null.");
        Objects.requireNonNull(newStorageRootId, "newStorageRootId cannot be null.");
        Objects.requireNonNull(updatedAt, "updatedAt cannot be null.");
        String normalizedRoot = newStorageRootId.trim().toLowerCase(java.util.Locale.ROOT);
        return repository.rebindUnleasedPendingJobsStorageRoot(sourceVersionId.toString(), normalizedRoot, updatedAt);
    }

    @Override
    public int updateHeartbeatIfLeaseMatches(
            UUID jobId,
            String leaseOwner,
            long leaseGeneration,
            Instant now,
            Instant heartbeatAt,
            Instant leaseExpiresAt,
            Instant updatedAt
    ) {
        Objects.requireNonNull(jobId, "Job ID cannot be null.");
        Objects.requireNonNull(leaseOwner, "Lease owner cannot be null.");
        Objects.requireNonNull(now, "Validation timestamp cannot be null.");
        Objects.requireNonNull(heartbeatAt, "Heartbeat timestamp cannot be null.");
        Objects.requireNonNull(leaseExpiresAt, "Lease expiry timestamp cannot be null.");
        Objects.requireNonNull(updatedAt, "UpdatedAt timestamp cannot be null.");
        return repository.updateHeartbeatIfLeaseMatches(
                jobId.toString(),
                leaseOwner.trim(),
                leaseGeneration,
                now,
                heartbeatAt,
                leaseExpiresAt,
                updatedAt
        );
    }

    @Override
    public int updateHeartbeatIfLeaseMatches(
            UUID jobId,
            MediaVideoPackagingMode packagingMode,
            String leaseOwner,
            long leaseGeneration,
            Instant now,
            Instant heartbeatAt,
            Instant leaseExpiresAt,
            Instant updatedAt
    ) {
        Objects.requireNonNull(jobId, "Job ID cannot be null.");
        Objects.requireNonNull(packagingMode, "MediaVideoPackagingMode cannot be null.");
        Objects.requireNonNull(leaseOwner, "Lease owner cannot be null.");
        Objects.requireNonNull(now, "Validation timestamp cannot be null.");
        Objects.requireNonNull(heartbeatAt, "Heartbeat timestamp cannot be null.");
        Objects.requireNonNull(leaseExpiresAt, "Lease expiry timestamp cannot be null.");
        Objects.requireNonNull(updatedAt, "UpdatedAt timestamp cannot be null.");
        return repository.updateHeartbeatIfLeaseAndModeMatch(
                jobId.toString(),
                packagingMode,
                leaseOwner.trim(),
                leaseGeneration,
                now,
                heartbeatAt,
                leaseExpiresAt,
                updatedAt
        );
    }

    @Override
    public int updateHeartbeatAndProgressIfLeaseMatches(
            UUID jobId,
            MediaVideoPackagingMode packagingMode,
            String leaseOwner,
            long leaseGeneration,
            Instant now,
            Instant heartbeatAt,
            Instant leaseExpiresAt,
            HlsPackagingProgressPhase progressPhase,
            Integer progressPercent,
            String progressJson,
            Instant updatedAt
    ) {
        Objects.requireNonNull(jobId, "Job ID cannot be null.");
        Objects.requireNonNull(packagingMode, "MediaVideoPackagingMode cannot be null.");
        Objects.requireNonNull(leaseOwner, "Lease owner cannot be null.");
        Objects.requireNonNull(now, "Validation timestamp cannot be null.");
        Objects.requireNonNull(heartbeatAt, "Heartbeat timestamp cannot be null.");
        Objects.requireNonNull(leaseExpiresAt, "Lease expiry timestamp cannot be null.");
        Objects.requireNonNull(updatedAt, "UpdatedAt timestamp cannot be null.");
        if (progressPercent != null && (progressPercent < 0 || progressPercent > 100)) {
            throw new IllegalArgumentException("progressPercent must be in [0, 100]: " + progressPercent);
        }
        if (progressJson != null && progressJson.length() > HlsPackagingProgressSnapshot.MAX_JSON_LENGTH) {
            throw new IllegalArgumentException(
                    "progressJson exceeds max length " + HlsPackagingProgressSnapshot.MAX_JSON_LENGTH
            );
        }
        return repository.updateHeartbeatAndProgressIfLeaseAndModeMatch(
                jobId.toString(),
                packagingMode,
                leaseOwner.trim(),
                leaseGeneration,
                now,
                heartbeatAt,
                leaseExpiresAt,
                progressPhase,
                progressPercent,
                progressJson,
                updatedAt
        );
    }

    @Override
    public boolean existsByAssetId(UUID assetId) {
        Objects.requireNonNull(assetId, "Asset ID cannot be null.");
        return repository.existsByAssetId(assetId.toString());
    }

    @Override
    public PackagingJobStatusCounts summarizeStatusCounts(
            MediaVideoPackagingMode packagingMode,
            Instant recentCompletedSince
    ) {
        Objects.requireNonNull(packagingMode, "packagingMode cannot be null.");
        long waiting = 0L;
        long active = 0L;
        long failed = 0L;
        long cancelled = 0L;
        long totalSucceeded = 0L;
        for (Object[] row : repository.countByStatusForMode(packagingMode)) {
            if (row == null || row.length < 2 || row[0] == null || row[1] == null) {
                continue;
            }
            MediaVideoPackagingJobStatus st = (MediaVideoPackagingJobStatus) row[0];
            long count = ((Number) row[1]).longValue();
            switch (st) {
                case PENDING -> waiting = count;
                case LEASED -> active = count;
                case FAILED -> failed = count;
                case CANCELLED -> cancelled = count;
                case SUCCEEDED -> totalSucceeded = count;
            }
        }
        long recentCompleted = (totalSucceeded > 0L && recentCompletedSince != null)
                ? repository.countSucceededSinceForMode(packagingMode, recentCompletedSince)
                : 0L;
        return new PackagingJobStatusCounts(waiting, active, failed, recentCompleted, cancelled);
    }

    @Override
    public Optional<Instant> findLatestActiveLeaseHeartbeatAt(MediaVideoPackagingMode packagingMode) {
        Objects.requireNonNull(packagingMode, "packagingMode cannot be null.");
        return Optional.ofNullable(repository.findLatestActiveLeaseHeartbeatAt(packagingMode));
    }

    @Override
    public List<JobStatusSummary> findJobStatusSummariesByIds(java.util.Collection<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        List<String> idStrings = ids.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) {
            return List.of();
        }
        return repository.findJobStatusSummariesByIdIn(idStrings).stream()
                .map(p -> new JobStatusSummary(UUID.fromString(p.getId()), p.getStatus(), p.getCompletedAt()))
                .toList();
    }

    @Override
    public OperationsJobPage findOperationsPage(
            MediaVideoPackagingMode packagingMode,
            java.util.Collection<MediaVideoPackagingJobStatus> statusesOrNull,
            java.util.Collection<UUID> assetIdsOrNull,
            int page,
            int size
    ) {
        return queryOperationsBounded(packagingMode, statusesOrNull, assetIdsOrNull, page, Math.max(1, Math.min(50, size)));
    }

    @Override
    public OperationsJobPage findWorkspaceOperationsWindow(
            MediaVideoPackagingMode packagingMode,
            java.util.Collection<MediaVideoPackagingJobStatus> statusesOrNull,
            java.util.Collection<UUID> assetIdsOrNull,
            int limit
    ) {
        return queryOperationsBounded(packagingMode, statusesOrNull, assetIdsOrNull, 0, Math.max(1, Math.min(200, limit)));
    }

    private OperationsJobPage queryOperationsBounded(
            MediaVideoPackagingMode packagingMode,
            java.util.Collection<MediaVideoPackagingJobStatus> statusesOrNull,
            java.util.Collection<UUID> assetIdsOrNull,
            int page,
            int boundedSize
    ) {
        Objects.requireNonNull(packagingMode, "packagingMode cannot be null.");
        int safePage = Math.max(0, page);
        boolean filterByStatus = statusesOrNull != null && !statusesOrNull.isEmpty();
        java.util.Collection<MediaVideoPackagingJobStatus> effectiveStatuses = filterByStatus
                ? statusesOrNull
                : List.of(MediaVideoPackagingJobStatus.PENDING);

        boolean filterByAssets = assetIdsOrNull != null;
        List<String> assetIdStrings = filterByAssets
                ? assetIdsOrNull.stream().filter(Objects::nonNull).map(UUID::toString).distinct().toList()
                : List.of("__unused__");
        if (filterByAssets && assetIdStrings.isEmpty()) {
            return new OperationsJobPage(List.of(), safePage, boundedSize, 0L, 0);
        }

        org.springframework.data.domain.Page<MediaVideoPackagingJobJpaEntity> result = repository.findOperationsPage(
                packagingMode,
                filterByStatus,
                effectiveStatuses,
                filterByAssets,
                assetIdStrings,
                PageRequest.of(safePage, boundedSize)
        );
        List<MediaVideoPackagingJob> items = result.getContent().stream().map(this::toDomain).toList();
        return new OperationsJobPage(items, safePage, boundedSize, result.getTotalElements(), result.getTotalPages());
    }

    private MediaVideoPackagingJob toDomain(MediaVideoPackagingJobJpaEntity e) {
        return MediaVideoPackagingJob.rehydrate(
                UUID.fromString(e.getId()),
                UUID.fromString(e.getAssetId()),
                UUID.fromString(e.getSourceVersionId()),
                e.getSourceVersionNumber(),
                e.getPackagingMode() != null ? e.getPackagingMode() : MediaVideoPackagingMode.LEGACY,
                e.getRequestedRenditions(),
                HlsEncodingProfile.fromIdOrNull(e.getEncodingProfile()),
                e.getEffectiveSegmentDurationSeconds(),
                e.getEffectiveX264Preset(),
                HlsPackagingJobIntent.fromNameOrNull(e.getJobIntent()),
                e.getExpectedActiveVideoPackageId() != null ? UUID.fromString(e.getExpectedActiveVideoPackageId()) : null,
                e.getExpectedActiveVideoPackageVersion(),
                e.getIncrementalIntentJson(),
                e.getRequestIdempotencyKey(),
                e.getStatus(),
                e.getLeaseGeneration(),
                e.getCurrentPackageId() != null ? UUID.fromString(e.getCurrentPackageId()) : null,
                e.getAttemptCount(),
                e.getMaxAttempts(),
                e.getLeaseOwner(),
                e.getLeaseExpiresAt(),
                e.getHeartbeatAt(),
                e.getProgressPhase(),
                e.getProgressPercent(),
                e.getProgressJson(),
                e.getNextAttemptAt(),
                e.getLastError(),
                e.getCreatedAt(),
                e.getUpdatedAt(),
                e.getCompletedAt(),
                e.getPersistenceVersion()
        ).withTargetStorageRootId(e.getTargetStorageRootId())
         .withAttemptStartedAt(e.getAttemptStartedAt());
    }
}
