package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.ReplaceScreenEntryCharactersResultDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterAssociationDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterStateToken;
import com.universe.screen.application.exceptions.ScreenEntryCharacterConflictException;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Dedicated Spring-managed Phase B write executor for atomic ordered-list replacement of a
 * {@code ScreenEntry}'s character associations.
 *
 * <p>Runs in a fresh {@code REQUIRES_NEW} {@code REPEATABLE_READ} transaction with a clean
 * persistence context and executes ONLY InnoDB locking current-reads ({@code FOR UPDATE}) in
 * Global Lock Order ({@code ScreenEntry} -&gt; {@code ScreenEntryCharacter}) before any
 * persistence write or {@code saveAll} entity lookup, guaranteeing zero stale MVCC snapshot
 * or stale Hibernate L1 cache leakage.
 */
@Component
public class ScreenEntryCharacterReplacementTxExecutor {

    private final ScreenTitleRepositoryPort titleRepository;
    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryCharacterRepositoryPort characterRepository;
    private final IdGeneratorPort idGeneratorPort;
    private final ClockPort clockPort;

    public ScreenEntryCharacterReplacementTxExecutor(
            ScreenTitleRepositoryPort titleRepository,
            ScreenEntryRepositoryPort entryRepository,
            ScreenEntryCharacterRepositoryPort characterRepository,
            IdGeneratorPort idGeneratorPort,
            ClockPort clockPort
    ) {
        this.titleRepository = Objects.requireNonNull(titleRepository, "ScreenTitleRepositoryPort cannot be null.");
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.characterRepository = Objects.requireNonNull(
                characterRepository,
                "ScreenEntryCharacterRepositoryPort cannot be null."
        );
        this.idGeneratorPort = Objects.requireNonNull(idGeneratorPort, "IdGeneratorPort cannot be null.");
        this.clockPort = Objects.requireNonNull(clockPort, "ClockPort cannot be null.");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.REPEATABLE_READ)
    public ReplaceScreenEntryCharactersResultDTO executeLockedReplacement(
            UUID titleId,
            UUID entryId,
            long expectedRevision,
            List<UUID> requestedOrderedWikiIds,
            Set<UUID> preValidatedEligibleNewIds
    ) {
        Objects.requireNonNull(titleId, "Title ID cannot be null.");
        Objects.requireNonNull(entryId, "Entry ID cannot be null.");
        Objects.requireNonNull(requestedOrderedWikiIds, "requestedOrderedWikiIds cannot be null.");
        Objects.requireNonNull(preValidatedEligibleNewIds, "preValidatedEligibleNewIds cannot be null.");

        // 1. Acquire parent ScreenEntry row lock FIRST (strict Global Lock Order: ScreenEntry -> ScreenEntryCharacter).
        ScreenEntry lockedEntry = entryRepository.findByIdForUpdate(entryId).orElse(null);
        if (lockedEntry == null || !lockedEntry.getTitleId().equals(titleId)) {
            if (!titleRepository.existsById(titleId)) {
                throw new ScreenTitleNotFoundException(titleId);
            }
            throw new ScreenEntryNotFoundException(entryId);
        }

        // 2. Reject ARCHIVED entry authoritatively under lock.
        if (lockedEntry.getStatus() == ScreenPublicationStatus.ARCHIVED) {
            throw ScreenEntryCharacterConflictException.entryArchived(entryId);
        }

        // 3. Authoritative locking current-read of durable character_revision.
        long authoritativeRevision = characterRepository.findCharacterRevisionForUpdate(entryId)
                .orElseThrow(() -> new ScreenEntryNotFoundException(entryId));
        if (authoritativeRevision != expectedRevision) {
            throw ScreenEntryCharacterConflictException.staleStateToken(
                    entryId,
                    expectedRevision,
                    authoritativeRevision
            );
        }

        // 4. Authoritative locking current-read of existing ScreenEntryCharacter rows (display_order ASC, id ASC).
        List<ScreenEntryCharacter> lockedAssociations = characterRepository.findByScreenEntryIdForUpdate(entryId);

        // 5. Logical no-op check: exact same ordered sequence -> zero writes, zero revision increment.
        if (matchesOrderedWikiIds(lockedAssociations, requestedOrderedWikiIds)) {
            return new ReplaceScreenEntryCharactersResultDTO(
                    titleId,
                    entryId,
                    lockedEntry.getStatus(),
                    authoritativeRevision,
                    ScreenEntryCharacterStateToken.encode(entryId, authoritativeRevision),
                    false,
                    toDtos(lockedAssociations)
            );
        }

        Map<UUID, ScreenEntryCharacter> existingByWikiId = new HashMap<>(lockedAssociations.size());
        for (ScreenEntryCharacter existing : lockedAssociations) {
            existingByWikiId.put(existing.getWikiArticleId(), existing);
        }

        // 6. Defense-in-depth: every newly inserted Wiki ID must have been pre-validated in Phase A.
        for (UUID requestedWikiId : requestedOrderedWikiIds) {
            if (!existingByWikiId.containsKey(requestedWikiId)
                    && !preValidatedEligibleNewIds.contains(requestedWikiId)) {
                throw ScreenEntryCharacterConflictException.concurrentModification(entryId);
            }
        }

        // 7. Compute minimal authoritative diff preserving retained association identity, createdAt,
        // and unchanged updatedAt.
        Set<UUID> requestedSet = new LinkedHashSet<>(requestedOrderedWikiIds);
        List<UUID> toDeleteIds = new ArrayList<>();
        for (ScreenEntryCharacter existing : lockedAssociations) {
            if (!requestedSet.contains(existing.getWikiArticleId())) {
                toDeleteIds.add(existing.getId());
            }
        }

        Instant now = clockPort.now();
        List<ScreenEntryCharacter> toSave = new ArrayList<>();
        List<ScreenEntryCharacter> finalOrdered = new ArrayList<>(requestedOrderedWikiIds.size());
        for (int targetOrder = 0; targetOrder < requestedOrderedWikiIds.size(); targetOrder++) {
            UUID wikiId = requestedOrderedWikiIds.get(targetOrder);
            ScreenEntryCharacter existing = existingByWikiId.get(wikiId);
            if (existing != null) {
                Instant effectiveUpdatedAt = now.isBefore(existing.getUpdatedAt())
                        ? existing.getUpdatedAt()
                        : now;
                boolean reordered = existing.reorder(targetOrder, effectiveUpdatedAt);
                if (reordered) {
                    toSave.add(existing);
                }
                finalOrdered.add(existing);
            } else {
                ScreenEntryCharacter created = ScreenEntryCharacter.create(
                        idGeneratorPort.generate(),
                        entryId,
                        wikiId,
                        targetOrder,
                        now
                );
                toSave.add(created);
                finalOrdered.add(created);
            }
        }

        // 8. Execute minimal deletes and batched saves under fresh post-lock persistence context.
        if (!toDeleteIds.isEmpty()) {
            characterRepository.deleteByScreenEntryIdAndIds(entryId, toDeleteIds);
        }

        Map<UUID, ScreenEntryCharacter> savedById = new HashMap<>();
        if (!toSave.isEmpty()) {
            List<ScreenEntryCharacter> saved = characterRepository.saveAll(toSave);
            if (saved != null) {
                for (ScreenEntryCharacter savedRow : saved) {
                    savedById.put(savedRow.getId(), savedRow);
                }
            }
        }

        // 9. Atomically advance durable revision via CAS; failure forces full transaction rollback.
        boolean advanced = characterRepository.advanceCharacterRevision(entryId, expectedRevision);
        if (!advanced) {
            throw ScreenEntryCharacterConflictException.concurrentModification(entryId);
        }

        long newRevision = expectedRevision + 1L;
        List<ScreenEntryCharacterAssociationDTO> resultItems = new ArrayList<>(finalOrdered.size());
        for (ScreenEntryCharacter item : finalOrdered) {
            ScreenEntryCharacter authoritative = savedById.getOrDefault(item.getId(), item);
            resultItems.add(ScreenEntryCharacterAssociationDTO.from(authoritative));
        }

        return new ReplaceScreenEntryCharactersResultDTO(
                titleId,
                entryId,
                lockedEntry.getStatus(),
                newRevision,
                ScreenEntryCharacterStateToken.encode(entryId, newRevision),
                true,
                resultItems
        );
    }

    private static boolean matchesOrderedWikiIds(
            List<ScreenEntryCharacter> lockedAssociations,
            List<UUID> requestedOrderedWikiIds
    ) {
        if (lockedAssociations.size() != requestedOrderedWikiIds.size()) {
            return false;
        }
        for (int i = 0; i < lockedAssociations.size(); i++) {
            if (!lockedAssociations.get(i).getWikiArticleId().equals(requestedOrderedWikiIds.get(i))) {
                return false;
            }
        }
        return true;
    }

    private static List<ScreenEntryCharacterAssociationDTO> toDtos(List<ScreenEntryCharacter> associations) {
        return associations.stream()
                .map(ScreenEntryCharacterAssociationDTO::from)
                .toList();
    }
}
