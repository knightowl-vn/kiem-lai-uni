package com.universe.screen.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface SpringDataScreenEntryVideoReplacementJpaRepository
        extends JpaRepository<ScreenEntryVideoReplacementJpaEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ScreenEntryVideoReplacementJpaEntity r WHERE r.id = :id")
    Optional<ScreenEntryVideoReplacementJpaEntity> findByIdForUpdate(@Param("id") String id);

    Optional<ScreenEntryVideoReplacementJpaEntity> findByScreenEntryIdAndIdempotencyKey(
            String screenEntryId,
            String idempotencyKey
    );

    @Query("""
            SELECT r FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.screenEntryId = :entryId
               AND r.status IN ('STAGED', 'PACKAGING', 'READY_FOR_CUTOVER')
            """)
    Optional<ScreenEntryVideoReplacementJpaEntity> findActiveByScreenEntryId(@Param("entryId") String entryId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT r FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.screenEntryId = :entryId
               AND r.status IN ('STAGED', 'PACKAGING', 'READY_FOR_CUTOVER')
            """)
    Optional<ScreenEntryVideoReplacementJpaEntity> findActiveByScreenEntryIdForUpdate(@Param("entryId") String entryId);

    @Query(value = """
            SELECT * FROM screen_entry_video_replacements
             WHERE screen_entry_id IN (:entryIds)
               AND status IN ('STAGED', 'PACKAGING', 'READY_FOR_CUTOVER')
             ORDER BY id ASC
             FOR UPDATE
            """, nativeQuery = true)
    List<ScreenEntryVideoReplacementJpaEntity> findActiveByScreenEntryIdInOrderByIdAscForUpdate(
            @Param("entryIds") Collection<String> entryIds
    );

    @Query("""
            SELECT r FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.screenEntryId = :entryId
             ORDER BY r.updatedAt DESC, r.createdAt DESC, r.id DESC
            """)
    List<ScreenEntryVideoReplacementJpaEntity> findRecentByScreenEntryId(
            @Param("entryId") String entryId,
            Pageable pageable
    );

    Optional<ScreenEntryVideoReplacementJpaEntity> findByCandidateVideoMediaAssetId(String candidateVideoMediaAssetId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ScreenEntryVideoReplacementJpaEntity r WHERE r.candidateVideoMediaAssetId = :assetId")
    Optional<ScreenEntryVideoReplacementJpaEntity> findByCandidateVideoMediaAssetIdForUpdate(
            @Param("assetId") String candidateVideoMediaAssetId
    );

    @Query("""
            SELECT r FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.candidateOriginalAudioMediaAssetId = :audioAssetId
                OR r.candidateDubbedAudioMediaAssetId = :audioAssetId
            """)
    Optional<ScreenEntryVideoReplacementJpaEntity> findByCandidateAudioMediaAssetId(
            @Param("audioAssetId") String candidateAudioMediaAssetId
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT r FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.candidateOriginalAudioMediaAssetId = :audioAssetId
                OR r.candidateDubbedAudioMediaAssetId = :audioAssetId
            """)
    Optional<ScreenEntryVideoReplacementJpaEntity> findByCandidateAudioMediaAssetIdForUpdate(
            @Param("audioAssetId") String candidateAudioMediaAssetId
    );

    Optional<ScreenEntryVideoReplacementJpaEntity> findByPackagingJobId(String packagingJobId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM ScreenEntryVideoReplacementJpaEntity r WHERE r.packagingJobId = :jobId")
    Optional<ScreenEntryVideoReplacementJpaEntity> findByPackagingJobIdForUpdate(@Param("jobId") String packagingJobId);

    @Query("SELECT COALESCE(MAX(r.candidateGeneration), 0) FROM ScreenEntryVideoReplacementJpaEntity r WHERE r.screenEntryId = :entryId")
    long findMaxCandidateGenerationByScreenEntryId(@Param("entryId") String entryId);

    @Query("SELECT r FROM ScreenEntryVideoReplacementJpaEntity r WHERE r.candidateVideoMediaAssetId IN :assetIds")
    List<ScreenEntryVideoReplacementJpaEntity> findByCandidateVideoMediaAssetIdIn(@Param("assetIds") Collection<String> assetIds);

    @Query("SELECT r FROM ScreenEntryVideoReplacementJpaEntity r WHERE r.packagingJobId IN :jobIds")
    List<ScreenEntryVideoReplacementJpaEntity> findByPackagingJobIdIn(@Param("jobIds") Collection<String> jobIds);

    @Query("""
            SELECT r FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.status IN ('STAGED', 'PACKAGING', 'READY_FOR_CUTOVER')
             ORDER BY
               CASE
                 WHEN r.status = 'PACKAGING' THEN 0
                 WHEN r.status = 'READY_FOR_CUTOVER' THEN 1
                 ELSE 2
               END ASC,
               r.updatedAt DESC,
               r.id DESC
            """)
    List<ScreenEntryVideoReplacementJpaEntity> findActiveReplacements(Pageable pageable);

    @Query("""
            SELECT r FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.status IN ('STAGED', 'PACKAGING', 'READY_FOR_CUTOVER')
               AND (
                   (:hasEntryIds = true AND r.screenEntryId IN :entryIds)
                   OR LOWER(COALESCE(r.candidateVideoRelativePath, '')) LIKE LOWER(CONCAT('%', :q, '%'))
               )
             ORDER BY
               CASE
                 WHEN r.status = 'PACKAGING' THEN 0
                 WHEN r.status = 'READY_FOR_CUTOVER' THEN 1
                 ELSE 2
               END ASC,
               r.updatedAt DESC,
               r.id DESC
            """)
    List<ScreenEntryVideoReplacementJpaEntity> findActiveReplacementsMatchingSearch(
            @Param("hasEntryIds") boolean hasEntryIds,
            @Param("entryIds") Collection<String> entryIds,
            @Param("q") String query,
            Pageable pageable
    );

    @Query("""
            SELECT r FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.status = 'FAILED'
             ORDER BY r.updatedAt DESC, r.id DESC
            """)
    List<ScreenEntryVideoReplacementJpaEntity> findFailedReplacements(Pageable pageable);

    @Query("""
            SELECT r FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.status = 'FAILED'
               AND (
                   (:hasEntryIds = true AND r.screenEntryId IN :entryIds)
                   OR LOWER(COALESCE(r.candidateVideoRelativePath, '')) LIKE LOWER(CONCAT('%', :q, '%'))
               )
             ORDER BY r.updatedAt DESC, r.id DESC
            """)
    List<ScreenEntryVideoReplacementJpaEntity> findFailedReplacementsMatchingSearch(
            @Param("hasEntryIds") boolean hasEntryIds,
            @Param("entryIds") Collection<String> entryIds,
            @Param("q") String query,
            Pageable pageable
    );

    interface ReplacementAccountingProjection {
        String getId();
        String getStatus();
        String getPackagingJobId();
        java.time.Instant getCutoverAt();
    }

    @Query("""
            SELECT r.id AS id,
                   r.status AS status,
                   r.packagingJobId AS packagingJobId,
                   r.cutoverAt AS cutoverAt
              FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.status IN ('STAGED', 'PACKAGING', 'READY_FOR_CUTOVER', 'FAILED')
                OR (r.status = 'CUTOVER_COMMITTED' AND r.cutoverAt >= :since)
             ORDER BY r.updatedAt DESC, r.id DESC
            """)
    List<ReplacementAccountingProjection> findReplacementLinksForAccounting(
            @Param("since") java.time.Instant recentCutoverSince,
            Pageable pageable
    );

    @Query("""
            SELECT r FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.status IN ('CUTOVER_COMMITTED', 'FAILED', 'CANCELLED', 'SUPERSEDED')
             ORDER BY r.updatedAt DESC, r.id DESC
            """)
    List<ScreenEntryVideoReplacementJpaEntity> findRecentTerminalReplacements(Pageable pageable);

    @Query("SELECT r.status, COUNT(r) FROM ScreenEntryVideoReplacementJpaEntity r GROUP BY r.status")
    List<Object[]> countByStatus();

    @Query("""
            SELECT COUNT(r) FROM ScreenEntryVideoReplacementJpaEntity r
             WHERE r.status = 'CUTOVER_COMMITTED'
               AND r.cutoverAt >= :since
            """)
    long countCutoverCommittedSince(@Param("since") java.time.Instant since);
}
