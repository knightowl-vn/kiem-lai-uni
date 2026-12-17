package com.universe.homepage.infrastructure.persistence;

import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageRightsStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

@Component
public class HomepageMediaRightsPersistenceAdapter implements HomepageMediaRightsRepositoryPort {

    private final SpringDataHomepageMediaRightsJpaRepository assetRightsRepository;
    private final SpringDataHomepageMediaVersionRightsJpaRepository versionRightsRepository;

    public HomepageMediaRightsPersistenceAdapter(
            SpringDataHomepageMediaRightsJpaRepository assetRightsRepository,
            SpringDataHomepageMediaVersionRightsJpaRepository versionRightsRepository
    ) {
        this.assetRightsRepository = Objects.requireNonNull(assetRightsRepository, "assetRightsRepository must not be null");
        this.versionRightsRepository = Objects.requireNonNull(versionRightsRepository, "versionRightsRepository must not be null");
    }

    @Override
    public Map<UUID, HomepageRightsStatus> findRightsByAssetIds(Collection<UUID> assetIds) {
        if (assetIds == null || assetIds.isEmpty()) {
            return Map.of();
        }
        List<String> idStrings = assetIds.stream().filter(Objects::nonNull).map(UUID::toString).distinct().toList();
        if (idStrings.isEmpty()) {
            return Map.of();
        }
        Map<UUID, HomepageRightsStatus> result = new HashMap<>();
        for (HomepageMediaRightsJpaEntity entity : assetRightsRepository.findByMediaAssetIdIn(idStrings)) {
            result.put(UUID.fromString(entity.getMediaAssetId()), HomepageRightsStatus.valueOf(entity.getRightsStatus()));
        }
        return result;
    }

    @Override
    public HomepageRightsStatus findRightsByAssetId(UUID assetId) {
        if (assetId == null) {
            return HomepageRightsStatus.PENDING_RIGHTS;
        }
        return assetRightsRepository.findById(assetId.toString())
                .map(e -> HomepageRightsStatus.valueOf(e.getRightsStatus()))
                .orElse(HomepageRightsStatus.PENDING_RIGHTS);
    }

    @Override
    public void upsertRights(UUID assetId, HomepageRightsStatus status, String note, Instant updatedAt, UUID updatedByUserId) {
        Objects.requireNonNull(assetId, "assetId must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");

        HomepageMediaRightsJpaEntity entity = assetRightsRepository.findById(assetId.toString())
                .orElseGet(() -> {
                    HomepageMediaRightsJpaEntity created = new HomepageMediaRightsJpaEntity();
                    created.setMediaAssetId(assetId.toString());
                    return created;
                });
        entity.setRightsStatus(status.name());
        entity.setRightsNote(note != null && note.length() > 255 ? note.substring(0, 255) : note);
        entity.setUpdatedAt(updatedAt);
        entity.setUpdatedByUserId(updatedByUserId == null ? null : updatedByUserId.toString());
        assetRightsRepository.saveAndFlush(entity);
    }

    @Override
    public Map<HomepageAssetVersionKey, HomepageRightsStatus> findRightsByAssetVersionKeys(
            Collection<HomepageAssetVersionKey> keys
    ) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        Set<HomepageAssetVersionKey> distinctKeys = new LinkedHashSet<>();
        Set<String> assetIdStrings = new LinkedHashSet<>();
        for (HomepageAssetVersionKey key : keys) {
            if (key != null && key.assetId() != null) {
                distinctKeys.add(key);
                assetIdStrings.add(key.assetId().toString());
            }
        }
        if (distinctKeys.isEmpty()) {
            return Map.of();
        }

        // 1. Asset-level override check (only asset-level REVOKED overrides all versions fail-closed)
        Map<UUID, HomepageRightsStatus> assetLevelRights = new HashMap<>();
        for (HomepageMediaRightsJpaEntity entity : assetRightsRepository.findByMediaAssetIdIn(assetIdStrings)) {
            assetLevelRights.put(UUID.fromString(entity.getMediaAssetId()), HomepageRightsStatus.valueOf(entity.getRightsStatus()));
        }

        // 2. Version-scoped rights lookup (batched by media_asset_id IN (...))
        Map<HomepageAssetVersionKey, HomepageRightsStatus> versionLevelRights = new HashMap<>();
        for (HomepageMediaVersionRightsJpaEntity entity : versionRightsRepository.findByIdMediaAssetIdIn(assetIdStrings)) {
            HomepageMediaVersionRightsId id = entity.getId();
            if (id != null && id.getMediaAssetId() != null && id.getMediaVersionId() != null) {
                versionLevelRights.put(
                        HomepageAssetVersionKey.of(UUID.fromString(id.getMediaAssetId()), UUID.fromString(id.getMediaVersionId())),
                        HomepageRightsStatus.valueOf(entity.getRightsStatus())
                );
            }
        }

        Map<HomepageAssetVersionKey, HomepageRightsStatus> resolved = new HashMap<>();
        for (HomepageAssetVersionKey key : distinctKeys) {
            HomepageRightsStatus assetStatus = assetLevelRights.get(key.assetId());
            if (assetStatus == HomepageRightsStatus.REVOKED) {
                resolved.put(key, HomepageRightsStatus.REVOKED);
                continue;
            }
            if (key.versionId() == null) {
                resolved.put(key, HomepageRightsStatus.PENDING_RIGHTS);
                continue;
            }
            resolved.put(key, versionLevelRights.getOrDefault(key, HomepageRightsStatus.PENDING_RIGHTS));
        }
        return resolved;
    }

    @Override
    public HomepageRightsStatus findRightsByAssetVersion(UUID assetId, UUID versionId) {
        if (assetId == null) {
            return HomepageRightsStatus.PENDING_RIGHTS;
        }
        HomepageAssetVersionKey key = HomepageAssetVersionKey.of(assetId, versionId);
        return findRightsByAssetVersionKeys(List.of(key)).getOrDefault(key, HomepageRightsStatus.PENDING_RIGHTS);
    }

    @Override
    public void upsertVersionRights(
            UUID assetId,
            UUID versionId,
            HomepageRightsStatus status,
            String note,
            Instant updatedAt,
            UUID updatedByUserId
    ) {
        Objects.requireNonNull(assetId, "assetId must not be null");
        Objects.requireNonNull(versionId, "versionId must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");

        HomepageMediaVersionRightsId id = new HomepageMediaVersionRightsId(assetId.toString(), versionId.toString());
        HomepageMediaVersionRightsJpaEntity entity = versionRightsRepository.findById(id)
                .orElseGet(() -> {
                    HomepageMediaVersionRightsJpaEntity created = new HomepageMediaVersionRightsJpaEntity();
                    created.setId(id);
                    return created;
                });
        entity.setRightsStatus(status.name());
        entity.setRightsNote(note != null && note.length() > 255 ? note.substring(0, 255) : note);
        entity.setUpdatedAt(updatedAt);
        entity.setUpdatedByUserId(updatedByUserId == null ? null : updatedByUserId.toString());
        versionRightsRepository.saveAndFlush(entity);
    }
}
