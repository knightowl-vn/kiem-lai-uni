package com.universe.screen.application.usecase;

import com.universe.screen.application.exceptions.PublishedScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.PublishedScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenTitle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Dedicated Spring-managed read-snapshot collaborator that reads published Screen character
 * association IDs inside a single short {@code REQUIRES_NEW} read-only transaction.
 *
 * <p>Separated from caller use cases so:
 * <ul>
 *   <li>Spring AOP transaction proxying always applies without self-invocation;</li>
 *   <li>The Screen database transaction and connection close before any cross-context Wiki calls;</li>
 *   <li>Optional Watch character enrichment cannot poison or roll back any outer transaction.</li>
 * </ul>
 */
@Component
public class PublicScreenCharacterSnapshotReader {

    private static final Comparator<ScreenEntryCharacter> ASSOCIATION_ORDER_COMPARATOR =
            Comparator.comparingInt(ScreenEntryCharacter::getDisplayOrder)
                    .thenComparing(ScreenEntryCharacter::getId);

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryCharacterRepositoryPort characterRepository;

    public PublicScreenCharacterSnapshotReader(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryCharacterRepositoryPort characterRepository
    ) {
        this.titleRepository = Objects.requireNonNull(
                titleRepository,
                "ScreenTitleRepositoryPort cannot be null."
        );
        this.entryRepository = Objects.requireNonNull(
                entryRepository,
                "ScreenEntryRepositoryPort cannot be null."
        );
        this.characterRepository = Objects.requireNonNull(
                characterRepository,
                "ScreenEntryCharacterRepositoryPort cannot be null."
        );
    }

    /**
     * Reads deduplicated Wiki character IDs attached to all eligible {@code PUBLISHED} entries of
     * a {@code PUBLISHED} Screen title in deterministic first-appearance order:
     * canonical public entry order ({@link GetPublicScreenTitleDetailUseCase#ENTRY_ORDER_COMPARATOR}),
     * then association {@code display_order ASC, id ASC}.
     *
     * <p>Chunks entry IDs into batches of at most {@link ScreenEntryCharacterRepositoryPort#MAX_BATCH_ENTRY_IDS}
     * so titles with more than 100 published entries are aggregated completely without truncation.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<UUID> readPublishedTitleOrderedCharacterIds(String titleSlug) {
        if (titleSlug == null || titleSlug.isBlank()) {
            throw new PublishedScreenTitleNotFoundException(titleSlug);
        }

        String normalizedSlug = titleSlug.trim().toLowerCase(Locale.ROOT);
        ScreenTitle title = titleRepository.findPublishedBySlug(normalizedSlug)
                .orElseThrow(() -> new PublishedScreenTitleNotFoundException(titleSlug));

        List<ScreenEntry> publishedEntries = entryRepository.findPublishedByTitleId(title.getId());
        if (publishedEntries == null || publishedEntries.isEmpty()) {
            return List.of();
        }

        List<ScreenEntry> sortedEntries = publishedEntries.stream()
                .filter(Objects::nonNull)
                .sorted(GetPublicScreenTitleDetailUseCase.ENTRY_ORDER_COMPARATOR)
                .toList();
        if (sortedEntries.isEmpty()) {
            return List.of();
        }

        List<UUID> sortedEntryIds = sortedEntries.stream()
                .map(ScreenEntry::getId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (sortedEntryIds.isEmpty()) {
            return List.of();
        }

        Map<UUID, List<ScreenEntryCharacter>> associationsByEntryId = new LinkedHashMap<>();
        int batchSize = ScreenEntryCharacterRepositoryPort.MAX_BATCH_ENTRY_IDS;
        for (int start = 0; start < sortedEntryIds.size(); start += batchSize) {
            int end = Math.min(start + batchSize, sortedEntryIds.size());
            List<UUID> batch = sortedEntryIds.subList(start, end);
            List<ScreenEntryCharacter> rows = characterRepository.findByScreenEntryIdIn(batch);
            if (rows == null || rows.isEmpty()) {
                continue;
            }
            for (ScreenEntryCharacter row : rows) {
                if (row == null || row.getScreenEntryId() == null || row.getWikiArticleId() == null) {
                    continue;
                }
                associationsByEntryId
                        .computeIfAbsent(row.getScreenEntryId(), ignored -> new ArrayList<>())
                        .add(row);
            }
        }

        if (associationsByEntryId.isEmpty()) {
            return List.of();
        }

        Set<UUID> deduplicatedWikiIds = new LinkedHashSet<>();
        for (UUID entryId : sortedEntryIds) {
            List<ScreenEntryCharacter> entryRows = associationsByEntryId.get(entryId);
            if (entryRows == null || entryRows.isEmpty()) {
                continue;
            }
            entryRows.sort(ASSOCIATION_ORDER_COMPARATOR);
            for (ScreenEntryCharacter row : entryRows) {
                deduplicatedWikiIds.add(row.getWikiArticleId());
            }
        }

        return List.copyOf(deduplicatedWikiIds);
    }

    /**
     * Reads ordered Wiki character IDs attached to one {@code PUBLISHED} Screen entry owned by
     * a {@code PUBLISHED} parent Screen title, ordered by {@code display_order ASC, id ASC}.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<UUID> readPublishedEntryOrderedCharacterIds(UUID titleId, UUID entryId) {
        Objects.requireNonNull(titleId, "Title ID cannot be null.");
        Objects.requireNonNull(entryId, "Entry ID cannot be null.");

        ScreenTitle title = titleRepository.findPublishedById(titleId)
                .orElseThrow(() -> new PublishedScreenTitleNotFoundException(titleId.toString()));

        ScreenEntry entry = entryRepository.findPublishedById(entryId)
                .filter(candidate -> title.getId().equals(candidate.getTitleId()))
                .orElseThrow(() -> new PublishedScreenEntryNotFoundException(title.getSlug(), entryId.toString()));

        List<ScreenEntryCharacter> associations = characterRepository.findByScreenEntryId(entry.getId());
        if (associations == null || associations.isEmpty()) {
            return List.of();
        }

        List<ScreenEntryCharacter> sorted = associations.stream()
                .filter(row -> row != null && row.getWikiArticleId() != null)
                .sorted(ASSOCIATION_ORDER_COMPARATOR)
                .toList();
        if (sorted.isEmpty()) {
            return List.of();
        }

        Set<UUID> orderedWikiIds = new LinkedHashSet<>(sorted.size());
        for (ScreenEntryCharacter row : sorted) {
            orderedWikiIds.add(row.getWikiArticleId());
        }
        return List.copyOf(orderedWikiIds);
    }
}
