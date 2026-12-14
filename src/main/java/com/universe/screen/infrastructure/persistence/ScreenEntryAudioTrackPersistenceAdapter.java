package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
@Transactional(readOnly = true)
public class ScreenEntryAudioTrackPersistenceAdapter implements ScreenEntryAudioTrackRepositoryPort {

    private final SpringDataScreenEntryAudioTrackJpaRepository repository;

    public ScreenEntryAudioTrackPersistenceAdapter(SpringDataScreenEntryAudioTrackJpaRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository cannot be null.");
    }

    @Override
    @Transactional
    public ScreenEntryAudioTrack save(ScreenEntryAudioTrack track) {
        Objects.requireNonNull(track, "track cannot be null.");
        try {
            ScreenEntryAudioTrackJpaEntity entity = repository.findById(track.getId().toString())
                    .map(existing -> {
                        ScreenEntryAudioTrackPersistenceMapper.updateEntity(existing, track);
                        return existing;
                    })
                    .orElseGet(() -> ScreenEntryAudioTrackPersistenceMapper.toEntity(track));
            return ScreenEntryAudioTrackPersistenceMapper.toDomain(repository.saveAndFlush(entity));
        } catch (OptimisticLockingFailureException | PessimisticLockingFailureException ex) {
            throw new ScreenTrackConcurrentModificationException(track.getId(), "Lock conflict while saving audio track.", ex);
        }
    }

    @Override
    public Optional<LockedAudioTrackSnapshot> findSnapshotById(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findById(id.toString())
                .map(e -> new LockedAudioTrackSnapshot(ScreenEntryAudioTrackPersistenceMapper.toDomain(e), e.getPersistenceVersion()));
    }

    @Override
    @Transactional
    public Optional<LockedAudioTrackSnapshot> findSnapshotByIdForUpdate(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findByIdForUpdate(id.toString())
                .map(e -> new LockedAudioTrackSnapshot(ScreenEntryAudioTrackPersistenceMapper.toDomain(e), e.getPersistenceVersion()));
    }

    @Override
    @Transactional
    public ScreenEntryAudioTrack saveWithExpectedVersion(ScreenEntryAudioTrack track, long expectedPersistenceVersion) {
        Objects.requireNonNull(track, "track cannot be null.");
        try {
            ScreenEntryAudioTrackJpaEntity entity = repository.findByIdForUpdate(track.getId().toString())
                    .orElseThrow(() -> new ScreenTrackConcurrentModificationException(track.getId(), "Audio track missing during save."));
            if (entity.getPersistenceVersion() != expectedPersistenceVersion) {
                throw new ScreenTrackConcurrentModificationException(
                        track.getId(),
                        "Expected persistenceVersion=" + expectedPersistenceVersion + " but found " + entity.getPersistenceVersion()
                );
            }
            ScreenEntryAudioTrackPersistenceMapper.updateEntity(entity, track);
            return ScreenEntryAudioTrackPersistenceMapper.toDomain(repository.saveAndFlush(entity));
        } catch (OptimisticLockingFailureException | PessimisticLockingFailureException ex) {
            throw new ScreenTrackConcurrentModificationException(track.getId(), "Database lock or version conflict.", ex);
        }
    }

    @Override
    public Optional<ScreenEntryAudioTrack> findById(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findById(id.toString()).map(ScreenEntryAudioTrackPersistenceMapper::toDomain);
    }

    @Override
    @Transactional
    public Optional<ScreenEntryAudioTrack> findByIdForUpdate(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findByIdForUpdate(id.toString()).map(ScreenEntryAudioTrackPersistenceMapper::toDomain);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<AudioTrackCurrentReadState> findCurrentReadStateByIdForShare(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        List<Object[]> rows = repository.findCurrentReadStateByIdForShare(id.toString());
        if (rows == null || rows.isEmpty()) {
            return Optional.empty();
        }
        Object[] row = rows.get(0);
        return Optional.of(new AudioTrackCurrentReadState(
                UUID.fromString(String.valueOf(row[0])),
                UUID.fromString(String.valueOf(row[1])),
                com.universe.screen.domain.ScreenTrackAccessMode.valueOf(String.valueOf(row[2])),
                com.universe.screen.domain.ScreenTrackPublicationStatus.valueOf(String.valueOf(row[3]))
        ));
    }

    @Override
    public List<ScreenEntryAudioTrack> findByScreenEntryId(UUID screenEntryId) {
        if (screenEntryId == null) {
            return List.of();
        }
        return repository.findByScreenEntryId(screenEntryId.toString()).stream()
                .map(ScreenEntryAudioTrackPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<ScreenEntryAudioTrack> findByScreenEntryIdOrderByIdAscForUpdate(UUID screenEntryId) {
        if (screenEntryId == null) {
            return List.of();
        }
        return repository.findByScreenEntryIdOrderByIdAscForUpdate(screenEntryId.toString()).stream()
                .map(ScreenEntryAudioTrackPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<ScreenEntryAudioTrack> findByScreenEntryIdOrderByIdAscForShare(UUID screenEntryId) {
        if (screenEntryId == null) {
            return List.of();
        }
        return repository.findByScreenEntryIdOrderByIdAscForShare(screenEntryId.toString()).stream()
                .map(ScreenEntryAudioTrackPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<ScreenEntryAudioTrack> findByScreenEntryIdIn(java.util.Collection<UUID> screenEntryIds) {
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
                .map(ScreenEntryAudioTrackPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public Optional<ScreenEntryAudioTrack> findByScreenEntryIdAndAudioMediaAssetId(UUID screenEntryId, UUID audioMediaAssetId) {
        if (screenEntryId == null || audioMediaAssetId == null) {
            return Optional.empty();
        }
        return repository.findByScreenEntryIdAndAudioMediaAssetId(
                screenEntryId.toString(),
                audioMediaAssetId.toString()
        ).map(ScreenEntryAudioTrackPersistenceMapper::toDomain);
    }

    @Override
    @Transactional
    public void clearDefaultForScreenEntry(UUID screenEntryId, UUID excludeTrackId) {
        if (screenEntryId == null) {
            return;
        }
        repository.clearDefaultForScreenEntry(
                screenEntryId.toString(),
                excludeTrackId != null ? excludeTrackId.toString() : null
        );
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> findTrackIdsByAudioMediaAssetIdForUpdate(UUID audioMediaAssetId) {
        Objects.requireNonNull(audioMediaAssetId, "Audio media asset ID cannot be null.");
        return repository.findTrackIdsByAudioMediaAssetIdForUpdate(audioMediaAssetId.toString())
                .stream()
                .map(UUID::fromString)
                .toList();
    }

    @Override
    public List<UUID> findTrackIdsByAudioMediaAssetId(UUID audioMediaAssetId) {
        if (audioMediaAssetId == null) {
            return List.of();
        }
        return repository.findTrackIdsByAudioMediaAssetId(audioMediaAssetId.toString())
                .stream()
                .map(UUID::fromString)
                .toList();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<ScreenEntryAudioTrack> findByAudioMediaAssetIdOrderByIdAscForUpdate(UUID audioMediaAssetId) {
        Objects.requireNonNull(audioMediaAssetId, "Audio media asset ID cannot be null.");
        return repository.findByAudioMediaAssetIdOrderByIdAscForUpdate(audioMediaAssetId.toString())
                .stream()
                .map(ScreenEntryAudioTrackPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public boolean existsOtherNonArchivedTrackWithAssetAndAccessMode(
            UUID excludeTrackId,
            UUID audioMediaAssetId,
            com.universe.screen.domain.ScreenTrackAccessMode accessMode
    ) {
        if (excludeTrackId == null || audioMediaAssetId == null || accessMode == null) {
            return true;
        }
        return repository.existsByAudioMediaAssetIdAndIdNotAndAccessModeAndPublicationStatusNot(
                audioMediaAssetId.toString(),
                excludeTrackId.toString(),
                accessMode.name(),
                com.universe.screen.domain.ScreenTrackPublicationStatus.ARCHIVED.name()
        );
    }
}
