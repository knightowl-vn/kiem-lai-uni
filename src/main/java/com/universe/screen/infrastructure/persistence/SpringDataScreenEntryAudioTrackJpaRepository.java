package com.universe.screen.infrastructure.persistence;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface SpringDataScreenEntryAudioTrackJpaRepository extends JpaRepository<ScreenEntryAudioTrackJpaEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM ScreenEntryAudioTrackJpaEntity t WHERE t.id = :id")
    Optional<ScreenEntryAudioTrackJpaEntity> findByIdForUpdate(@Param("id") String id);

    @Query("SELECT t FROM ScreenEntryAudioTrackJpaEntity t WHERE t.screenEntryId = :entryId ORDER BY t.displayOrder ASC, t.createdAt ASC")
    List<ScreenEntryAudioTrackJpaEntity> findByScreenEntryId(@Param("entryId") String screenEntryId);

    Optional<ScreenEntryAudioTrackJpaEntity> findByScreenEntryIdAndAudioMediaAssetId(
            String screenEntryId,
            String audioMediaAssetId
    );

    boolean existsByAudioMediaAssetIdAndIdNotAndAccessModeAndPublicationStatusNot(
            String audioMediaAssetId,
            String excludeTrackId,
            String accessMode,
            String excludedPublicationStatus
    );

    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("""
            UPDATE ScreenEntryAudioTrackJpaEntity t
               SET t.isDefault = false
             WHERE t.screenEntryId = :entryId
               AND (:excludeId IS NULL OR t.id <> :excludeId)
               AND t.isDefault = true
            """)
    int clearDefaultForScreenEntry(@Param("entryId") String screenEntryId, @Param("excludeId") String excludeTrackId);
}
