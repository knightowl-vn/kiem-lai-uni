package com.universe.media.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface SpringDataMediaHlsVideoRenditionJpaRepository
        extends JpaRepository<MediaHlsVideoRenditionJpaEntity, String> {

    /**
     * Lightweight read-only projection excluding {@code MEDIUMTEXT objects_manifest_json}
     * for candidate discovery and compatibility checks.
     */
    interface RenditionMetadataProjection {
        String getId();
        String getRenditionUuid();
        String getAssetId();
        String getSourceVersionId();
        int getSourceVersionNumber();
        String getSourceContentSha256();
        String getQualityTier();
        String getEncodingProfile();
        String getEffectiveX264Preset();
        int getEffectiveSegmentDurationSeconds();
        String getVisibilityScope();
        String getStorageProviderId();
        String getStorageBucketName();
        String getRenditionPrefix();
        String getPlaylistKey();
        String getInitSegmentKey();
        String getInitSegmentSha256();
        String getActualCodecString();
        Integer getActualWidth();
        Integer getActualHeight();
        Double getActualFrameRate();
        String getActualH264Profile();
        String getActualH264Level();
        Integer getVerifiedMaxRefFrames();
        String getBitstreamProvenance();
        String getColorMetadataJson();
        Integer getSegmentCount();
        Double getDurationSeconds();
        String getSegmentTimelineDigestSha256();
        String getInventoryDigestSha256();
        Long getPeakBitrateBps();
        Long getAverageBitrateBps();
        Long getTotalSizeBytes();
        Integer getObjectCount();
        String getStatus();
        String getAttemptFenceToken();
        String getDeletionFenceToken();
        Instant getDeletionReservedAt();
        Instant getDeletionClaimExpiresAt();
        Instant getVerifiedAt();
        Instant getPurgedAt();
        String getLastFailureReason();
        Instant getCreatedAt();
        Instant getUpdatedAt();
        long getPersistenceVersion();
    }

    interface RenditionStatusStorageAggregate {
        String getStatus();
        long getRenditionCount();
        Long getTotalBytes();
        long getUnknownSizeCount();
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM MediaHlsVideoRenditionJpaEntity r WHERE r.id = :id")
    Optional<MediaHlsVideoRenditionJpaEntity> findByIdForUpdate(@Param("id") String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM MediaHlsVideoRenditionJpaEntity r WHERE r.id IN :ids ORDER BY r.id ASC")
    List<MediaHlsVideoRenditionJpaEntity> findByIdsForUpdateOrderByIdAsc(@Param("ids") Collection<String> ids);

    @Query("""
            SELECT r.id AS id,
                   r.renditionUuid AS renditionUuid,
                   r.assetId AS assetId,
                   r.sourceVersionId AS sourceVersionId,
                   r.sourceVersionNumber AS sourceVersionNumber,
                   r.sourceContentSha256 AS sourceContentSha256,
                   r.qualityTier AS qualityTier,
                   r.encodingProfile AS encodingProfile,
                   r.effectiveX264Preset AS effectiveX264Preset,
                   r.effectiveSegmentDurationSeconds AS effectiveSegmentDurationSeconds,
                   r.visibilityScope AS visibilityScope,
                   r.storageProviderId AS storageProviderId,
                   r.storageBucketName AS storageBucketName,
                   r.renditionPrefix AS renditionPrefix,
                   r.playlistKey AS playlistKey,
                   r.initSegmentKey AS initSegmentKey,
                   r.initSegmentSha256 AS initSegmentSha256,
                   r.actualCodecString AS actualCodecString,
                   r.actualWidth AS actualWidth,
                   r.actualHeight AS actualHeight,
                   r.actualFrameRate AS actualFrameRate,
                   r.actualH264Profile AS actualH264Profile,
                   r.actualH264Level AS actualH264Level,
                   r.verifiedMaxRefFrames AS verifiedMaxRefFrames,
                   r.bitstreamProvenance AS bitstreamProvenance,
                   r.colorMetadataJson AS colorMetadataJson,
                   r.segmentCount AS segmentCount,
                   r.durationSeconds AS durationSeconds,
                   r.segmentTimelineDigestSha256 AS segmentTimelineDigestSha256,
                   r.inventoryDigestSha256 AS inventoryDigestSha256,
                   r.peakBitrateBps AS peakBitrateBps,
                   r.averageBitrateBps AS averageBitrateBps,
                   r.totalSizeBytes AS totalSizeBytes,
                   r.objectCount AS objectCount,
                   r.status AS status,
                   r.attemptFenceToken AS attemptFenceToken,
                   r.deletionFenceToken AS deletionFenceToken,
                   r.deletionReservedAt AS deletionReservedAt,
                   r.deletionClaimExpiresAt AS deletionClaimExpiresAt,
                   r.verifiedAt AS verifiedAt,
                   r.purgedAt AS purgedAt,
                   r.lastFailureReason AS lastFailureReason,
                   r.createdAt AS createdAt,
                   r.updatedAt AS updatedAt,
                   r.persistenceVersion AS persistenceVersion
              FROM MediaHlsVideoRenditionJpaEntity r
             WHERE r.assetId = :assetId
               AND r.sourceVersionId = :sourceVersionId
               AND r.status = 'VERIFIED_AVAILABLE'
             ORDER BY r.verifiedAt DESC, r.id ASC
            """)
    List<RenditionMetadataProjection> findVerifiedMetadataByAssetAndSourceVersion(
            @Param("assetId") String assetId,
            @Param("sourceVersionId") String sourceVersionId
    );

    boolean existsByAssetId(String assetId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM MediaHlsVideoRenditionJpaEntity r WHERE r.assetId = :assetId ORDER BY r.id ASC")
    List<MediaHlsVideoRenditionJpaEntity> findByAssetIdForUpdateOrderByIdAsc(
            @Param("assetId") String assetId,
            Pageable pageable
    );

    boolean existsBySourceVersionId(String sourceVersionId);

    @Query("""
            SELECT r.status AS status,
                   COUNT(r.id) AS renditionCount,
                   COALESCE(SUM(r.totalSizeBytes), 0) AS totalBytes,
                   SUM(CASE WHEN r.totalSizeBytes IS NULL THEN 1 ELSE 0 END) AS unknownSizeCount
              FROM MediaHlsVideoRenditionJpaEntity r
             WHERE r.assetId = :assetId
             GROUP BY r.status
            """)
    List<RenditionStatusStorageAggregate> summarizeByAssetIdGroupedByStatus(@Param("assetId") String assetId);

    @Query("""
            SELECT COALESCE(SUM(r.totalSizeBytes), 0)
              FROM MediaHlsVideoRenditionJpaEntity r
             WHERE r.assetId = :assetId
               AND r.status = 'VERIFIED_AVAILABLE'
               AND EXISTS (
                   SELECT 1 FROM MediaHlsPackageRenditionRefJpaEntity ref
                    WHERE ref.renditionId = r.id
                      AND ref.refRole = 'ROLLBACK_RETAINED'
               )
               AND NOT EXISTS (
                   SELECT 1 FROM MediaHlsPackageRenditionRefJpaEntity activeRef
                    WHERE activeRef.renditionId = r.id
                      AND activeRef.refRole IN ('ACTIVE_PACKAGE', 'IN_PROGRESS_PUBLICATION')
               )
            """)
    Long sumRollbackOnlyUniqueRenditionBytesByAssetId(@Param("assetId") String assetId);
}
