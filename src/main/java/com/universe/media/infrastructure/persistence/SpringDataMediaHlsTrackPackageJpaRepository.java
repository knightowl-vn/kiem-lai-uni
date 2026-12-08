package com.universe.media.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface SpringDataMediaHlsTrackPackageJpaRepository extends JpaRepository<MediaHlsTrackPackageJpaEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM MediaHlsTrackPackageJpaEntity p WHERE p.id = :id")
    Optional<MediaHlsTrackPackageJpaEntity> findByIdForUpdate(@Param("id") String id);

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

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT p FROM MediaHlsTrackPackageJpaEntity p WHERE p.assetId = :assetId ORDER BY p.id ASC")
    List<MediaHlsTrackPackageJpaEntity> findByAssetIdForUpdateOrderByIdAsc(@Param("assetId") String assetId);

    boolean existsByAssetIdAndPackageModeAndStorageDestinationAndStatusIn(
            String assetId,
            String packageMode,
            String storageDestination,
            java.util.Collection<String> statuses
    );
}
