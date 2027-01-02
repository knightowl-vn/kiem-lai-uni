package com.universe.media.infrastructure.persistence;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SpringDataMediaAssetVersionJpaRepository
        extends JpaRepository<MediaAssetVersionJpaEntity, String> {

    @Query("SELECT v.id, v.originalFilename FROM MediaAssetVersionJpaEntity v WHERE v.id IN :ids")
    List<Object[]> findOriginalFilenamesByIdIn(@Param("ids") Collection<String> ids);

    Optional<MediaAssetVersionJpaEntity> findByAssetIdAndVersionNumber(
            String assetId,
            int versionNumber
    );

    boolean existsByStorageProviderIdAndStorageKey(
            String storageProviderId,
            String storageKey
    );

    List<MediaAssetVersionJpaEntity> findByContentHash(
            String contentHash
    );

    List<MediaAssetVersionJpaEntity> findByAssetId(
            String assetId
    );

    void deleteByAssetId(
            String assetId
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            UPDATE MediaAssetVersionJpaEntity v
            SET v.sourceStorageRootId = :newStorageRootId,
                v.storageKey = :newStorageKey
            WHERE v.id = :versionId
              AND v.assetId = :assetId
              AND v.versionNumber = :versionNumber
              AND v.storageProviderId = :expectedProviderId
              AND v.contentHash = :expectedContentHash
              AND v.sizeBytes = :expectedSizeBytes
            """)
    int relocateVerifiedLocalSourceLocation(
            @Param("versionId") String versionId,
            @Param("assetId") String assetId,
            @Param("versionNumber") int versionNumber,
            @Param("expectedProviderId") String expectedProviderId,
            @Param("expectedContentHash") String expectedContentHash,
            @Param("expectedSizeBytes") long expectedSizeBytes,
            @Param("newStorageRootId") String newStorageRootId,
            @Param("newStorageKey") String newStorageKey
    );
}
