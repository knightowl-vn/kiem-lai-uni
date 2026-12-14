package com.universe.screen.application.usecase;

import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Dedicated Spring-managed read-snapshot collaborator that loads a {@code ScreenEntry}'s
 * ownership/status, durable {@code character_revision}, and ordered character associations
 * inside a single short {@code REPEATABLE_READ} read-only transaction.
 *
 * <p>Separated from caller use cases so Spring AOP transaction proxying always applies without
 * self-invocation and the Screen DB connection is released before any cross-context Wiki calls.
 */
@Component
public class ScreenEntryCharacterSnapshotReader {

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryCharacterRepositoryPort characterRepository;

    public ScreenEntryCharacterSnapshotReader(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryCharacterRepositoryPort characterRepository
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.characterRepository = Objects.requireNonNull(
                characterRepository,
                "ScreenEntryCharacterRepositoryPort cannot be null."
        );
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ScreenEntryCharacterSnapshot readSnapshot(UUID titleId, UUID entryId) {
        Objects.requireNonNull(titleId, "Title ID cannot be null.");
        Objects.requireNonNull(entryId, "Entry ID cannot be null.");

        ScreenEntry entry = entryRepository.findById(entryId).orElse(null);
        if (entry == null || !entry.getTitleId().equals(titleId)) {
            if (!titleRepository.existsById(titleId)) {
                throw new ScreenTitleNotFoundException(titleId);
            }
            throw new ScreenEntryNotFoundException(entryId);
        }

        long characterRevision = characterRepository.findCharacterRevision(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        List<ScreenEntryCharacter> associations = List.copyOf(characterRepository.findByScreenEntryId(entryId));
        return new ScreenEntryCharacterSnapshot(entry, characterRevision, associations);
    }

    public record ScreenEntryCharacterSnapshot(
            ScreenEntry entry,
            long characterRevision,
            List<ScreenEntryCharacter> associations
    ) {
        public ScreenEntryCharacterSnapshot {
            Objects.requireNonNull(entry, "entry cannot be null.");
            if (characterRevision < 0L) {
                throw new IllegalArgumentException("characterRevision cannot be negative.");
            }
            associations = associations != null ? List.copyOf(associations) : List.of();
        }
    }
}
