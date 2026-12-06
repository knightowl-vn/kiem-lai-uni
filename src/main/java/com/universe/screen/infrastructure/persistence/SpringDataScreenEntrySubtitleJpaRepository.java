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
public interface SpringDataScreenEntrySubtitleJpaRepository extends JpaRepository<ScreenEntrySubtitleJpaEntity, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM ScreenEntrySubtitleJpaEntity s WHERE s.id = :id")
    Optional<ScreenEntrySubtitleJpaEntity> findByIdForUpdate(@Param("id") String id);

    @Query("SELECT s FROM ScreenEntrySubtitleJpaEntity s WHERE s.screenEntryId = :entryId ORDER BY s.displayOrder ASC, s.createdAt ASC")
    List<ScreenEntrySubtitleJpaEntity> findByScreenEntryId(@Param("entryId") String screenEntryId);

    Optional<ScreenEntrySubtitleJpaEntity> findByScreenEntryIdAndSubtitleMediaAssetId(
            String screenEntryId,
            String subtitleMediaAssetId
    );

    @Query(value = "SELECT id FROM screen_entry_subtitles WHERE subtitle_media_asset_id = :subtitleMediaAssetId ORDER BY id ASC FOR UPDATE", nativeQuery = true)
    List<String> findSubtitleIdsBySubtitleMediaAssetIdForUpdate(@Param("subtitleMediaAssetId") String subtitleMediaAssetId);

    @Query(value = "SELECT id FROM screen_entry_subtitles WHERE subtitle_media_asset_id = :subtitleMediaAssetId ORDER BY id ASC", nativeQuery = true)
    List<String> findSubtitleIdsBySubtitleMediaAssetId(@Param("subtitleMediaAssetId") String subtitleMediaAssetId);

    @Modifying(flushAutomatically = true, clearAutomatically = false)
    @Query("""
            UPDATE ScreenEntrySubtitleJpaEntity s
               SET s.isDefault = false
             WHERE s.screenEntryId = :entryId
               AND (:excludeId IS NULL OR s.id <> :excludeId)
               AND s.isDefault = true
            """)
    int clearDefaultForScreenEntry(@Param("entryId") String screenEntryId, @Param("excludeId") String excludeSubtitleId);
}
