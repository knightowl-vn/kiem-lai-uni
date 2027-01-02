package com.universe.screen.infrastructure.persistence;

import com.universe.screen.application.exceptions.ScreenEntryEpisodeNumberConflictException;
import com.universe.screen.application.exceptions.ScreenEntrySlugAlreadyExistsException;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryType;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
@Transactional(readOnly = true)
public class ScreenEntryPersistenceAdapter implements ScreenEntryRepositoryPort {

    private static final String TARGET_UNIQUE_CONSTRAINT = "uq_screen_entries_title_slug";
    private static final String TARGET_ACTIVE_EPISODE_UNIQUE_CONSTRAINT = "uq_screen_entries_active_episode_number";
    private static final java.util.regex.Pattern CONSTRAINT_PATTERN = java.util.regex.Pattern.compile(
            "(^|[^a-zA-Z0-9_])" + java.util.regex.Pattern.quote(TARGET_UNIQUE_CONSTRAINT) + "([^a-zA-Z0-9_]|$)",
            java.util.regex.Pattern.CASE_INSENSITIVE
    );
    private static final java.util.regex.Pattern ACTIVE_EPISODE_CONSTRAINT_PATTERN = java.util.regex.Pattern.compile(
            "(^|[^a-zA-Z0-9_])" + java.util.regex.Pattern.quote(TARGET_ACTIVE_EPISODE_UNIQUE_CONSTRAINT) + "([^a-zA-Z0-9_]|$)",
            java.util.regex.Pattern.CASE_INSENSITIVE
    );

    private final SpringDataScreenEntryJpaRepository repository;
    private final SpringDataScreenTitleJpaRepository titleRepository;

    public ScreenEntryPersistenceAdapter(
            SpringDataScreenEntryJpaRepository repository,
            SpringDataScreenTitleJpaRepository titleRepository
    ) {
        this.repository = Objects.requireNonNull(repository, "SpringDataScreenEntryJpaRepository cannot be null.");
        this.titleRepository = Objects.requireNonNull(titleRepository, "SpringDataScreenTitleJpaRepository cannot be null.");
    }

    @Override
    @Transactional
    public ScreenEntry save(ScreenEntry entry) {
        Objects.requireNonNull(entry, "ScreenEntry cannot be null.");

        String id = entry.getId().toString();
        ScreenEntryJpaEntity entity = repository.findById(id)
                .map(existing -> {
                    ScreenEntryPersistenceMapper.updateEntity(existing, entry);
                    return existing;
                })
                .orElseGet(() -> ScreenEntryPersistenceMapper.toEntity(entry));

        try {
            ScreenEntryJpaEntity saved = repository.saveAndFlush(entity);
            return ScreenEntryPersistenceMapper.toDomain(saved);
        } catch (DataIntegrityViolationException ex) {
            if (isSlugConstraintViolation(ex)) {
                throw new ScreenEntrySlugAlreadyExistsException(entry.getSlug(), ex);
            }
            if (isActiveEpisodeNumberConstraintViolation(ex)) {
                throw new ScreenEntryEpisodeNumberConflictException(entry.getTitleId(), entry.getNumber(), ex);
            }
            throw ex;
        }
    }

    private boolean isActiveEpisodeNumberConstraintViolation(DataIntegrityViolationException ex) {
        Throwable current = ex;
        while (current != null) {
            if (current instanceof org.hibernate.exception.ConstraintViolationException cve) {
                if (cve.getConstraintName() != null && ACTIVE_EPISODE_CONSTRAINT_PATTERN.matcher(cve.getConstraintName()).find()) {
                    return true;
                }
            }
            if (current.getMessage() != null && ACTIVE_EPISODE_CONSTRAINT_PATTERN.matcher(current.getMessage()).find()) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean isSlugConstraintViolation(DataIntegrityViolationException ex) {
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

    @Override
    public Optional<ScreenEntry> findById(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findById(id.toString()).map(ScreenEntryPersistenceMapper::toDomain);
    }

    @Override
    @Transactional
    public Optional<ScreenEntry> findByIdForUpdate(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findByIdForUpdate(id.toString()).map(ScreenEntryPersistenceMapper::toDomain);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<ScreenEntry> findByIdForShare(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findByIdForShare(id.toString()).map(ScreenEntryPersistenceMapper::toDomain);
    }

    @Override
    public Optional<ScreenEntry> findPublishedById(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findByIdAndStatus(id.toString(), "PUBLISHED")
                .map(ScreenEntryPersistenceMapper::toDomain);
    }

    @Override
    public Optional<ScreenEntry> findByTitleIdAndSlug(UUID titleId, String slug) {
        if (titleId == null || slug == null || slug.isBlank()) {
            return Optional.empty();
        }
        return repository.findByTitleIdAndSlug(titleId.toString(), slug.trim().toLowerCase(Locale.ROOT))
                .map(ScreenEntryPersistenceMapper::toDomain);
    }

    @Override
    public Optional<ScreenEntry> findPublishedByTitleIdAndSlug(UUID titleId, String slug) {
        if (titleId == null || slug == null || slug.isBlank()) {
            return Optional.empty();
        }
        return repository.findByTitleIdAndSlugAndStatus(
                titleId.toString(),
                slug.trim().toLowerCase(Locale.ROOT),
                "PUBLISHED"
        ).map(ScreenEntryPersistenceMapper::toDomain);
    }

    @Override
    public List<ScreenEntry> findByTitleId(UUID titleId) {
        if (titleId == null) {
            return Collections.emptyList();
        }
        return repository.findByTitleId(titleId.toString())
                .stream()
                .map(ScreenEntryPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<ScreenEntry> findPublishedByTitleId(UUID titleId) {
        if (titleId == null) {
            return Collections.emptyList();
        }
        return repository.findPublishedByTitleId(titleId.toString())
                .stream()
                .map(ScreenEntryPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<PublishedEntryOrigin> findPublishedEntryOriginsByTitleIdAndEntryIds(
            UUID titleId,
            Collection<UUID> entryIds
    ) {
        if (titleId == null || entryIds == null || entryIds.isEmpty()) {
            return List.of();
        }
        List<String> idStrings = entryIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) {
            return List.of();
        }
        return repository.findPublishedEntryOriginsByTitleIdAndEntryIds(titleId.toString(), idStrings)
                .stream()
                .map(ScreenEntryPersistenceAdapter::toPublishedEntryOrigin)
                .toList();
    }

    @Override
    public List<PublishedEntryOriginWithTitle> findPublishedEntryOriginsByEntryIds(Collection<UUID> entryIds) {
        if (entryIds == null || entryIds.isEmpty()) {
            return List.of();
        }
        List<String> idStrings = entryIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) {
            return List.of();
        }
        return repository.findPublishedEntryOriginsByEntryIds(idStrings)
                .stream()
                .map(row -> new PublishedEntryOriginWithTitle(
                        UUID.fromString(String.valueOf(row[0])),
                        UUID.fromString(String.valueOf(row[1])),
                        row[2] != null ? String.valueOf(row[2]) : null,
                        ScreenEntryType.valueOf(String.valueOf(row[3])),
                        row[4] != null ? ((Number) row[4]).intValue() : null
                ))
                .toList();
    }

    @Override
    public List<ScreenEntry> findPublishedEpisodesByTitleId(UUID titleId) {
        if (titleId == null) {
            return Collections.emptyList();
        }
        return repository.findPublishedEpisodesByTitleId(titleId.toString())
                .stream()
                .map(ScreenEntryPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public java.util.Map<UUID, Integer> findLatestPublishedEpisodeNumbersByTitleIds(java.util.Collection<UUID> titleIds) {
        if (titleIds == null || titleIds.isEmpty()) {
            return java.util.Map.of();
        }
        List<String> stringIds = titleIds.stream()
                .filter(java.util.Objects::nonNull)
                .map(UUID::toString)
                .toList();
        if (stringIds.isEmpty()) {
            return java.util.Map.of();
        }
        List<Object[]> results = repository.findLatestPublishedEpisodeNumbersByTitleIds(stringIds);
        java.util.Map<UUID, Integer> latestEpisodes = new java.util.HashMap<>();
        for (Object[] row : results) {
            String idStr = (String) row[0];
            Number maxNum = (Number) row[1];
            if (maxNum != null) {
                latestEpisodes.put(UUID.fromString(idStr), maxNum.intValue());
            }
        }
        return latestEpisodes;
    }

    @Override
    public Integer findLatestPublishedEpisodeNumberByTitleId(UUID titleId) {
        if (titleId == null) {
            return null;
        }
        return repository.findLatestPublishedEpisodeNumberByTitleId(titleId.toString());
    }

    @Override
    public boolean existsById(UUID id) {
        if (id == null) {
            return false;
        }
        return repository.existsById(id.toString());
    }

    @Override
    public boolean existsByTitleIdAndSlug(UUID titleId, String slug) {
        if (titleId == null || slug == null || slug.isBlank()) {
            return false;
        }
        return repository.existsByTitleIdAndSlug(titleId.toString(), slug.trim().toLowerCase(Locale.ROOT));
    }

    @Override
    public boolean existsActiveEpisodeByTitleIdAndNumber(UUID titleId, int episodeNumber) {
        if (titleId == null || episodeNumber <= 0) {
            return false;
        }
        return repository.existsActiveEpisodeByTitleIdAndNumber(titleId.toString(), episodeNumber);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<UUID> findEntryIdsByVideoMediaAssetIdForUpdate(UUID videoMediaAssetId) {
        Objects.requireNonNull(videoMediaAssetId, "Video media asset ID cannot be null.");
        return repository.findEntryIdsByVideoMediaAssetIdForUpdate(videoMediaAssetId.toString())
                .stream()
                .map(UUID::fromString)
                .toList();
    }

    @Override
    public List<UUID> findEntryIdsByVideoMediaAssetId(UUID videoMediaAssetId) {
        if (videoMediaAssetId == null) {
            return List.of();
        }
        return repository.findEntryIdsByVideoMediaAssetId(videoMediaAssetId.toString())
                .stream()
                .map(UUID::fromString)
                .toList();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<EntryTitleBinding> findPublishedEntryTitleBindingsByVideoMediaAssetIdExcludingForShare(
            UUID videoMediaAssetId,
            UUID excludingEntryId
    ) {
        if (videoMediaAssetId == null || excludingEntryId == null) {
            return List.of();
        }
        return repository.findPublishedEntryTitleBindingsByVideoMediaAssetIdExcludingForShare(
                        videoMediaAssetId.toString(),
                        excludingEntryId.toString()
                )
                .stream()
                .map(row -> new EntryTitleBinding(
                        UUID.fromString(String.valueOf(row[0])),
                        UUID.fromString(String.valueOf(row[1]))
                ))
                .toList();
    }

    @Override
    public List<EntryTitleBinding> findPublishedEntryTitleBindingsByVideoMediaAssetIdExcluding(
            UUID videoMediaAssetId,
            UUID excludingEntryId
    ) {
        if (videoMediaAssetId == null || excludingEntryId == null) {
            return List.of();
        }
        return repository.findPublishedEntryTitleBindingsByVideoMediaAssetIdExcluding(
                        videoMediaAssetId.toString(),
                        excludingEntryId.toString()
                )
                .stream()
                .map(row -> new EntryTitleBinding(
                        UUID.fromString(String.valueOf(row[0])),
                        UUID.fromString(String.valueOf(row[1]))
                ))
                .toList();
    }

    @Override
    public List<UUID> findPublishedOtherTitleIdsByVideoMediaAssetIdExcluding(
            UUID videoMediaAssetId,
            UUID excludingEntryId
    ) {
        if (videoMediaAssetId == null || excludingEntryId == null) {
            return List.of();
        }
        return repository.findPublishedOtherTitleIdsByVideoMediaAssetIdExcluding(
                        videoMediaAssetId.toString(),
                        excludingEntryId.toString()
                )
                .stream()
                .map(UUID::fromString)
                .toList();
    }

    @Override
    public Optional<UUID> findVideoMediaAssetIdById(UUID id) {
        if (id == null) {
            return Optional.empty();
        }
        return repository.findVideoMediaAssetIdById(id.toString()).map(UUID::fromString);
    }

    @Override
    public List<EntryVideoBinding> findEntryVideoBindingsByEntryIds(Collection<UUID> entryIds) {
        if (entryIds == null || entryIds.isEmpty()) {
            return List.of();
        }
        List<String> idStrings = entryIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) {
            return List.of();
        }
        return repository.findEntryVideoBindingsByEntryIds(idStrings)
                .stream()
                .map(row -> new EntryVideoBinding(
                        UUID.fromString((String) row[0]),
                        row[1] != null ? UUID.fromString((String) row[1]) : null
                ))
                .toList();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean hasOtherPublishedReference(UUID videoMediaAssetId, UUID excludingEntryId) {
        if (videoMediaAssetId == null) {
            return false;
        }

        long count;
        if (excludingEntryId != null) {
            count = repository.countOtherPublishedReferencesExcluding(videoMediaAssetId.toString(), excludingEntryId.toString());
        } else {
            count = repository.countOtherPublishedReferences(videoMediaAssetId.toString());
        }
        return count > 0;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<EntryVideoBinding> findPublishedEntryVideoBindingsByTitleIdCurrentRead(UUID titleId) {
        if (titleId == null) {
            return List.of();
        }
        return repository.findPublishedEntryVideoBindingsByTitleIdCurrentRead(titleId.toString())
                .stream()
                .map(ScreenEntryPersistenceAdapter::toEntryVideoBinding)
                .toList();
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public List<EntryVideoBinding> findEntryVideoBindingsByTitleIdCurrentRead(UUID titleId) {
        if (titleId == null) {
            return List.of();
        }
        return repository.findEntryVideoBindingsByTitleIdCurrentRead(titleId.toString())
                .stream()
                .map(ScreenEntryPersistenceAdapter::toEntryVideoBinding)
                .toList();
    }

    @Override
    public List<ScreenEntry> findByVideoMediaAssetIdIn(Collection<UUID> videoMediaAssetIds) {
        if (videoMediaAssetIds == null || videoMediaAssetIds.isEmpty()) {
            return List.of();
        }
        List<String> ids = videoMediaAssetIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        return repository.findByVideoMediaAssetIdIn(ids).stream()
                .map(ScreenEntryPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<ScreenEntry> findAllByIdIn(Collection<UUID> entryIds) {
        if (entryIds == null || entryIds.isEmpty()) {
            return List.of();
        }
        List<String> ids = entryIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (ids.isEmpty()) {
            return List.of();
        }
        return repository.findByIdIn(ids).stream()
                .map(ScreenEntryPersistenceMapper::toDomain)
                .toList();
    }

    @Override
    public List<UUID> findVideoMediaAssetIdsMatchingSearch(String query, int limit) {
        if (query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }
        String trimmed = query.trim();
        int safeLimit = Math.min(limit, 200);
        return repository.findVideoMediaAssetIdsMatchingSearch(
                        trimmed,
                        org.springframework.data.domain.PageRequest.of(0, safeLimit)
                )
                .stream()
                .filter(Objects::nonNull)
                .map(UUID::fromString)
                .toList();
    }

    @Override
    public List<UUID> findEntryIdsMatchingSearch(String query, int limit) {
        if (query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }
        String trimmed = query.trim();
        int safeLimit = Math.min(limit, 200);
        return repository.findEntryIdsMatchingSearch(
                        trimmed,
                        org.springframework.data.domain.PageRequest.of(0, safeLimit)
                )
                .stream()
                .filter(Objects::nonNull)
                .map(UUID::fromString)
                .toList();
    }

    @Override
    public List<EntryVideoBinding> findEntryVideoBindingsMatchingSearch(String query, int limit) {
        if (query == null || query.isBlank() || limit <= 0) {
            return List.of();
        }
        String trimmed = query.trim();
        int safeLimit = Math.min(limit, 200);
        return repository.findEntryVideoBindingsMatchingSearch(
                        trimmed,
                        org.springframework.data.domain.PageRequest.of(0, safeLimit)
                )
                .stream()
                .map(ScreenEntryPersistenceAdapter::toEntryVideoBinding)
                .toList();
    }

    private static EntryVideoBinding toEntryVideoBinding(Object[] row) {
        UUID entryId = UUID.fromString(row[0].toString());
        UUID videoMediaAssetId = row.length > 1 && row[1] != null
                ? UUID.fromString(row[1].toString())
                : null;
        return new EntryVideoBinding(entryId, videoMediaAssetId);
    }

    private static PublishedEntryOrigin toPublishedEntryOrigin(Object[] row) {
        UUID entryId = UUID.fromString(row[0].toString());
        String slug = row.length > 1 && row[1] != null ? row[1].toString() : null;
        ScreenEntryType type = ScreenEntryType.valueOf(row[2].toString());
        Integer number = row.length > 3 && row[3] != null ? ((Number) row[3]).intValue() : null;
        return new PublishedEntryOrigin(entryId, slug, type, number);
    }
}
