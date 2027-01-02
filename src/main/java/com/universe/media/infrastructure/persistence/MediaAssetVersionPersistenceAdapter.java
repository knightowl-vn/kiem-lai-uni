package com.universe.media.infrastructure.persistence;

import com.universe.media.application.exceptions.DuplicateStorageLocationException;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageLocation;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
public class MediaAssetVersionPersistenceAdapter implements MediaAssetVersionRepositoryPort {

    private static final String UQ_PROVIDER_KEY = "uq_media_asset_versions_provider_key";

    private final SpringDataMediaAssetVersionJpaRepository repository;

    public MediaAssetVersionPersistenceAdapter(
            SpringDataMediaAssetVersionJpaRepository repository
    ) {
        this.repository = repository;
    }

    @Override
    public Map<UUID, String> findOriginalFilenamesByIds(Collection<UUID> versionIds) {
        if (versionIds == null || versionIds.isEmpty()) {
            return Map.of();
        }
        List<String> idStrings = versionIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) {
            return Map.of();
        }
        Map<UUID, String> result = new LinkedHashMap<>();
        for (Object[] row : repository.findOriginalFilenamesByIdIn(idStrings)) {
            if (row != null && row.length >= 2 && row[0] != null) {
                result.put(UUID.fromString(String.valueOf(row[0])), row[1] != null ? String.valueOf(row[1]) : null);
            }
        }
        return result;
    }

    @Override
    public MediaAssetVersion save(
            MediaAssetVersion version
    ) {
        Objects.requireNonNull(
                version,
                "Media asset version cannot be null."
        );

        MediaAssetVersionJpaEntity entity = new MediaAssetVersionJpaEntity();
        entity.setId(version.getId().toString());
        entity.setAssetId(version.getAssetId().toString());
        entity.setVersionNumber(version.getVersionNumber());
        entity.setStorageProviderId(version.getStorageLocation().providerId().value());
        entity.setStorageKey(version.getStorageLocation().key().value());
        entity.setSourceStorageRootId(version.getSourceStorageRootId());
        entity.setPublicUrl(version.getPublicUrl());
        entity.setContentHash(version.getContentHash().value());
        entity.setContentHashStatus(version.getContentHashStatus());
        entity.setMimeType(version.getMimeType().value());
        entity.setSizeBytes(version.getSizeBytes());
        entity.setOriginalFilename(version.getOriginalFilename());
        entity.setCreatedAt(version.getCreatedAt());

        try {
            MediaAssetVersionJpaEntity savedEntity = repository.saveAndFlush(entity);
            return toDomain(savedEntity);
        } catch (DataIntegrityViolationException ex) {
            if (isConstraintViolation(ex, UQ_PROVIDER_KEY)) {
                throw new DuplicateStorageLocationException(version.getStorageLocation());
            }
            throw ex;
        }
    }

    @Override
    public Optional<MediaAssetVersion> findById(
            UUID versionId
    ) {
        Objects.requireNonNull(
                versionId,
                "Media asset version ID cannot be null."
        );

        return repository.findById(versionId.toString())
                .map(this::toDomain);
    }

    @Override
    public Optional<MediaAssetVersion> findByAssetIdAndVersionNumber(
            UUID assetId,
            int versionNumber
    ) {
        Objects.requireNonNull(
                assetId,
                "Media asset ID cannot be null."
        );

        return repository.findByAssetIdAndVersionNumber(
                assetId.toString(),
                versionNumber
        ).map(this::toDomain);
    }

    @Override
    public boolean existsByStorageLocation(
            StorageLocation location
    ) {
        Objects.requireNonNull(
                location,
                "Storage location cannot be null."
        );

        return repository.existsByStorageProviderIdAndStorageKey(
                location.providerId().value(),
                location.key().value()
        );
    }

    @Override
    public List<MediaAssetVersion> findByContentHash(
            ContentHash contentHash
    ) {
        Objects.requireNonNull(
                contentHash,
                "Content hash cannot be null."
        );

        return repository.findByContentHash(contentHash.value())
                .stream()
                .map(this::toDomain)
                .toList();
    }

    @Override
    public List<MediaAssetVersion> findAllByAssetId(
            UUID assetId
    ) {
        Objects.requireNonNull(
                assetId,
                "Media asset ID cannot be null."
        );

        return repository.findByAssetId(assetId.toString())
                .stream()
                .map(this::toDomain)
                .toList();
    }

    @Override
    public void deleteByAssetId(
            UUID assetId
    ) {
        Objects.requireNonNull(
                assetId,
                "Media asset ID cannot be null."
        );

        repository.deleteByAssetId(assetId.toString());
    }

    @Override
    public boolean relocateVerifiedLocalSourceLocation(
            UUID versionId,
            UUID assetId,
            int versionNumber,
            String expectedProviderId,
            String expectedContentHash,
            long expectedSizeBytes,
            String newStorageRootId,
            String newStorageKey
    ) {
        Objects.requireNonNull(versionId, "versionId cannot be null.");
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        Objects.requireNonNull(expectedProviderId, "expectedProviderId cannot be null.");
        Objects.requireNonNull(expectedContentHash, "expectedContentHash cannot be null.");
        Objects.requireNonNull(newStorageRootId, "newStorageRootId cannot be null.");
        Objects.requireNonNull(newStorageKey, "newStorageKey cannot be null.");
        try {
            int updated = repository.relocateVerifiedLocalSourceLocation(
                    versionId.toString(),
                    assetId.toString(),
                    versionNumber,
                    expectedProviderId,
                    expectedContentHash,
                    expectedSizeBytes,
                    newStorageRootId,
                    newStorageKey
            );
            return updated == 1;
        } catch (DataIntegrityViolationException ex) {
            if (isConstraintViolation(ex, UQ_PROVIDER_KEY)) {
                throw new DuplicateStorageLocationException(StorageLocation.of(expectedProviderId, newStorageKey));
            }
            throw ex;
        }
    }

    private boolean isConstraintViolation(DataIntegrityViolationException ex, String targetConstraint) {
        String target = targetConstraint.toLowerCase();
        Throwable current = ex;
        while (current != null) {
            if (current instanceof ConstraintViolationException cve) {
                if (cve.getConstraintName() != null
                        && cve.getConstraintName().toLowerCase().contains(target)) {
                    return true;
                }
            }
            if (current.getMessage() != null
                    && current.getMessage().toLowerCase().contains(target)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private MediaAssetVersion toDomain(
            MediaAssetVersionJpaEntity entity
    ) {
        return MediaAssetVersion.rehydrate(
                UUID.fromString(entity.getId()),
                UUID.fromString(entity.getAssetId()),
                entity.getVersionNumber(),
                StorageLocation.of(entity.getStorageProviderId(), entity.getStorageKey()),
                entity.getPublicUrl(),
                ContentHash.of(entity.getContentHash()),
                entity.getContentHashStatus(),
                MimeType.of(entity.getMimeType()),
                entity.getSizeBytes(),
                entity.getOriginalFilename(),
                entity.getCreatedAt()
        ).withSourceStorageRootId(entity.getSourceStorageRootId());
    }
}
