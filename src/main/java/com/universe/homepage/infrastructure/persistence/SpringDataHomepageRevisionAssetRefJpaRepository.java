package com.universe.homepage.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface SpringDataHomepageRevisionAssetRefJpaRepository
        extends JpaRepository<HomepageRevisionAssetRefJpaEntity, HomepageRevisionAssetRefId> {

    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("DELETE FROM HomepageRevisionAssetRefJpaEntity r WHERE r.id.revisionId = :revisionId")
    void deleteByRevisionId(@Param("revisionId") String revisionId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM HomepageRevisionAssetRefJpaEntity r WHERE r.mediaAssetId = :mediaAssetId ORDER BY r.id.revisionId ASC, r.id.sceneKey ASC, r.id.slotKey ASC")
    List<HomepageRevisionAssetRefJpaEntity> findByMediaAssetIdForUpdate(@Param("mediaAssetId") String mediaAssetId);

    @Query("SELECT r FROM HomepageRevisionAssetRefJpaEntity r WHERE r.mediaAssetId = :mediaAssetId ORDER BY r.id.revisionId ASC, r.id.sceneKey ASC, r.id.slotKey ASC")
    List<HomepageRevisionAssetRefJpaEntity> findByMediaAssetId(@Param("mediaAssetId") String mediaAssetId);
}
