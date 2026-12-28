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
}
