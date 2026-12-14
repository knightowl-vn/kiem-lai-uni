package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import com.universe.screen.domain.ScreenEntrySubtitle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
@Transactional(readOnly = true)
public class ScreenEntrySubtitlePersistenceAdapter implements ScreenEntrySubtitleRepositoryPort {

    private final SpringDataScreenEntrySubtitleJpaRepository repository;

    public ScreenEntrySubtitlePersistenceAdapter(SpringDataScreenEntrySubtitleJpaRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository cannot be null.");
    }

    @Override
    @Transactional
    public ScreenEntrySubtitle save(ScreenEntrySubtitle subtitle) {
        Objects.requireNonNull(subtitle, "subtitle cannot be null.");
        ScreenEntrySubtitleJpaEntity entity = repository.findById(subtitle.getId().toString())
                .map(existing -> {
                    ScreenEntrySubtitlePersistenceMapper.updateEntity(existing, subtitle);
                    return existing;
                })
                .orElseGet(() -> ScreenEntrySubtitlePersistenceMapper.toEntity(subtitle));
        return ScreenEntrySubtitlePersistenceMapper.toDomain(repository.saveAndFlush(entity));
    }

    @Override
    public Optional<ScreenEntrySubtitle> findById(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findById(id.toString()).map(ScreenEntrySubtitlePersistenceMapper::toDomain);
    }

    @Override
    @Transactional
    public Optional<ScreenEntrySubtitle> findByIdForUpdate(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findByIdForUpdate(id.toString()).map(ScreenEntrySubtitlePersistenceMapper::toDomain);
    }

    @Override
    public List<ScreenEntrySubtitle> findByScreenEntryId(UUID screenEntryId) {
        if (screenEntryId == null) {
            return List.of();
        }
        return repository.findByScreenEntryId(screenEntryId.toString()).stream()
                .map(ScreenEntrySubtitlePersistenceMapper::toDomain)
                .toList();
    }

    @Override
    @Transactional
    public List<ScreenEntrySubtitle> findByScreenEntryIdForUpdate(UUID screenEntryId) {
        if (screenEntryId == null) {
            return List.of();
        }
        return repository.findByScreenEntryIdForUpdate(screenEntryId.toString()).stream()
                .map(ScreenEntrySubtitlePersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public Optional<ScreenEntrySubtitle> findByScreenEntryIdAndSubtitleMediaAssetId(UUID screenEntryId, UUID subtitleMediaAssetId) {
        if (screenEntryId == null || subtitleMediaAssetId == null) {
            return Optional.empty();
        }
        return repository.findByScreenEntryIdAndSubtitleMediaAssetId(
                screenEntryId.toString(),
                subtitleMediaAssetId.toString()
        ).map(ScreenEntrySubtitlePersistenceMapper::toDomain);
    }

    @Override
    @Transactional
    public void clearDefaultForScreenEntry(UUID screenEntryId, UUID excludeSubtitleId) {
        if (screenEntryId == null) {
            return;
        }
        repository.clearDefaultForScreenEntry(
                screenEntryId.toString(),
                excludeSubtitleId != null ? excludeSubtitleId.toString() : null
        );
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> findSubtitleIdsBySubtitleMediaAssetIdForUpdate(UUID subtitleMediaAssetId) {
        Objects.requireNonNull(subtitleMediaAssetId, "Subtitle media asset ID cannot be null.");
        return repository.findSubtitleIdsBySubtitleMediaAssetIdForUpdate(subtitleMediaAssetId.toString())
                .stream()
                .map(UUID::fromString)
                .toList();
    }

    @Override
    public List<UUID> findSubtitleIdsBySubtitleMediaAssetId(UUID subtitleMediaAssetId) {
        if (subtitleMediaAssetId == null) {
            return List.of();
        }
        return repository.findSubtitleIdsBySubtitleMediaAssetId(subtitleMediaAssetId.toString())
                .stream()
                .map(UUID::fromString)
                .toList();
    }

    @Override
    public List<ScreenEntrySubtitle> findByScreenEntryIdIn(java.util.Collection<UUID> screenEntryIds) {
        if (screenEntryIds == null || screenEntryIds.isEmpty()) {
            return List.of();
        }
        List<String> idStrings = screenEntryIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) {
            return List.of();
        }
        return repository.findByScreenEntryIdIn(idStrings).stream()
                .map(ScreenEntrySubtitlePersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public boolean hasEligiblePublicReference(UUID subtitleMediaAssetId) {
        if (subtitleMediaAssetId == null) {
            return false;
        }
        return repository.countEligiblePublicReferences(subtitleMediaAssetId.toString()) > 0L;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasEligiblePublicReferenceForShare(UUID subtitleMediaAssetId) {
        if (subtitleMediaAssetId == null) {
            return false;
        }
        return repository.countEligiblePublicReferencesForShare(subtitleMediaAssetId.toString()) > 0L;
    }
}
