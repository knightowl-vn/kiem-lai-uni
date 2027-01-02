package com.universe.media.infrastructure.persistence;

import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SpringDataMediaVideoPackagingJobJpaRepository
        extends JpaRepository<MediaVideoPackagingJobJpaEntity, String> {

    interface CandidateProjection {
        String getId();
        String getAssetId();
    }

    interface JobStatusSummaryProjection {
        String getId();
        MediaVideoPackagingJobStatus getStatus();
        Instant getCompletedAt();
    }

    @Query("""
            SELECT j.id AS id, j.status AS status, j.completedAt AS completedAt
            FROM MediaVideoPackagingJobJpaEntity j
            WHERE j.id IN :ids
            """)
    List<JobStatusSummaryProjection> findJobStatusSummariesByIdIn(@Param("ids") Collection<String> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT j FROM MediaVideoPackagingJobJpaEntity j WHERE j.id = :id")
    Optional<MediaVideoPackagingJobJpaEntity> findByIdForUpdate(@Param("id") String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT j FROM MediaVideoPackagingJobJpaEntity j
            WHERE j.sourceVersionId = :sourceVersionId
              AND j.status IN (
                  com.universe.media.domain.MediaVideoPackagingJobStatus.PENDING,
                  com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED
              )
            """)
    Optional<MediaVideoPackagingJobJpaEntity> findActiveBySourceVersionIdForUpdate(
            @Param("sourceVersionId") String sourceVersionId
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT j FROM MediaVideoPackagingJobJpaEntity j
            WHERE j.sourceVersionId = :sourceVersionId
              AND j.requestIdempotencyKey = :requestIdempotencyKey
            """)
    Optional<MediaVideoPackagingJobJpaEntity> findBySourceVersionIdAndRequestIdempotencyKeyForUpdate(
            @Param("sourceVersionId") String sourceVersionId,
            @Param("requestIdempotencyKey") String requestIdempotencyKey
    );

    Optional<MediaVideoPackagingJobJpaEntity> findFirstBySourceVersionIdOrderByCreatedAtDescIdDesc(
            String sourceVersionId
    );

    Optional<MediaVideoPackagingJobJpaEntity> findFirstBySourceVersionIdAndPackagingModeOrderByCreatedAtDescIdDesc(
            String sourceVersionId,
            MediaVideoPackagingMode packagingMode
    );

    @Query("""
            SELECT DISTINCT j.status FROM MediaVideoPackagingJobJpaEntity j
            WHERE j.sourceVersionId = :sourceVersionId
              AND j.status IN (
                  com.universe.media.domain.MediaVideoPackagingJobStatus.SUCCEEDED,
                  com.universe.media.domain.MediaVideoPackagingJobStatus.FAILED,
                  com.universe.media.domain.MediaVideoPackagingJobStatus.CANCELLED
              )
            """)
    List<MediaVideoPackagingJobStatus> findDistinctTerminalStatusesBySourceVersionId(
            @Param("sourceVersionId") String sourceVersionId
    );

    @Query("""
            SELECT DISTINCT j.status FROM MediaVideoPackagingJobJpaEntity j
            WHERE j.sourceVersionId = :sourceVersionId
              AND j.packagingMode = :packagingMode
              AND j.status IN (
                  com.universe.media.domain.MediaVideoPackagingJobStatus.SUCCEEDED,
                  com.universe.media.domain.MediaVideoPackagingJobStatus.FAILED,
                  com.universe.media.domain.MediaVideoPackagingJobStatus.CANCELLED
              )
            """)
    List<MediaVideoPackagingJobStatus> findDistinctTerminalStatusesBySourceVersionIdAndPackagingMode(
            @Param("sourceVersionId") String sourceVersionId,
            @Param("packagingMode") MediaVideoPackagingMode packagingMode
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT j FROM MediaVideoPackagingJobJpaEntity j WHERE j.assetId = :assetId ORDER BY j.id ASC")
    List<MediaVideoPackagingJobJpaEntity> findByAssetIdForUpdateOrderByIdAsc(@Param("assetId") String assetId);

    @Query("""
            SELECT j.id AS id, j.assetId AS assetId
            FROM MediaVideoPackagingJobJpaEntity j
            WHERE (j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.PENDING AND j.nextAttemptAt <= :now)
               OR (j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED
                   AND (j.leaseExpiresAt IS NULL OR j.leaseExpiresAt <= :now))
            ORDER BY j.nextAttemptAt ASC, j.createdAt ASC, j.id ASC
            """)
    List<CandidateProjection> findClaimableCandidates(@Param("now") Instant now, Pageable pageable);

    @Query("""
            SELECT j.id AS id, j.assetId AS assetId
            FROM MediaVideoPackagingJobJpaEntity j
            WHERE j.packagingMode = :packagingMode
              AND ((j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.PENDING AND j.nextAttemptAt <= :now)
                   OR (j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED
                       AND (j.leaseExpiresAt IS NULL OR j.leaseExpiresAt <= :now)))
            ORDER BY j.nextAttemptAt ASC, j.createdAt ASC, j.id ASC
            """)
    List<CandidateProjection> findClaimableCandidatesByMode(
            @Param("packagingMode") MediaVideoPackagingMode packagingMode,
            @Param("now") Instant now,
            Pageable pageable
    );

    @Query("""
            SELECT j.id AS id, j.assetId AS assetId
            FROM MediaVideoPackagingJobJpaEntity j
            JOIN MediaAssetVersionJpaEntity v ON v.id = j.sourceVersionId
            WHERE j.packagingMode = :packagingMode
              AND v.storageProviderId IN :includedProviderIds
              AND (
                  (:storageRootId IS NULL AND (j.targetStorageRootId IS NULL OR j.targetStorageRootId = 'primary-library'))
                  OR (:storageRootId IS NOT NULL AND (
                      j.targetStorageRootId = :storageRootId
                      OR (j.targetStorageRootId IS NULL AND :storageRootId = 'primary-library')
                  ))
              )
              AND ((j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.PENDING AND j.nextAttemptAt <= :now)
                   OR (j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED
                       AND (j.leaseExpiresAt IS NULL OR j.leaseExpiresAt <= :now)))
            ORDER BY j.nextAttemptAt ASC, j.createdAt ASC, j.id ASC
            """)
    List<CandidateProjection> findClaimableCandidatesByModeAndIncludedSourceProvidersAndStorageRoot(
            @Param("packagingMode") MediaVideoPackagingMode packagingMode,
            @Param("includedProviderIds") Collection<String> includedProviderIds,
            @Param("storageRootId") String storageRootId,
            @Param("now") Instant now,
            Pageable pageable
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE MediaVideoPackagingJobJpaEntity j
            SET j.targetStorageRootId = :newStorageRootId,
                j.updatedAt = CASE WHEN :updatedAt >= j.createdAt THEN :updatedAt ELSE j.createdAt END
            WHERE j.sourceVersionId = :sourceVersionId
              AND j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.PENDING
              AND j.leaseOwner IS NULL
            """)
    int rebindUnleasedPendingJobsStorageRoot(
            @Param("sourceVersionId") String sourceVersionId,
            @Param("newStorageRootId") String newStorageRootId,
            @Param("updatedAt") Instant updatedAt
    );

    @Query("""
            SELECT j.id AS id, j.assetId AS assetId
            FROM MediaVideoPackagingJobJpaEntity j
            JOIN MediaAssetVersionJpaEntity v ON v.id = j.sourceVersionId
            WHERE j.packagingMode = :packagingMode
              AND v.storageProviderId IN :includedProviderIds
              AND ((j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.PENDING AND j.nextAttemptAt <= :now)
                   OR (j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED
                       AND (j.leaseExpiresAt IS NULL OR j.leaseExpiresAt <= :now)))
            ORDER BY j.nextAttemptAt ASC, j.createdAt ASC, j.id ASC
            """)
    List<CandidateProjection> findClaimableCandidatesByModeAndIncludedSourceProviders(
            @Param("packagingMode") MediaVideoPackagingMode packagingMode,
            @Param("includedProviderIds") Collection<String> includedProviderIds,
            @Param("now") Instant now,
            Pageable pageable
    );

    @Query("""
            SELECT j.id AS id, j.assetId AS assetId
            FROM MediaVideoPackagingJobJpaEntity j
            JOIN MediaAssetVersionJpaEntity v ON v.id = j.sourceVersionId
            WHERE j.packagingMode = :packagingMode
              AND v.storageProviderId NOT IN :excludedProviderIds
              AND ((j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.PENDING AND j.nextAttemptAt <= :now)
                   OR (j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED
                       AND (j.leaseExpiresAt IS NULL OR j.leaseExpiresAt <= :now)))
            ORDER BY j.nextAttemptAt ASC, j.createdAt ASC, j.id ASC
            """)
    List<CandidateProjection> findClaimableCandidatesByModeAndExcludedSourceProviders(
            @Param("packagingMode") MediaVideoPackagingMode packagingMode,
            @Param("excludedProviderIds") Collection<String> excludedProviderIds,
            @Param("now") Instant now,
            Pageable pageable
    );

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE MediaVideoPackagingJobJpaEntity j
            SET j.heartbeatAt = :heartbeatAt,
                j.leaseExpiresAt = :leaseExpiresAt,
                j.updatedAt = :updatedAt,
                j.persistenceVersion = j.persistenceVersion + 1
            WHERE j.id = :jobId
              AND j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED
              AND j.leaseOwner = :leaseOwner
              AND j.leaseGeneration = :leaseGeneration
              AND j.leaseExpiresAt IS NOT NULL
              AND j.leaseExpiresAt > :now
            """)
    int updateHeartbeatIfLeaseMatches(
            @Param("jobId") String jobId,
            @Param("leaseOwner") String leaseOwner,
            @Param("leaseGeneration") long leaseGeneration,
            @Param("now") Instant now,
            @Param("heartbeatAt") Instant heartbeatAt,
            @Param("leaseExpiresAt") Instant leaseExpiresAt,
            @Param("updatedAt") Instant updatedAt
    );

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE MediaVideoPackagingJobJpaEntity j
            SET j.heartbeatAt = :heartbeatAt,
                j.leaseExpiresAt = :leaseExpiresAt,
                j.updatedAt = :updatedAt,
                j.persistenceVersion = j.persistenceVersion + 1
            WHERE j.id = :jobId
              AND j.packagingMode = :packagingMode
              AND j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED
              AND j.leaseOwner = :leaseOwner
              AND j.leaseGeneration = :leaseGeneration
              AND j.leaseExpiresAt IS NOT NULL
              AND j.leaseExpiresAt > :now
            """)
    int updateHeartbeatIfLeaseAndModeMatch(
            @Param("jobId") String jobId,
            @Param("packagingMode") MediaVideoPackagingMode packagingMode,
            @Param("leaseOwner") String leaseOwner,
            @Param("leaseGeneration") long leaseGeneration,
            @Param("now") Instant now,
            @Param("heartbeatAt") Instant heartbeatAt,
            @Param("leaseExpiresAt") Instant leaseExpiresAt,
            @Param("updatedAt") Instant updatedAt
    );

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE MediaVideoPackagingJobJpaEntity j
            SET j.heartbeatAt = :heartbeatAt,
                j.leaseExpiresAt = :leaseExpiresAt,
                j.progressPhase = :progressPhase,
                j.progressPercent = :progressPercent,
                j.progressJson = :progressJson,
                j.updatedAt = :updatedAt,
                j.persistenceVersion = j.persistenceVersion + 1
            WHERE j.id = :jobId
              AND j.packagingMode = :packagingMode
              AND j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED
              AND j.leaseOwner = :leaseOwner
              AND j.leaseGeneration = :leaseGeneration
              AND j.leaseExpiresAt IS NOT NULL
              AND j.leaseExpiresAt > :now
            """)
    int updateHeartbeatAndProgressIfLeaseAndModeMatch(
            @Param("jobId") String jobId,
            @Param("packagingMode") MediaVideoPackagingMode packagingMode,
            @Param("leaseOwner") String leaseOwner,
            @Param("leaseGeneration") long leaseGeneration,
            @Param("now") Instant now,
            @Param("heartbeatAt") Instant heartbeatAt,
            @Param("leaseExpiresAt") Instant leaseExpiresAt,
            @Param("progressPhase") HlsPackagingProgressPhase progressPhase,
            @Param("progressPercent") Integer progressPercent,
            @Param("progressJson") String progressJson,
            @Param("updatedAt") Instant updatedAt
    );

    boolean existsByAssetId(String assetId);

    @Query("""
            SELECT j.status, COUNT(j)
            FROM MediaVideoPackagingJobJpaEntity j
            WHERE j.packagingMode = :packagingMode
            GROUP BY j.status
            """)
    List<Object[]> countByStatusForMode(@Param("packagingMode") MediaVideoPackagingMode packagingMode);

    @Query("""
            SELECT COUNT(j)
            FROM MediaVideoPackagingJobJpaEntity j
            WHERE j.packagingMode = :packagingMode
              AND j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.SUCCEEDED
              AND j.completedAt >= :since
            """)
    long countSucceededSinceForMode(
            @Param("packagingMode") MediaVideoPackagingMode packagingMode,
            @Param("since") Instant since
    );

    @Query("""
            SELECT MAX(j.heartbeatAt)
            FROM MediaVideoPackagingJobJpaEntity j
            WHERE j.packagingMode = :packagingMode
              AND j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED
            """)
    Instant findLatestActiveLeaseHeartbeatAt(@Param("packagingMode") MediaVideoPackagingMode packagingMode);

    @Query("""
            SELECT j FROM MediaVideoPackagingJobJpaEntity j
            WHERE j.packagingMode = :packagingMode
              AND (:filterByStatus = false OR j.status IN :statuses)
              AND (:filterByAssets = false OR j.assetId IN :assetIds)
            ORDER BY
              CASE
                WHEN j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.LEASED THEN 0
                WHEN j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.PENDING THEN 1
                ELSE 2
              END ASC,
              CASE
                WHEN j.status = com.universe.media.domain.MediaVideoPackagingJobStatus.PENDING THEN j.nextAttemptAt
                ELSE NULL
              END ASC,
              j.updatedAt DESC,
              j.id DESC
            """)
    org.springframework.data.domain.Page<MediaVideoPackagingJobJpaEntity> findOperationsPage(
            @Param("packagingMode") MediaVideoPackagingMode packagingMode,
            @Param("filterByStatus") boolean filterByStatus,
            @Param("statuses") Collection<MediaVideoPackagingJobStatus> statuses,
            @Param("filterByAssets") boolean filterByAssets,
            @Param("assetIds") Collection<String> assetIds,
            Pageable pageable
    );
}
