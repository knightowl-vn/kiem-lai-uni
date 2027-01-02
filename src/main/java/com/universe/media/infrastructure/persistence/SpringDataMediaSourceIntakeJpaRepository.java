package com.universe.media.infrastructure.persistence;

import com.universe.media.domain.MediaSourceIntakeStatus;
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

public interface SpringDataMediaSourceIntakeJpaRepository
        extends JpaRepository<MediaSourceIntakeJpaEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT i FROM MediaSourceIntakeJpaEntity i WHERE i.id = :id")
    Optional<MediaSourceIntakeJpaEntity> findByIdForUpdate(@Param("id") String id);

    Optional<MediaSourceIntakeJpaEntity> findByIdempotencyKey(String idempotencyKey);

    Optional<MediaSourceIntakeJpaEntity> findFirstByPackagingJobIdOrderByUpdatedAtDesc(String packagingJobId);

    @Query("""
            SELECT i FROM MediaSourceIntakeJpaEntity i
            WHERE i.packagingJobId IN :packagingJobIds
            ORDER BY i.updatedAt DESC, i.id DESC
            """)
    List<MediaSourceIntakeJpaEntity> findByPackagingJobIdIn(@Param("packagingJobIds") Collection<String> packagingJobIds);

    @Query("""
            SELECT i.status, COUNT(i)
            FROM MediaSourceIntakeJpaEntity i
            GROUP BY i.status
            """)
    List<Object[]> countByStatus();

    @Query(value = """
            SELECT COUNT(f.id)
            FROM media_source_intakes f
            WHERE f.status = 'INTAKE_FAILED'
              AND (
                  f.consumer_target_id IS NULL
                  OR NOT EXISTS (
                      SELECT 1
                      FROM media_source_intakes c
                      WHERE c.consumer_target_id = f.consumer_target_id
                        AND c.status = 'PACKAGING_JOB_CREATED'
                        AND c.id <> f.id
                        AND COALESCE(c.completed_at, c.updated_at) > COALESCE(f.updated_at, f.created_at)
                        AND c.created_at >= f.created_at
                  )
              )
            """, nativeQuery = true)
    long countUnresolvedFailedIntakes();

    @Query("""
            SELECT COUNT(i)
            FROM MediaSourceIntakeJpaEntity i
            WHERE i.status = com.universe.media.domain.MediaSourceIntakeStatus.PACKAGING_JOB_CREATED
              AND i.packagingJobId IS NULL
              AND COALESCE(i.completedAt, i.updatedAt) >= :since
            """)
    long countRecentRelocationsWithoutJob(@Param("since") Instant since);

    @Query(value = """
            SELECT f.*
            FROM media_source_intakes f
            WHERE f.status IN (
                'REQUEST_ACCEPTED',
                'WAITING_FOR_TRANSFER',
                'RECEIVING_SOURCE',
                'SOURCE_RECEIVED',
                'VALIDATING_SOURCE',
                'SOURCE_VERIFIED',
                'READY_FOR_PACKAGING'
            )
               OR (
                f.status = 'INTAKE_FAILED'
                AND (
                    f.consumer_target_id IS NULL
                    OR NOT EXISTS (
                        SELECT 1
                        FROM media_source_intakes c
                        WHERE c.consumer_target_id = f.consumer_target_id
                          AND c.status = 'PACKAGING_JOB_CREATED'
                          AND c.id <> f.id
                          AND COALESCE(c.completed_at, c.updated_at) > COALESCE(f.updated_at, f.created_at)
                          AND c.created_at >= f.created_at
                    )
                )
            )
            ORDER BY
              CASE
                WHEN f.status IN ('VALIDATING_SOURCE', 'SOURCE_VERIFIED', 'READY_FOR_PACKAGING') THEN 0
                WHEN f.status = 'INTAKE_FAILED' THEN 1
                ELSE 2
              END ASC,
              f.updated_at DESC,
              f.id DESC
            """, nativeQuery = true)
    List<MediaSourceIntakeJpaEntity> findOperationalAndUnresolvedIntakes(Pageable pageable);

    @Query(value = """
            SELECT f.*
            FROM media_source_intakes f
            WHERE (
                f.status IN (
                    'REQUEST_ACCEPTED',
                    'WAITING_FOR_TRANSFER',
                    'RECEIVING_SOURCE',
                    'SOURCE_RECEIVED',
                    'VALIDATING_SOURCE',
                    'SOURCE_VERIFIED',
                    'READY_FOR_PACKAGING'
                )
                OR (
                    f.status = 'INTAKE_FAILED'
                    AND (
                        f.consumer_target_id IS NULL
                        OR NOT EXISTS (
                            SELECT 1
                            FROM media_source_intakes c
                            WHERE c.consumer_target_id = f.consumer_target_id
                              AND c.status = 'PACKAGING_JOB_CREATED'
                              AND c.id <> f.id
                              AND COALESCE(c.completed_at, c.updated_at) > COALESCE(f.updated_at, f.created_at)
                              AND c.created_at >= f.created_at
                        )
                    )
                )
            )
              AND (
                (:hasEntryIds = true AND f.consumer_target_id IN (:entryIds))
                OR LOWER(COALESCE(f.original_filename, '')) LIKE LOWER(CONCAT('%', :q, '%'))
                OR LOWER(COALESCE(f.consumer_target_label, '')) LIKE LOWER(CONCAT('%', :q, '%'))
              )
            ORDER BY
              CASE
                WHEN f.status IN ('VALIDATING_SOURCE', 'SOURCE_VERIFIED', 'READY_FOR_PACKAGING') THEN 0
                WHEN f.status = 'INTAKE_FAILED' THEN 1
                ELSE 2
              END ASC,
              f.updated_at DESC,
              f.id DESC
            """, nativeQuery = true)
    List<MediaSourceIntakeJpaEntity> findOperationalAndUnresolvedIntakesMatchingSearch(
            @Param("hasEntryIds") boolean hasEntryIds,
            @Param("entryIds") Collection<String> entryIds,
            @Param("q") String query,
            Pageable pageable
    );

    @Query("""
            SELECT i FROM MediaSourceIntakeJpaEntity i
            WHERE i.status = com.universe.media.domain.MediaSourceIntakeStatus.PACKAGING_JOB_CREATED
              AND i.packagingJobId IS NULL
              AND COALESCE(i.completedAt, i.updatedAt) >= :since
            ORDER BY COALESCE(i.completedAt, i.updatedAt) DESC, i.id DESC
            """)
    List<MediaSourceIntakeJpaEntity> findRecentRelocationsWithoutJob(
            @Param("since") Instant since,
            Pageable pageable
    );

    @Query("""
            SELECT i FROM MediaSourceIntakeJpaEntity i
            WHERE i.status = com.universe.media.domain.MediaSourceIntakeStatus.PACKAGING_JOB_CREATED
              AND i.packagingJobId IS NULL
              AND COALESCE(i.completedAt, i.updatedAt) >= :since
              AND (
                  (:hasEntryIds = true AND i.consumerTargetId IN :entryIds)
                  OR LOWER(COALESCE(i.originalFilename, '')) LIKE LOWER(CONCAT('%', :q, '%'))
                  OR LOWER(COALESCE(i.consumerTargetLabel, '')) LIKE LOWER(CONCAT('%', :q, '%'))
              )
            ORDER BY COALESCE(i.completedAt, i.updatedAt) DESC, i.id DESC
            """)
    List<MediaSourceIntakeJpaEntity> findRecentRelocationsWithoutJobMatchingSearch(
            @Param("since") Instant since,
            @Param("hasEntryIds") boolean hasEntryIds,
            @Param("entryIds") Collection<String> entryIds,
            @Param("q") String query,
            Pageable pageable
    );

    @Query(value = """
            SELECT i.*
            FROM media_source_intakes i
            WHERE i.status IN ('PACKAGING_JOB_CREATED', 'CANCELLED')
               OR (
                i.status = 'INTAKE_FAILED'
                AND i.consumer_target_id IS NOT NULL
                AND EXISTS (
                    SELECT 1
                    FROM media_source_intakes c
                    WHERE c.consumer_target_id = i.consumer_target_id
                      AND c.status = 'PACKAGING_JOB_CREATED'
                      AND c.id <> i.id
                      AND COALESCE(c.completed_at, c.updated_at) > COALESCE(i.updated_at, i.created_at)
                      AND c.created_at >= i.created_at
                )
            )
            ORDER BY COALESCE(i.completed_at, i.updated_at) DESC, i.id DESC
            """, nativeQuery = true)
    List<MediaSourceIntakeJpaEntity> findRecentHistoryIntakes(Pageable pageable);

    List<MediaSourceIntakeJpaEntity> findByBatchIdOrderByCreatedAtAscIdAsc(String batchId);

    @Query("""
            SELECT i FROM MediaSourceIntakeJpaEntity i
            WHERE i.consumerTitleId = :titleId
            ORDER BY i.createdAt DESC, i.id DESC
            """)
    List<MediaSourceIntakeJpaEntity> findRecentByConsumerTitleId(
            @Param("titleId") String titleId,
            Pageable pageable
    );

    @Query("""
            SELECT i FROM MediaSourceIntakeJpaEntity i
            WHERE i.status IN :statuses
            ORDER BY i.updatedAt DESC, i.id DESC
            """)
    List<MediaSourceIntakeJpaEntity> findRecentByStatusIn(
            @Param("statuses") Collection<MediaSourceIntakeStatus> statuses,
            Pageable pageable
    );

    @Query("""
            SELECT i.id FROM MediaSourceIntakeJpaEntity i
            WHERE i.targetStorageRootId = :storageRootId
              AND (
                  i.status IN (
                      com.universe.media.domain.MediaSourceIntakeStatus.REQUEST_ACCEPTED,
                      com.universe.media.domain.MediaSourceIntakeStatus.SOURCE_RECEIVED
                  )
                  OR (
                      i.status IN (
                          com.universe.media.domain.MediaSourceIntakeStatus.VALIDATING_SOURCE,
                          com.universe.media.domain.MediaSourceIntakeStatus.SOURCE_VERIFIED,
                          com.universe.media.domain.MediaSourceIntakeStatus.READY_FOR_PACKAGING
                      )
                      AND (i.leaseExpiresAt IS NULL OR i.leaseExpiresAt <= :now)
                  )
              )
            ORDER BY i.createdAt ASC, i.id ASC
            """)
    List<String> findClaimableIntakeIdsForValidation(
            @Param("storageRootId") String storageRootId,
            @Param("now") Instant now,
            Pageable pageable
    );

    @Query("""
            SELECT i FROM MediaSourceIntakeJpaEntity i
            WHERE i.consumerTargetId = :consumerTargetId
              AND i.status IN (
                  com.universe.media.domain.MediaSourceIntakeStatus.REQUEST_ACCEPTED,
                  com.universe.media.domain.MediaSourceIntakeStatus.WAITING_FOR_TRANSFER,
                  com.universe.media.domain.MediaSourceIntakeStatus.RECEIVING_SOURCE,
                  com.universe.media.domain.MediaSourceIntakeStatus.SOURCE_RECEIVED,
                  com.universe.media.domain.MediaSourceIntakeStatus.VALIDATING_SOURCE,
                  com.universe.media.domain.MediaSourceIntakeStatus.SOURCE_VERIFIED,
                  com.universe.media.domain.MediaSourceIntakeStatus.READY_FOR_PACKAGING
              )
            ORDER BY i.createdAt ASC
            """)
    Optional<MediaSourceIntakeJpaEntity> findFirstActiveByConsumerTargetId(@Param("consumerTargetId") String consumerTargetId);

    @Query("""
            SELECT DISTINCT i.consumerTargetId FROM MediaSourceIntakeJpaEntity i
            WHERE i.consumerTitleId = :consumerTitleId
              AND i.consumerTargetId IS NOT NULL
              AND i.status IN (
                  com.universe.media.domain.MediaSourceIntakeStatus.REQUEST_ACCEPTED,
                  com.universe.media.domain.MediaSourceIntakeStatus.WAITING_FOR_TRANSFER,
                  com.universe.media.domain.MediaSourceIntakeStatus.RECEIVING_SOURCE,
                  com.universe.media.domain.MediaSourceIntakeStatus.SOURCE_RECEIVED,
                  com.universe.media.domain.MediaSourceIntakeStatus.VALIDATING_SOURCE,
                  com.universe.media.domain.MediaSourceIntakeStatus.SOURCE_VERIFIED,
                  com.universe.media.domain.MediaSourceIntakeStatus.READY_FOR_PACKAGING
              )
            """)
    List<String> findActiveConsumerTargetIdsByTitleId(@Param("consumerTitleId") String consumerTitleId);

    @Query("""
            SELECT i FROM MediaSourceIntakeJpaEntity i
            WHERE i.consumerTargetId IN :consumerTargetIds
              AND i.status = com.universe.media.domain.MediaSourceIntakeStatus.PACKAGING_JOB_CREATED
            ORDER BY COALESCE(i.completedAt, i.updatedAt) DESC, i.createdAt DESC, i.id DESC
            """)
    List<MediaSourceIntakeJpaEntity> findCompletedByConsumerTargetIdIn(
            @Param("consumerTargetIds") Collection<String> consumerTargetIds
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE MediaSourceIntakeJpaEntity i
            SET i.status = com.universe.media.domain.MediaSourceIntakeStatus.CANCELLED,
                i.failureCode = 'RESOLVED_BY_NEWER_INTAKE',
                i.failureReason = :reason,
                i.retryEligible = false,
                i.leaseOwner = null,
                i.leaseExpiresAt = null,
                i.completedAt = :now,
                i.updatedAt = CASE WHEN :now >= i.createdAt THEN :now ELSE i.createdAt END
            WHERE i.consumerTargetId = :consumerTargetId
              AND i.status = com.universe.media.domain.MediaSourceIntakeStatus.INTAKE_FAILED
              AND i.id <> :excludeIntakeId
            """)
    int markPriorFailedIntakesSuperseded(
            @Param("consumerTargetId") String consumerTargetId,
            @Param("excludeIntakeId") String excludeIntakeId,
            @Param("reason") String reason,
            @Param("now") Instant now
    );

    @Query("""
            SELECT COUNT(i) > 0 FROM MediaSourceIntakeJpaEntity i
            WHERE i.consumerTargetId = :consumerTargetId
              AND i.status IN (
                  com.universe.media.domain.MediaSourceIntakeStatus.REQUEST_ACCEPTED,
                  com.universe.media.domain.MediaSourceIntakeStatus.WAITING_FOR_TRANSFER,
                  com.universe.media.domain.MediaSourceIntakeStatus.RECEIVING_SOURCE,
                  com.universe.media.domain.MediaSourceIntakeStatus.SOURCE_RECEIVED,
                  com.universe.media.domain.MediaSourceIntakeStatus.VALIDATING_SOURCE,
                  com.universe.media.domain.MediaSourceIntakeStatus.SOURCE_VERIFIED,
                  com.universe.media.domain.MediaSourceIntakeStatus.READY_FOR_PACKAGING
              )
            """)
    boolean existsActiveByConsumerTargetId(@Param("consumerTargetId") String consumerTargetId);

    @Query("""
            SELECT i FROM MediaSourceIntakeJpaEntity i
            WHERE i.status IN (
                com.universe.media.domain.MediaSourceIntakeStatus.WAITING_FOR_TRANSFER,
                com.universe.media.domain.MediaSourceIntakeStatus.RECEIVING_SOURCE
            )
              AND i.uploadExpiresAt IS NOT NULL
              AND i.uploadExpiresAt <= :now
            ORDER BY i.uploadExpiresAt ASC
            """)
    List<MediaSourceIntakeJpaEntity> findExpiredIncompleteUploads(
            @Param("now") Instant now,
            Pageable pageable
    );
}
