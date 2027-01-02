package com.universe.media.infrastructure.persistence;

import com.universe.media.application.ports.MediaSourceIntakeRepositoryPort;
import com.universe.media.domain.MediaSourceIntake;
import com.universe.media.domain.MediaSourceIntakeStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
public class MediaSourceIntakePersistenceAdapter implements MediaSourceIntakeRepositoryPort {

    private final SpringDataMediaSourceIntakeJpaRepository repository;

    @PersistenceContext
    private EntityManager entityManager;

    public MediaSourceIntakePersistenceAdapter(SpringDataMediaSourceIntakeJpaRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository cannot be null.");
    }

    @Override
    public MediaSourceIntake save(MediaSourceIntake intake) {
        Objects.requireNonNull(intake, "intake cannot be null.");
        String id = intake.getId().toString();
        MediaSourceIntakeJpaEntity entity;
        if (intake.getPersistenceVersion() == null) {
            entity = new MediaSourceIntakeJpaEntity();
            entity.setId(id);
            entity.setBatchId(intake.getBatchId().toString());
            entity.setIdempotencyKey(intake.getIdempotencyKey());
            entity.setActorPrincipal(intake.getActorPrincipal());
            entity.setConsumerModule(intake.getConsumerModule());
            entity.setConsumerTitleId(intake.getConsumerTitleId() != null ? intake.getConsumerTitleId().toString() : null);
            entity.setConsumerTargetId(intake.getConsumerTargetId() != null ? intake.getConsumerTargetId().toString() : null);
            entity.setConsumerTargetLabel(intake.getConsumerTargetLabel());
            entity.setConsumerEpisodeNumber(intake.getConsumerEpisodeNumber());
            entity.setSourceMode(intake.getSourceMode());
            entity.setTargetWorkerId(intake.getTargetWorkerId());
            entity.setTargetStorageRootId(intake.getTargetStorageRootId());
            entity.setOriginalFilename(intake.getOriginalFilename());
            entity.setDeclaredSizeBytes(intake.getDeclaredSizeBytes());
            entity.setRequestedRenditions(intake.getRequestedRenditions());
            entity.setEncodingProfile(intake.getEncodingProfile());
            entity.setConfirmStagedReplacement(intake.isConfirmStagedReplacement());
            entity.setCreatedAt(intake.getCreatedAt());
        } else {
            entity = repository.findById(id)
                    .orElseThrow(() -> new OptimisticLockingFailureException("MediaSourceIntake not found: " + id));
            if (!Objects.equals(intake.getPersistenceVersion(), entity.getPersistenceVersion())) {
                throw new OptimisticLockingFailureException("Concurrent modification on MediaSourceIntake: " + id);
            }
        }

        entity.setSourceRelativePath(intake.getSourceRelativePath());
        entity.setSourceAction(intake.getSourceAction());
        entity.setUploadedOffsetBytes(intake.getUploadedOffsetBytes());
        entity.setStatus(intake.getStatus());
        entity.setExpectedContentSha256(intake.getExpectedContentSha256());
        entity.setVerifiedSha256(intake.getVerifiedSha256());
        entity.setProbedDurationSeconds(intake.getProbedDurationSeconds());
        entity.setProbedWidth(intake.getProbedWidth());
        entity.setProbedHeight(intake.getProbedHeight());
        entity.setProbedVideoCodec(intake.getProbedVideoCodec());
        entity.setMediaAssetId(intake.getMediaAssetId() != null ? intake.getMediaAssetId().toString() : null);
        entity.setMediaAssetVersionId(intake.getMediaAssetVersionId() != null ? intake.getMediaAssetVersionId().toString() : null);
        entity.setPackagingJobId(intake.getPackagingJobId() != null ? intake.getPackagingJobId().toString() : null);
        entity.setFailureCode(intake.getFailureCode());
        entity.setFailureReason(intake.getFailureReason());
        entity.setRetryEligible(intake.isRetryEligible());
        entity.setAttemptCount(intake.getAttemptCount());
        entity.setLeaseGeneration(intake.getLeaseGeneration());
        entity.setLeaseOwner(intake.getLeaseOwner());
        entity.setLeaseExpiresAt(intake.getLeaseExpiresAt());
        entity.setUploadExpiresAt(intake.getUploadExpiresAt());
        entity.setUpdatedAt(intake.getUpdatedAt());
        entity.setCompletedAt(intake.getCompletedAt());

        return toDomain(repository.saveAndFlush(entity));
    }

    @Override
    public Optional<MediaSourceIntake> findById(UUID id) {
        if (id == null) return Optional.empty();
        return repository.findById(id.toString()).map(this::toDomain);
    }

    @Override
    public Optional<MediaSourceIntake> findByIdForUpdate(UUID id) {
        if (id == null) return Optional.empty();
        String idStr = id.toString();
        if (entityManager != null) {
            if (TransactionSynchronizationManager.isActualTransactionActive()
                    && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
                entityManager.flush();
            }
            entityManager.detach(entityManager.getReference(MediaSourceIntakeJpaEntity.class, idStr));
        }
        return repository.findByIdForUpdate(idStr).map(this::toDomain);
    }

    @Override
    public Optional<MediaSourceIntake> findByIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) return Optional.empty();
        return repository.findByIdempotencyKey(idempotencyKey.trim()).map(this::toDomain);
    }

    @Override
    public Optional<MediaSourceIntake> findByPackagingJobId(UUID packagingJobId) {
        if (packagingJobId == null) return Optional.empty();
        return repository.findFirstByPackagingJobIdOrderByUpdatedAtDesc(packagingJobId.toString()).map(this::toDomain);
    }

    @Override
    public List<MediaSourceIntake> findByPackagingJobIdIn(Collection<UUID> packagingJobIds) {
        if (packagingJobIds == null || packagingJobIds.isEmpty()) return List.of();
        List<String> idStrings = packagingJobIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) return List.of();
        return repository.findByPackagingJobIdIn(idStrings).stream().map(this::toDomain).toList();
    }

    @Override
    public IntakeStatusCounts summarizeStatusCounts(Instant recentCompletedSince) {
        long activeValidating = 0L;
        long waitingTransferOrClaim = 0L;
        long totalFailed = 0L;
        long totalCreated = 0L;
        long totalCancelled = 0L;
        for (Object[] row : repository.countByStatus()) {
            if (row == null || row.length < 2 || row[0] == null || row[1] == null) continue;
            MediaSourceIntakeStatus st = (MediaSourceIntakeStatus) row[0];
            long count = ((Number) row[1]).longValue();
            switch (st) {
                case VALIDATING_SOURCE, SOURCE_VERIFIED, READY_FOR_PACKAGING -> activeValidating += count;
                case REQUEST_ACCEPTED, WAITING_FOR_TRANSFER, RECEIVING_SOURCE, SOURCE_RECEIVED -> waitingTransferOrClaim += count;
                case INTAKE_FAILED -> totalFailed = count;
                case PACKAGING_JOB_CREATED -> totalCreated = count;
                case CANCELLED -> totalCancelled = count;
            }
        }
        long unresolvedFailed = totalFailed > 0L ? repository.countUnresolvedFailedIntakes() : 0L;
        long supersededFailed = Math.max(0L, totalFailed - unresolvedFailed);
        long recentRelocationNoJob = (totalCreated > 0L && recentCompletedSince != null)
                ? repository.countRecentRelocationsWithoutJob(recentCompletedSince)
                : 0L;
        long historyCount = totalCreated + totalCancelled + supersededFailed;
        return new IntakeStatusCounts(
                activeValidating,
                waitingTransferOrClaim,
                unresolvedFailed,
                recentRelocationNoJob,
                historyCount
        );
    }

    @Override
    public List<MediaSourceIntake> findOperationalAndUnresolvedIntakes(int limit) {
        int safeLimit = Math.max(1, Math.min(200, limit));
        return repository.findOperationalAndUnresolvedIntakes(PageRequest.of(0, safeLimit))
                .stream().map(this::toDomain).toList();
    }

    @Override
    public List<MediaSourceIntake> findOperationalAndUnresolvedIntakesMatchingSearch(
            Collection<UUID> consumerTargetIds,
            String searchQuery,
            int limit
    ) {
        String trimmed = searchQuery != null ? searchQuery.trim() : "";
        if (trimmed.isEmpty()) {
            return findOperationalAndUnresolvedIntakes(limit);
        }
        int safeLimit = Math.max(1, Math.min(200, limit));
        List<String> targetStrings = consumerTargetIds == null
                ? List.of()
                : consumerTargetIds.stream().filter(Objects::nonNull).map(UUID::toString).distinct().toList();
        boolean hasTargets = !targetStrings.isEmpty();
        return repository.findOperationalAndUnresolvedIntakesMatchingSearch(
                hasTargets,
                hasTargets ? targetStrings : List.of("__none__"),
                trimmed,
                PageRequest.of(0, safeLimit)
        ).stream().map(this::toDomain).toList();
    }

    @Override
    public List<MediaSourceIntake> findRecentRelocationsWithoutJob(Instant since, int limit) {
        if (since == null) return List.of();
        int safeLimit = Math.max(1, Math.min(100, limit));
        return repository.findRecentRelocationsWithoutJob(since, PageRequest.of(0, safeLimit))
                .stream().map(this::toDomain).toList();
    }

    @Override
    public List<MediaSourceIntake> findRecentRelocationsWithoutJobMatchingSearch(
            Instant since,
            Collection<UUID> consumerTargetIds,
            String searchQuery,
            int limit
    ) {
        if (since == null) return List.of();
        String trimmed = searchQuery != null ? searchQuery.trim() : "";
        if (trimmed.isEmpty()) {
            return findRecentRelocationsWithoutJob(since, limit);
        }
        int safeLimit = Math.max(1, Math.min(200, limit));
        List<String> targetStrings = consumerTargetIds == null
                ? List.of()
                : consumerTargetIds.stream().filter(Objects::nonNull).map(UUID::toString).distinct().toList();
        boolean hasTargets = !targetStrings.isEmpty();
        return repository.findRecentRelocationsWithoutJobMatchingSearch(
                since,
                hasTargets,
                hasTargets ? targetStrings : List.of("__none__"),
                trimmed,
                PageRequest.of(0, safeLimit)
        ).stream().map(this::toDomain).toList();
    }

    @Override
    public List<MediaSourceIntake> findRecentHistoryIntakes(int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        return repository.findRecentHistoryIntakes(PageRequest.of(0, safeLimit))
                .stream().map(this::toDomain).toList();
    }

    @Override
    public List<MediaSourceIntake> findByBatchId(UUID batchId) {
        if (batchId == null) return List.of();
        return repository.findByBatchIdOrderByCreatedAtAscIdAsc(batchId.toString()).stream().map(this::toDomain).toList();
    }

    @Override
    public List<MediaSourceIntake> findRecentByConsumerTitleId(UUID titleId, int limit) {
        if (titleId == null) return List.of();
        int safeLimit = Math.max(1, Math.min(100, limit));
        return repository.findRecentByConsumerTitleId(titleId.toString(), PageRequest.of(0, safeLimit))
                .stream().map(this::toDomain).toList();
    }

    @Override
    public List<MediaSourceIntake> findRecentByStatusIn(Collection<MediaSourceIntakeStatus> statuses, int limit) {
        if (statuses == null || statuses.isEmpty()) return List.of();
        int safeLimit = Math.max(1, Math.min(100, limit));
        return repository.findRecentByStatusIn(statuses, PageRequest.of(0, safeLimit))
                .stream().map(this::toDomain).toList();
    }

    @Override
    public List<UUID> findClaimableIntakeIdsForValidation(String storageRootId, Instant now, int limit) {
        int safeLimit = Math.max(1, Math.min(50, limit));
        String root = (storageRootId != null && !storageRootId.isBlank()) ? storageRootId.trim().toLowerCase(java.util.Locale.ROOT) : "primary-library";
        return repository.findClaimableIntakeIdsForValidation(root, now, PageRequest.of(0, safeLimit))
                .stream().map(UUID::fromString).toList();
    }

    @Override
    public Optional<MediaSourceIntake> findActiveByConsumerTargetId(UUID consumerTargetId) {
        if (consumerTargetId == null) return Optional.empty();
        return repository.findFirstActiveByConsumerTargetId(consumerTargetId.toString()).map(this::toDomain);
    }

    @Override
    public java.util.Set<UUID> findActiveConsumerTargetIdsByTitleId(UUID consumerTitleId) {
        if (consumerTitleId == null) return java.util.Set.of();
        return repository.findActiveConsumerTargetIdsByTitleId(consumerTitleId.toString()).stream()
                .filter(Objects::nonNull)
                .map(UUID::fromString)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
    }

    @Override
    public List<MediaSourceIntake> findCompletedByConsumerTargetIdIn(Collection<UUID> consumerTargetIds) {
        if (consumerTargetIds == null || consumerTargetIds.isEmpty()) return List.of();
        List<String> idStrings = consumerTargetIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) return List.of();
        return repository.findCompletedByConsumerTargetIdIn(idStrings).stream().map(this::toDomain).toList();
    }

    @Override
    public int markPriorFailedIntakesSuperseded(UUID consumerTargetId, UUID supersedingIntakeId, Instant now) {
        if (consumerTargetId == null || supersedingIntakeId == null) return 0;
        String reason = "Đã giải quyết bởi phiên tiếp nhận mới hơn (" + supersedingIntakeId + ")";
        return repository.markPriorFailedIntakesSuperseded(
                consumerTargetId.toString(),
                supersedingIntakeId.toString(),
                reason,
                now != null ? now : Instant.now()
        );
    }

    @Override
    public boolean existsActiveByConsumerTargetId(UUID consumerTargetId) {
        if (consumerTargetId == null) return false;
        return repository.existsActiveByConsumerTargetId(consumerTargetId.toString());
    }

    @Override
    public List<MediaSourceIntake> findExpiredIncompleteUploads(Instant now, int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        return repository.findExpiredIncompleteUploads(now, PageRequest.of(0, safeLimit))
                .stream().map(this::toDomain).toList();
    }

    private MediaSourceIntake toDomain(MediaSourceIntakeJpaEntity e) {
        return MediaSourceIntake.rehydrate(
                UUID.fromString(e.getId()),
                UUID.fromString(e.getBatchId()),
                e.getIdempotencyKey(),
                e.getActorPrincipal(),
                e.getConsumerModule(),
                e.getConsumerTitleId() != null ? UUID.fromString(e.getConsumerTitleId()) : null,
                e.getConsumerTargetId() != null ? UUID.fromString(e.getConsumerTargetId()) : null,
                e.getConsumerTargetLabel(),
                e.getConsumerEpisodeNumber(),
                e.getSourceMode(),
                e.getTargetWorkerId(),
                e.getTargetStorageRootId(),
                e.getSourceRelativePath(),
                e.getOriginalFilename(),
                e.getDeclaredSizeBytes(),
                e.getUploadedOffsetBytes(),
                e.getRequestedRenditions(),
                e.getEncodingProfile(),
                e.isConfirmStagedReplacement(),
                e.getStatus(),
                e.getVerifiedSha256(),
                e.getProbedDurationSeconds(),
                e.getProbedWidth(),
                e.getProbedHeight(),
                e.getProbedVideoCodec(),
                e.getMediaAssetId() != null ? UUID.fromString(e.getMediaAssetId()) : null,
                e.getMediaAssetVersionId() != null ? UUID.fromString(e.getMediaAssetVersionId()) : null,
                e.getPackagingJobId() != null ? UUID.fromString(e.getPackagingJobId()) : null,
                e.getFailureCode(),
                e.getFailureReason(),
                e.isRetryEligible(),
                e.getAttemptCount(),
                e.getLeaseOwner(),
                e.getLeaseExpiresAt(),
                e.getUploadExpiresAt(),
                e.getCreatedAt(),
                e.getUpdatedAt(),
                e.getCompletedAt(),
                e.getPersistenceVersion()
        ).withSourceAction(e.getSourceAction())
         .withRehydratedLeaseAndContentIdentity(e.getLeaseGeneration(), e.getExpectedContentSha256());
    }
}
