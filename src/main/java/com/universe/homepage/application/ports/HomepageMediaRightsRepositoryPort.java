package com.universe.homepage.application.ports;

import com.universe.homepage.domain.HomepageRightsStatus;

import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;

public interface HomepageMediaRightsRepositoryPort {

    Map<UUID, HomepageRightsStatus> findRightsByAssetIds(Collection<UUID> assetIds);

    HomepageRightsStatus findRightsByAssetId(UUID assetId);

    void upsertRights(UUID assetId, HomepageRightsStatus status, String note, Instant updatedAt, UUID updatedByUserId);
}
