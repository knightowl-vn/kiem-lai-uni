package com.universe.homepage.application.ports;

import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageRightsStatus;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

public interface HomepageMediaRightsRepositoryPort {

    Map<UUID, HomepageRightsStatus> findRightsByAssetIds(Collection<UUID> assetIds);

    HomepageRightsStatus findRightsByAssetId(UUID assetId);

    void upsertRights(UUID assetId, HomepageRightsStatus status, String note, Instant updatedAt, UUID updatedByUserId);

    /**
     * Resolves conservative fail-closed usage-rights clearance for exact pinned {@code (assetId, versionId)} keys (INT-F02).
     *
     * <p>Rules:
     * <ul>
     *   <li>Asset-level {@code REVOKED} fails closed across all versions of that asset.</li>
     *   <li>{@code PUBLIC_RIGHTS_APPROVED} requires an explicit version-scoped approval row for {@code (assetId, versionId)}.</li>
     *   <li>New or unapproved versions default fail-closed to {@code PENDING_RIGHTS} and never inherit older version approvals.</li>
     * </ul>
     */
    Map<HomepageAssetVersionKey, HomepageRightsStatus> findRightsByAssetVersionKeys(
            Collection<HomepageAssetVersionKey> keys
    );

    HomepageRightsStatus findRightsByAssetVersion(UUID assetId, UUID versionId);

    void upsertVersionRights(
            UUID assetId,
            UUID versionId,
            HomepageRightsStatus status,
            String note,
            Instant updatedAt,
            UUID updatedByUserId
    );
}
