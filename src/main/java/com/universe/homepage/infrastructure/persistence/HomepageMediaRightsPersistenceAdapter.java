package com.universe.homepage.infrastructure.persistence;

import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.domain.HomepageRightsStatus;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Component
public class HomepageMediaRightsPersistenceAdapter implements HomepageMediaRightsRepositoryPort {

    private final SpringDataHomepageMediaRightsJpaRepository repository;

    public HomepageMediaRightsPersistenceAdapter(SpringDataHomepageMediaRightsJpaRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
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
        for (HomepageMediaRightsJpaEntity entity : repository.findByMediaAssetIdIn(idStrings)) {
            result.put(UUID.fromString(entity.getMediaAssetId()), HomepageRightsStatus.valueOf(entity.getRightsStatus()));
        }
        return result;
    }

    @Override
    public HomepageRightsStatus findRightsByAssetId(UUID assetId) {
        if (assetId == null) {
            return HomepageRightsStatus.PENDING_RIGHTS;
        }
        return repository.findById(assetId.toString())
                .map(e -> HomepageRightsStatus.valueOf(e.getRightsStatus()))
                .orElse(HomepageRightsStatus.PENDING_RIGHTS);
    }

    @Override
    public void upsertRights(UUID assetId, HomepageRightsStatus status, String note, Instant updatedAt, UUID updatedByUserId) {
        Objects.requireNonNull(assetId, "assetId must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(updatedAt, "updatedAt must not be null");

        HomepageMediaRightsJpaEntity entity = repository.findById(assetId.toString())
                .orElseGet(() -> {
                    HomepageMediaRightsJpaEntity created = new HomepageMediaRightsJpaEntity();
                    created.setMediaAssetId(assetId.toString());
                    return created;
                });
        entity.setRightsStatus(status.name());
        entity.setRightsNote(note != null && note.length() > 255 ? note.substring(0, 255) : note);
        entity.setUpdatedAt(updatedAt);
        entity.setUpdatedByUserId(updatedByUserId == null ? null : updatedByUserId.toString());
        repository.saveAndFlush(entity);
    }
}
