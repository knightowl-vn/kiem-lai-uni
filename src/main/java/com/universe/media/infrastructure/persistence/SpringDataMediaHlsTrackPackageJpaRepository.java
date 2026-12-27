package com.universe.media.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface SpringDataMediaHlsTrackPackageJpaRepository extends JpaRepository<MediaHlsTrackPackageJpaEntity, String> {

    /**
     * Lightweight read-only projection excluding {@code MEDIUMTEXT artifacts_manifest_json}
     * for hot playback, readiness, and Admin status paths (AUD-16A).
     */
    interface MediaHlsTrackPackageMetadataProjection {
        String getId();
        String getAssetId();
        String getSourceVersionId();
        int getSourceVersionNumber();
        String getPackageUuid();
        String getPackageMode();
        String getStorageDestination();
        String getStorageProviderId();
        String getStorageBucketName();
        String getBasePrefix();
        String getEntryManifestKey();
        String getEntryManifestSha256();
        String getTargetVideoPackageId();
        int getSegmentDurationSeconds();
        String getEncodingProfile();
        String getEffectiveX264Preset();
        String getStorageLayout();
        Double getDurationSeconds();
        Integer getSampleRateHz();
        Integer getChannels();
        String getRenditionsJson();
        Long getTotalSizeBytes();
        Integer getObjectCount();
        String getStatus();
        Instant getCreatedAt();
        Instant getVerifiedAt();
        Instant getReadyAt();
        long getPersistenceVersion();
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM MediaHlsTrackPackageJpaEntity p WHERE p.id = :id")
    Optional<MediaHlsTrackPackageJpaEntity> findByIdForUpdate(@Param("id") String id);

    @Query("""
            SELECT p.id AS id,
                   p.assetId AS assetId,
                   p.sourceVersionId AS sourceVersionId,
                   p.sourceVersionNumber AS sourceVersionNumber,
                   p.packageUuid AS packageUuid,
                   p.packageMode AS packageMode,
                   p.storageDestination AS storageDestination,
                   p.storageProviderId AS storageProviderId,
                   p.storageBucketName AS storageBucketName,
                   p.basePrefix AS basePrefix,
                   p.entryManifestKey AS entryManifestKey,
                   p.entryManifestSha256 AS entryManifestSha256,
                   p.targetVideoPackageId AS targetVideoPackageId,
                   p.segmentDurationSeconds AS segmentDurationSeconds,
                   p.encodingProfile AS encodingProfile,
                   p.effectiveX264Preset AS effectiveX264Preset,
                   p.storageLayout AS storageLayout,
                   p.durationSeconds AS durationSeconds,
                   p.sampleRateHz AS sampleRateHz,
                   p.channels AS channels,
                   p.renditionsJson AS renditionsJson,
                   p.totalSizeBytes AS totalSizeBytes,
                   p.objectCount AS objectCount,
                   p.status AS status,
                   p.createdAt AS createdAt,
                   p.verifiedAt AS verifiedAt,
                   p.readyAt AS readyAt,
                   p.persistenceVersion AS persistenceVersion
              FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.assetId = :assetId
               AND p.sourceVersionNumber = :sourceVersionNumber
               AND p.packageMode = :packageMode
               AND p.storageDestination = :destination
               AND p.status = 'READY'
             ORDER BY p.readyAt DESC, p.id ASC
            """)
    List<MediaHlsTrackPackageMetadataProjection> findReadyPackageMetadata(
            @Param("assetId") String assetId,
            @Param("sourceVersionNumber") int sourceVersionNumber,
            @Param("packageMode") String packageMode,
            @Param("destination") String destination
    );

    @Query("""
            SELECT p.id AS id,
                   p.assetId AS assetId,
                   p.sourceVersionId AS sourceVersionId,
                   p.sourceVersionNumber AS sourceVersionNumber,
                   p.packageUuid AS packageUuid,
                   p.packageMode AS packageMode,
                   p.storageDestination AS storageDestination,
                   p.storageProviderId AS storageProviderId,
                   p.storageBucketName AS storageBucketName,
                   p.basePrefix AS basePrefix,
                   p.entryManifestKey AS entryManifestKey,
                   p.entryManifestSha256 AS entryManifestSha256,
                   p.targetVideoPackageId AS targetVideoPackageId,
                   p.segmentDurationSeconds AS segmentDurationSeconds,
                   p.encodingProfile AS encodingProfile,
                   p.effectiveX264Preset AS effectiveX264Preset,
                   p.storageLayout AS storageLayout,
                   p.durationSeconds AS durationSeconds,
                   p.sampleRateHz AS sampleRateHz,
                   p.channels AS channels,
                   p.renditionsJson AS renditionsJson,
                   p.totalSizeBytes AS totalSizeBytes,
                   p.objectCount AS objectCount,
                   p.status AS status,
                   p.createdAt AS createdAt,
                   p.verifiedAt AS verifiedAt,
                   p.readyAt AS readyAt,
                   p.persistenceVersion AS persistenceVersion
              FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.assetId IN :assetIds
               AND p.packageMode = :packageMode
               AND p.storageDestination = :destination
               AND p.status = 'READY'
             ORDER BY p.readyAt DESC, p.id ASC
            """)
    List<MediaHlsTrackPackageMetadataProjection> findReadyPackageMetadataByAssetIds(
            @Param("assetIds") java.util.Collection<String> assetIds,
            @Param("packageMode") String packageMode,
            @Param("destination") String destination
    );

    @Query("""
            SELECT p FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.assetId = :assetId
               AND p.packageMode = :packageMode
               AND p.storageDestination = :destination
               AND p.status = 'READY'
             ORDER BY p.sourceVersionNumber DESC, p.readyAt DESC
            """)
    List<MediaHlsTrackPackageJpaEntity> findReadyPackages(
            @Param("assetId") String assetId,
            @Param("packageMode") String packageMode,
            @Param("destination") String destination
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT p FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.assetId = :assetId
               AND p.sourceVersionNumber = :sourceVersionNumber
               AND p.packageMode = :packageMode
               AND p.storageDestination = :destination
               AND p.status = 'READY'
             ORDER BY p.id ASC
            """)
    List<MediaHlsTrackPackageJpaEntity> findReadyPackagesForUpdate(
            @Param("assetId") String assetId,
            @Param("sourceVersionNumber") int sourceVersionNumber,
            @Param("packageMode") String packageMode,
            @Param("destination") String destination
    );

    Optional<MediaHlsTrackPackageJpaEntity> findByPackageUuid(String packageUuid);

    boolean existsByAssetId(String assetId);

    @Query("""
            SELECT COUNT(a) > 0 FROM MediaHlsTrackPackageJpaEntity a
             WHERE a.targetVideoPackageId IN (
                 SELECT v.id FROM MediaHlsTrackPackageJpaEntity v WHERE v.assetId = :videoAssetId
             )
            """)
    boolean existsAudioPackageTargetingVideoAsset(@Param("videoAssetId") String videoAssetId);

    boolean existsByTargetVideoPackageIdAndPackageModeAndStatus(
            String targetVideoPackageId,
            String packageMode,
            String status
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT p FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.targetVideoPackageId = :targetVideoPackageId
               AND p.packageMode = 'AUDIO_ONLY'
               AND p.status = 'READY'
             ORDER BY p.id ASC
            """)
    List<MediaHlsTrackPackageJpaEntity> findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(
            @Param("targetVideoPackageId") String targetVideoPackageId
    );

    @Query("""
            SELECT p FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.targetVideoPackageId = :targetVideoPackageId
               AND p.packageMode = 'AUDIO_ONLY'
               AND p.status = 'READY'
             ORDER BY p.id ASC
            """)
    List<MediaHlsTrackPackageJpaEntity> findReadyAudioPackagesTargetingVideoPackageOrderByIdAsc(
            @Param("targetVideoPackageId") String targetVideoPackageId
    );

    @Query("""
            SELECT p FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.targetVideoPackageId = :targetVideoPackageId
               AND p.packageMode = 'AUDIO_ONLY'
               AND p.status = 'PROCESSING'
             ORDER BY p.id ASC
            """)
    List<MediaHlsTrackPackageJpaEntity> findProcessingAudioPackagesTargetingVideoPackageOrderByIdAsc(
            @Param("targetVideoPackageId") String targetVideoPackageId
    );

    @Query("""
            SELECT p FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.assetId = :assetId
               AND p.sourceVersionId = :sourceVersionId
               AND p.packageMode = :packageMode
               AND p.storageDestination = :destination
               AND p.status = 'PROCESSING'
             ORDER BY p.createdAt DESC, p.id ASC
            """)
    List<MediaHlsTrackPackageJpaEntity> findProcessingPackagesByAssetAndSourceVersion(
            @Param("assetId") String assetId,
            @Param("sourceVersionId") String sourceVersionId,
            @Param("packageMode") String packageMode,
            @Param("destination") String destination
    );

    @Query("""
            SELECT p FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.assetId = :assetId
               AND p.sourceVersionId = :sourceVersionId
               AND p.packageMode = 'VIDEO_ONLY'
               AND p.storageDestination = 'PUBLIC_HLS'
               AND p.status = 'SUPERSEDED'
             ORDER BY p.supersededAt DESC, p.id ASC
            """)
    List<MediaHlsTrackPackageJpaEntity> findSupersededVideoPackagesByAssetAndSourceVersion(
            @Param("assetId") String assetId,
            @Param("sourceVersionId") String sourceVersionId
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM MediaHlsTrackPackageJpaEntity p WHERE p.assetId = :assetId ORDER BY p.id ASC")
    List<MediaHlsTrackPackageJpaEntity> findByAssetIdForUpdateOrderByIdAsc(@Param("assetId") String assetId);

    boolean existsByAssetIdAndPackageModeAndStorageDestinationAndStatusIn(
            String assetId,
            String packageMode,
            String storageDestination,
            java.util.Collection<String> statuses
    );

    interface TrackPackageModeStorageAggregate {
        String getPackageMode();
        Long getExclusiveBytes();
        Long getSharedRefBytes();
        long getUnknownSizeCount();
    }

    interface TrackPackageRetentionProjection {
        String getId();
        String getStatus();
        Instant getSupersededAt();
        Instant getPurgeAfter();
    }

    @Query("""
            SELECT p.id AS id,
                   p.status AS status,
                   p.supersededAt AS supersededAt,
                   p.purgeAfter AS purgeAfter
              FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.id = :packageId
            """)
    Optional<TrackPackageRetentionProjection> findRetentionMetadataById(@Param("packageId") String packageId);

    @Query("""
            SELECT p.packageMode AS packageMode,
                   COALESCE(SUM(CASE WHEN NOT EXISTS (
                       SELECT 1 FROM MediaHlsPackageRenditionRefJpaEntity ref
                        WHERE ref.packageId = p.id
                   ) THEN COALESCE(p.totalSizeBytes, 0) ELSE 0 END), 0) AS exclusiveBytes,
                   COALESCE(SUM(CASE WHEN EXISTS (
                       SELECT 1 FROM MediaHlsPackageRenditionRefJpaEntity ref
                        WHERE ref.packageId = p.id
                   ) THEN COALESCE(p.totalSizeBytes, 0) ELSE 0 END), 0) AS sharedRefBytes,
                   SUM(CASE WHEN p.totalSizeBytes IS NULL THEN 1 ELSE 0 END) AS unknownSizeCount
              FROM MediaHlsTrackPackageJpaEntity p
             WHERE p.assetId = :assetId
               AND p.status <> 'PURGED'
             GROUP BY p.packageMode
            """)
    List<TrackPackageModeStorageAggregate> summarizeNonPurgedBytesByAssetIdGroupedByMode(
            @Param("assetId") String assetId
    );
}
