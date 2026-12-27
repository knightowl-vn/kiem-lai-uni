package com.universe.media.application.ports.storage;

import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Application persistence port for immutable HLS video renditions ({@code media_hls_video_renditions})
 * and package-to-rendition ownership references ({@code media_hls_package_rendition_refs}).
 *
 * <p><strong>Lock Order Contract:</strong> Write transactions MUST acquire locks strictly in
 * Global Lock Order: {@code MediaAsset (FOR UPDATE) -> MediaHlsTrackPackage (FOR UPDATE, if applicable)
 * -> MediaHlsVideoRendition (FOR UPDATE, ordered by id ASC)}.
 */
public interface MediaHlsVideoRenditionPort {

    MediaHlsVideoRendition save(MediaHlsVideoRendition rendition);

    Optional<MediaHlsVideoRendition> findById(UUID renditionId);

    Optional<MediaHlsVideoRendition> findByIdForUpdate(UUID renditionId);

    /**
     * Locking lookup for multiple renditions ordered deterministically by {@code id ASC}
     * to prevent lock-order inversion deadlocks during multi-rendition package attachment.
     */
    List<MediaHlsVideoRendition> findByIdsForUpdateOrderByIdAsc(List<UUID> renditionIds);

    /**
     * Lightweight read of verified renditions for an exact {@code (assetId, sourceVersionId)},
     * excluding large {@code MEDIUMTEXT objects_manifest_json} payloads.
     */
    List<MediaHlsVideoRendition> findVerifiedByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId);

    boolean existsByAssetId(UUID assetId);

    /**
     * Authoritative InnoDB current-read locking check ({@code SELECT ... LIMIT 1 FOR UPDATE})
     * used inside write transactions (e.g., metadata purge) so a stale {@code REPEATABLE READ}
     * snapshot can never overlook a concurrently persisted rendition.
     */
    boolean existsByAssetIdForUpdate(UUID assetId);

    boolean existsBySourceVersionId(UUID sourceVersionId);

    MediaHlsPackageRenditionRef saveRef(MediaHlsPackageRenditionRef ref);

    List<MediaHlsPackageRenditionRef> findRefsByPackageIdOrderBySortOrderAsc(UUID packageId);

    /**
     * Batch read of rendition references for multiple package IDs (eliminates per-superseded-package
     * N+1 queries during Admin status polling, F-14).
     */
    default java.util.Map<UUID, List<MediaHlsPackageRenditionRef>> findRefsByPackageIdsOrderBySortOrderAsc(
            java.util.Collection<UUID> packageIds
    ) {
        if (packageIds == null || packageIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<UUID, List<MediaHlsPackageRenditionRef>> out = new java.util.LinkedHashMap<>();
        for (UUID pid : packageIds) {
            if (pid != null) {
                out.put(pid, findRefsByPackageIdOrderBySortOrderAsc(pid));
            }
        }
        return out;
    }

    /**
     * Authoritative InnoDB current-read locking query ({@code FOR UPDATE}) for all references owned
     * by {@code packageId}, ordered deterministically by {@code sortOrder ASC, id ASC}.
     */
    List<MediaHlsPackageRenditionRef> findRefsByPackageIdForUpdateOrderBySortOrderAsc(UUID packageId);

    List<MediaHlsPackageRenditionRef> findRefsByRenditionId(UUID renditionId);

    /**
     * Authoritative InnoDB current-read locking query ({@code FOR UPDATE}) for all references pointing
     * to {@code renditionId}, ordered deterministically by {@code id ASC}. Prevents stale
     * {@code REPEATABLE READ} snapshot reads from falsely permitting deletion reservation.
     */
    List<MediaHlsPackageRenditionRef> findRefsByRenditionIdForUpdateOrderByIdAsc(UUID renditionId);

    long countRefsByRenditionId(UUID renditionId);

    int updateRefRoleForPackage(UUID packageId, HlsPackageRenditionRefRole newRole, String newReservationToken);

    int deleteRefsByPackageId(UUID packageId);

    int deleteRef(UUID packageId, UUID renditionId);

    /**
     * Reads authoritative retention metadata ({@code status}, {@code superseded_at}, {@code purge_after})
     * via a non-locking lookup for read-only inspection.
     */
    Optional<PackageRetentionSnapshot> findPackageRetentionMetadata(UUID packageId);

    /**
     * Authoritative InnoDB current-read locking lookup ({@code FOR UPDATE}) of track package retention
     * metadata inside a write transaction.
     */
    Optional<PackageRetentionSnapshot> findPackageRetentionMetadataForUpdate(UUID packageId);

    /**
     * Bounded aggregate database-recorded storage summary for {@code assetId} without loading
     * {@code MEDIUMTEXT} manifests or issuing per-rendition/per-package N+1 queries.
     *
     * <p>Reports database-recorded metadata only — NOT independently verified live R2 billing usage.
     */
    AssetRenditionStorageSnapshot summarizeStorageByAssetId(UUID assetId);

    record PackageRetentionSnapshot(
            UUID packageId,
            String status,
            Instant supersededAt,
            Instant purgeAfter
    ) {
    }

    record AssetRenditionStorageSnapshot(
            long verifiedUniqueRenditionBytes,
            long logicalPackageReferencedBytes,
            long rollbackOnlyUniqueRenditionBytes,
            long stagingKnownRenditionBytes,
            long stagingUnknownSizeRenditionCount,
            long missingUnverifiedRenditionBytes,
            long missingUnverifiedRenditionCount,
            long pendingPurgeRenditionBytes,
            long purgedHistoricalRenditionBytes,
            long exclusiveLegacyVideoPackageBytes,
            long sharedRefVideoPackageManifestBytes,
            long legacyCombinedVideoPackageBytes,
            long audioOwnedPackageBytes,
            long verifiedRenditionCount,
            long activePackageRefCount,
            long rollbackRefCount,
            long inProgressRefCount
    ) {
    }
}
