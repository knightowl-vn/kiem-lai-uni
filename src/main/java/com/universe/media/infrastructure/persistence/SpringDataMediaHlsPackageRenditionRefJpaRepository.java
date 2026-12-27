package com.universe.media.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface SpringDataMediaHlsPackageRenditionRefJpaRepository
        extends JpaRepository<MediaHlsPackageRenditionRefJpaEntity, String> {

    interface RefRoleAggregate {
        String getRefRole();
        long getRefCount();
        Long getLogicalBytes();
    }

    List<MediaHlsPackageRenditionRefJpaEntity> findByPackageIdOrderBySortOrderAsc(String packageId);

    List<MediaHlsPackageRenditionRefJpaEntity> findByPackageIdInOrderByPackageIdAscSortOrderAsc(java.util.Collection<String> packageIds);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM MediaHlsPackageRenditionRefJpaEntity r WHERE r.packageId = :packageId ORDER BY r.sortOrder ASC, r.id ASC")
    List<MediaHlsPackageRenditionRefJpaEntity> findByPackageIdForUpdateOrderBySortOrderAsc(@Param("packageId") String packageId);

    List<MediaHlsPackageRenditionRefJpaEntity> findByRenditionIdOrderByCreatedAtAsc(String renditionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM MediaHlsPackageRenditionRefJpaEntity r WHERE r.renditionId = :renditionId ORDER BY r.id ASC")
    List<MediaHlsPackageRenditionRefJpaEntity> findByRenditionIdForUpdateOrderByIdAsc(@Param("renditionId") String renditionId);

    long countByRenditionId(String renditionId);

    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE MediaHlsPackageRenditionRefJpaEntity r
               SET r.refRole = :newRole,
                   r.reservationToken = :newReservationToken
             WHERE r.packageId = :packageId
            """)
    int updateRoleForPackage(
            @Param("packageId") String packageId,
            @Param("newRole") String newRole,
            @Param("newReservationToken") String newReservationToken
    );

    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM MediaHlsPackageRenditionRefJpaEntity r WHERE r.packageId = :packageId")
    int deleteByPackageId(@Param("packageId") String packageId);

    @Modifying(flushAutomatically = true)
    @Query("DELETE FROM MediaHlsPackageRenditionRefJpaEntity r WHERE r.packageId = :packageId AND r.renditionId = :renditionId")
    int deleteByPackageIdAndRenditionId(
            @Param("packageId") String packageId,
            @Param("renditionId") String renditionId
    );

    @Query("""
            SELECT ref.refRole AS refRole,
                   COUNT(ref.id) AS refCount,
                   COALESCE(SUM(r.totalSizeBytes), 0) AS logicalBytes
              FROM MediaHlsPackageRenditionRefJpaEntity ref
              JOIN MediaHlsVideoRenditionJpaEntity r ON r.id = ref.renditionId
             WHERE ref.assetId = :assetId
             GROUP BY ref.refRole
            """)
    List<RefRoleAggregate> summarizeRefLogicalStorageByAssetId(@Param("assetId") String assetId);
}
