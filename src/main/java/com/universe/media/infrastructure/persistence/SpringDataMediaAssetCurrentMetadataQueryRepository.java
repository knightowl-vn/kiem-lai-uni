package com.universe.media.infrastructure.persistence;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SpringDataMediaAssetCurrentMetadataQueryRepository
        extends Repository<MediaAssetJpaEntity, String> {

    interface MediaAssetCurrentPlaybackMetadataProjection {
        String getAssetId();
        String getMediaType();
        String getStatus();
        String getVisibility();
        int getCurrentVersionNumber();
        String getDeclaredCurrentVersionAssetId();
        Integer getDeclaredCurrentVersionNumber();
        String getDeclaredCurrentVersionMimeType();
        int getLocalFirstSource();
    }

    @Query(value = """
            select
                a.id as assetId,
                a.status as status,
                a.visibility as visibility,
                a.current_version_number as currentVersionNumber,
                v.asset_id as declaredCurrentVersionAssetId,
                v.version_number as declaredCurrentVersionNumber
            from media_assets a
            left join media_asset_versions v
                on v.asset_id = a.id
                and v.version_number = a.current_version_number
            where a.id = :assetId
            """, nativeQuery = true)
    Optional<MediaAssetCurrentMetadataProjection> findCurrentMetadata(
            @Param("assetId") String assetId
    );

    @Query(value = """
            select
                a.id as assetId,
                a.media_type as mediaType,
                a.status as status,
                a.visibility as visibility,
                a.current_version_number as currentVersionNumber,
                v.asset_id as declaredCurrentVersionAssetId,
                v.version_number as declaredCurrentVersionNumber,
                v.mime_type as declaredCurrentVersionMimeType,
                case when v.storage_provider_id = 'local-source' then 1 else 0 end as localFirstSource
            from media_assets a
            left join media_asset_versions v
                on v.asset_id = a.id
                and v.version_number = a.current_version_number
            where a.id in (:assetIds)
            """, nativeQuery = true)
    List<MediaAssetCurrentPlaybackMetadataProjection> findCurrentPlaybackMetadataByAssetIds(
            @Param("assetIds") Collection<String> assetIds
    );
}
