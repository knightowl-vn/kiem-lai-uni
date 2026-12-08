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

    @Query(value = """
            SELECT id, audio_media_asset_id, access_mode, publication_status
            FROM screen_entry_audio_tracks
            WHERE id = :id
            LOCK IN SHARE MODE
            """, nativeQuery = true)
    List<Object[]> findCurrentReadStateByIdForShare(@Param("id") String id);

    @Query("SELECT t FROM ScreenEntryAudioTrackJpaEntity t WHERE t.screenEntryId = :entryId ORDER BY t.displayOrder ASC, t.createdAt ASC")
    List<ScreenEntryAudioTrackJpaEntity> findByScreenEntryId(@Param("entryId") String screenEntryId);

    @Query(value = "SELECT * FROM screen_entry_audio_tracks WHERE screen_entry_id = :entryId ORDER BY id ASC FOR UPDATE", nativeQuery = true)
    List<ScreenEntryAudioTrackJpaEntity> findByScreenEntryIdOrderByIdAscForUpdate(@Param("entryId") String screenEntryId);

    @Query(value = "SELECT * FROM screen_entry_audio_tracks WHERE screen_entry_id = :entryId ORDER BY id ASC LOCK IN SHARE MODE", nativeQuery = true)
    List<ScreenEntryAudioTrackJpaEntity> findByScreenEntryIdOrderByIdAscForShare(@Param("entryId") String screenEntryId);

    @Query("SELECT t FROM ScreenEntryAudioTrackJpaEntity t WHERE t.screenEntryId IN :entryIds ORDER BY t.screenEntryId ASC, t.displayOrder ASC, t.createdAt ASC")
    List<ScreenEntryAudioTrackJpaEntity> findByScreenEntryIdIn(@Param("entryIds") java.util.Collection<String> entryIds);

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

    @Query(value = "SELECT id FROM screen_entry_audio_tracks WHERE audio_media_asset_id = :audioMediaAssetId ORDER BY id ASC FOR UPDATE", nativeQuery = true)
    List<String> findTrackIdsByAudioMediaAssetIdForUpdate(@Param("audioMediaAssetId") String audioMediaAssetId);

    @Query(value = "SELECT * FROM screen_entry_audio_tracks WHERE audio_media_asset_id = :audioMediaAssetId ORDER BY id ASC FOR UPDATE", nativeQuery = true)
    List<ScreenEntryAudioTrackJpaEntity> findByAudioMediaAssetIdOrderByIdAscForUpdate(@Param("audioMediaAssetId") String audioMediaAssetId);

    @Query(value = "SELECT id FROM screen_entry_audio_tracks WHERE audio_media_asset_id = :audioMediaAssetId ORDER BY id ASC", nativeQuery = true)
    List<String> findTrackIdsByAudioMediaAssetId(@Param("audioMediaAssetId") String audioMediaAssetId);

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
