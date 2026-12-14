package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.exceptions.DuplicateScreenEntryCharacterException;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.domain.ScreenEntryCharacter;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

@Component
@Transactional(readOnly = true)
public class ScreenEntryCharacterPersistenceAdapter implements ScreenEntryCharacterRepositoryPort {

    private static final String TARGET_UNIQUE_CONSTRAINT = "uq_screen_entry_characters_entry_wiki";
    private static final Pattern CONSTRAINT_PATTERN = Pattern.compile(
            "(^|[^a-zA-Z0-9_])" + Pattern.quote(TARGET_UNIQUE_CONSTRAINT) + "([^a-zA-Z0-9_]|$)",
            Pattern.CASE_INSENSITIVE
    );

    private final SpringDataScreenEntryCharacterJpaRepository repository;

    public ScreenEntryCharacterPersistenceAdapter(SpringDataScreenEntryCharacterJpaRepository repository) {
        this.repository = Objects.requireNonNull(
                repository,
                "SpringDataScreenEntryCharacterJpaRepository cannot be null."
        );
    }

    @Override
    @Transactional
    public ScreenEntryCharacter save(ScreenEntryCharacter character) {
        Objects.requireNonNull(character, "ScreenEntryCharacter cannot be null.");

        String id = character.getId().toString();
        ScreenEntryCharacterJpaEntity entity = repository.findById(id)
                .map(existing -> {
                    ScreenEntryCharacterPersistenceMapper.updateEntity(existing, character);
                    return existing;
                })
                .orElseGet(() -> ScreenEntryCharacterPersistenceMapper.toEntity(character));

        try {
            ScreenEntryCharacterJpaEntity saved = repository.saveAndFlush(entity);
            return ScreenEntryCharacterPersistenceMapper.toDomain(saved);
        } catch (DataIntegrityViolationException ex) {
            if (isDuplicateConstraintViolation(ex)) {
                throw new DuplicateScreenEntryCharacterException(
                        character.getScreenEntryId(),
                        character.getWikiArticleId(),
                        ex
                );
            }
            throw ex;
        }
    }

    @Override
    @Transactional
    public List<ScreenEntryCharacter> saveAll(Collection<ScreenEntryCharacter> characters) {
        if (characters == null || characters.isEmpty()) {
            return List.of();
        }

        List<ScreenEntryCharacter> orderedInput = new ArrayList<>(characters.size());
        Set<String> idStrings = new LinkedHashSet<>(characters.size());
        for (ScreenEntryCharacter character : characters) {
            Objects.requireNonNull(character, "ScreenEntryCharacter element cannot be null.");
            String id = character.getId().toString();
            if (!idStrings.add(id)) {
                throw new IllegalArgumentException("Duplicate association ID in saveAll batch: " + id);
            }
            orderedInput.add(character);
        }

        Map<String, ScreenEntryCharacterJpaEntity> existingById = new HashMap<>();
        for (ScreenEntryCharacterJpaEntity existing : repository.findAllById(idStrings)) {
            existingById.put(existing.getId(), existing);
        }

        List<ScreenEntryCharacterJpaEntity> entitiesToSave = new ArrayList<>(orderedInput.size());
        for (ScreenEntryCharacter domain : orderedInput) {
            ScreenEntryCharacterJpaEntity existing = existingById.get(domain.getId().toString());
            if (existing != null) {
                ScreenEntryCharacterPersistenceMapper.updateEntity(existing, domain);
                entitiesToSave.add(existing);
            } else {
                entitiesToSave.add(ScreenEntryCharacterPersistenceMapper.toEntity(domain));
            }
        }

        try {
            List<ScreenEntryCharacterJpaEntity> saved = repository.saveAllAndFlush(entitiesToSave);
            return saved.stream()
                    .map(ScreenEntryCharacterPersistenceMapper::toDomain)
                    .toList();
        } catch (DataIntegrityViolationException ex) {
            if (isDuplicateConstraintViolation(ex)) {
                throw new DuplicateScreenEntryCharacterException(
                        "Phát hiện liên kết trùng lặp giữa ScreenEntry và nhân vật Wiki.",
                        ex
                );
            }
            throw ex;
        }
    }

    @Override
    public Optional<ScreenEntryCharacter> findById(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findById(id.toString()).map(ScreenEntryCharacterPersistenceMapper::toDomain);
    }

    @Override
    public List<ScreenEntryCharacter> findByScreenEntryId(UUID screenEntryId) {
        if (screenEntryId == null) {
            return List.of();
        }
        return repository.findByScreenEntryIdOrdered(screenEntryId.toString()).stream()
                .map(ScreenEntryCharacterPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<ScreenEntryCharacter> findByScreenEntryIdForUpdate(UUID screenEntryId) {
        if (screenEntryId == null) {
            return List.of();
        }
        return repository.findByScreenEntryIdForUpdate(screenEntryId.toString()).stream()
                .map(ScreenEntryCharacterPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<ScreenEntryCharacter> findByScreenEntryIdIn(Collection<UUID> screenEntryIds) {
        if (screenEntryIds == null || screenEntryIds.isEmpty()) {
            return List.of();
        }

        Set<String> distinctIds = new LinkedHashSet<>();
        for (UUID entryId : screenEntryIds) {
            if (entryId != null) {
                distinctIds.add(entryId.toString());
                if (distinctIds.size() > MAX_BATCH_ENTRY_IDS) {
                    throw new IllegalArgumentException(
                            "Số lượng ScreenEntry ID trong một lần truy vấn nhân vật không được vượt quá "
                                    + MAX_BATCH_ENTRY_IDS
                                    + "."
                    );
                }
            }
        }

        if (distinctIds.isEmpty()) {
            return List.of();
        }

        return repository.findByScreenEntryIdInOrdered(distinctIds).stream()
                .map(ScreenEntryCharacterPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    @Transactional
    public int deleteByScreenEntryIdAndIds(UUID screenEntryId, Collection<UUID> associationIds) {
        if (screenEntryId == null || associationIds == null || associationIds.isEmpty()) {
            return 0;
        }

        Set<String> distinctIds = new LinkedHashSet<>();
        for (UUID associationId : associationIds) {
            if (associationId != null) {
                distinctIds.add(associationId.toString());
            }
        }

        if (distinctIds.isEmpty()) {
            return 0;
        }

        return repository.deleteByScreenEntryIdAndIdIn(screenEntryId.toString(), distinctIds);
    }

    @Override
    public Optional<Long> findCharacterRevision(UUID screenEntryId) {
        if (screenEntryId == null) {
            return Optional.empty();
        }
        return repository.findCharacterRevision(screenEntryId.toString()).map(Number::longValue);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<Long> findCharacterRevisionForUpdate(UUID screenEntryId) {
        if (screenEntryId == null) {
            return Optional.empty();
        }
        return repository.findCharacterRevisionForUpdate(screenEntryId.toString()).map(Number::longValue);
    }

    @Override
    @Transactional
    public boolean advanceCharacterRevision(UUID screenEntryId, long expectedRevision) {
        Objects.requireNonNull(screenEntryId, "screenEntryId cannot be null.");
        if (expectedRevision < 0L) {
            throw new IllegalArgumentException("expectedRevision cannot be negative: " + expectedRevision);
        }
        if (expectedRevision == Long.MAX_VALUE) {
            throw new IllegalStateException("Character revision overflow for ScreenEntry: " + screenEntryId);
        }
        int updated = repository.advanceCharacterRevision(screenEntryId.toString(), expectedRevision);
        return updated == 1;
    }

    private boolean isDuplicateConstraintViolation(DataIntegrityViolationException ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof org.hibernate.exception.ConstraintViolationException cve) {
                if (cve.getConstraintName() != null && matchesTargetConstraint(cve.getConstraintName())) {
                    return true;
                }
            }
            if (current.getMessage() != null && matchesTargetConstraint(current.getMessage())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean matchesTargetConstraint(String text) {
        return text != null && CONSTRAINT_PATTERN.matcher(text).find();
    }
}
