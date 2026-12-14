package com.universe.screen.application.usecase;

import com.universe.screen.application.commands.ReplaceScreenEntryCharactersCommand;
import com.universe.screen.application.dto.ReplaceScreenEntryCharactersResultDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterStateToken;
import com.universe.screen.application.exceptions.InvalidScreenEntryCharacterSelectionException;
import com.universe.screen.application.exceptions.ScreenEntryCharacterConflictException;
import com.universe.screen.application.ports.ScreenAdminAuthorizationPort;
import com.universe.screen.application.ports.ScreenWikiCharacterAdminPort;
import com.universe.screen.application.usecase.ScreenEntryCharacterSnapshotReader.ScreenEntryCharacterSnapshot;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenPublicationStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Authorized Admin application use case performing concurrency-safe, two-phase atomic ordered-list
 * replacement of a {@code ScreenEntry}'s Wiki character associations.
 *
 * <p>Execution protocol:
 * <ul>
 *   <li>Rejects ambient outer transactions ({@link Propagation#NEVER}) so cross-context Wiki
 *       validation never runs while holding a Screen database lock or tying up two connections.</li>
 *   <li>Phase A (pre-lock): enforces Admin authorization, validates command &amp; entry-bound
 *       state token, reads a coherent snapshot via {@link ScreenEntryCharacterSnapshotReader},
 *       rejects archived entries and stale revisions early, and validates ONLY newly added
 *       Wiki IDs via {@link ScreenWikiCharacterAdminPort} outside any Screen DB transaction.</li>
 *   <li>Phase B (fresh locked write tx via {@link ScreenEntryCharacterReplacementTxExecutor}):
 *       locks {@code ScreenEntry} -&gt; {@code ScreenEntryCharacter} in Global Lock Order,
 *       authoritatively re-verifies ownership, non-archived status, and {@code character_revision},
 *       handles logical no-ops with zero writes, applies minimal diff preserving retained row
 *       identity/{@code createdAt}/unchanged {@code updatedAt}, and atomically advances
 *       {@code character_revision}.</li>
 * </ul>
 */
@Service
public class ReplaceScreenEntryCharactersUseCase {

    public static final int MAX_CHARACTERS_PER_ENTRY = 250;

    private final ScreenAdminAuthorizationPort adminAuthorizationPort;
    private final ScreenEntryCharacterSnapshotReader snapshotReader;
    private final ScreenWikiCharacterAdminPort wikiCharacterAdminPort;
    private final ScreenEntryCharacterReplacementTxExecutor replacementTxExecutor;

    public ReplaceScreenEntryCharactersUseCase(
            ScreenAdminAuthorizationPort adminAuthorizationPort,
            ScreenEntryCharacterSnapshotReader snapshotReader,
            ScreenWikiCharacterAdminPort wikiCharacterAdminPort,
            ScreenEntryCharacterReplacementTxExecutor replacementTxExecutor
    ) {
        this.adminAuthorizationPort = Objects.requireNonNull(
                adminAuthorizationPort,
                "ScreenAdminAuthorizationPort cannot be null."
        );
        this.snapshotReader = Objects.requireNonNull(
                snapshotReader,
                "ScreenEntryCharacterSnapshotReader cannot be null."
        );
        this.wikiCharacterAdminPort = Objects.requireNonNull(
                wikiCharacterAdminPort,
                "ScreenWikiCharacterAdminPort cannot be null."
        );
        this.replacementTxExecutor = Objects.requireNonNull(
                replacementTxExecutor,
                "ScreenEntryCharacterReplacementTxExecutor cannot be null."
        );
    }

    @Transactional(propagation = Propagation.NEVER)
    public ReplaceScreenEntryCharactersResultDTO execute(ReplaceScreenEntryCharactersCommand command) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "ReplaceScreenEntryCharactersUseCase must not be invoked inside an active transaction."
            );
        }

        // 1. Fail-closed Admin authorization FIRST before any validation or lookup.
        adminAuthorizationPort.requireAdminAccess();

        Objects.requireNonNull(command, "ReplaceScreenEntryCharactersCommand cannot be null.");
        UUID titleId = Objects.requireNonNull(command.titleId(), "Title ID cannot be null.");
        UUID entryId = Objects.requireNonNull(command.entryId(), "Entry ID cannot be null.");

        // 2. Validate mandatory entry-bound state token.
        ScreenEntryCharacterStateToken parsedToken = ScreenEntryCharacterStateToken.decodeAndVerifyForEntry(
                command.expectedStateToken(),
                entryId
        );

        // 3. Validate ordered character ID list (null list != explicit empty list; no null elements; no duplicates).
        List<UUID> requestedOrderedIds = validateRequestedCharacterIds(command.orderedWikiArticleIds());

        // 4. Phase A: short coherent read-only snapshot (closed before any cross-context Wiki call).
        ScreenEntryCharacterSnapshot snapshot = snapshotReader.readSnapshot(titleId, entryId);
        if (snapshot.entry().getStatus() == ScreenPublicationStatus.ARCHIVED) {
            throw ScreenEntryCharacterConflictException.entryArchived(entryId);
        }
        if (snapshot.characterRevision() != parsedToken.characterRevision()) {
            throw ScreenEntryCharacterConflictException.staleStateToken(
                    entryId,
                    parsedToken.characterRevision(),
                    snapshot.characterRevision()
            );
        }

        // 5. Determine candidate newly added Wiki IDs only (retained links do not require re-eligibility).
        Set<UUID> snapshotExistingWikiIds = new LinkedHashSet<>(snapshot.associations().size());
        for (ScreenEntryCharacter existing : snapshot.associations()) {
            snapshotExistingWikiIds.add(existing.getWikiArticleId());
        }

        List<UUID> candidateNewWikiIds = new ArrayList<>();
        for (UUID requestedId : requestedOrderedIds) {
            if (!snapshotExistingWikiIds.contains(requestedId)) {
                candidateNewWikiIds.add(requestedId);
            }
        }

        // 6. Phase A pre-lock Wiki eligibility validation OUTSIDE any Screen DB transaction/lock.
        Set<UUID> preValidatedEligibleNewIds = Set.of();
        if (!candidateNewWikiIds.isEmpty()) {
            Set<UUID> eligibleFromWiki = wikiCharacterAdminPort.findEligibleCharacterIds(candidateNewWikiIds);
            List<UUID> ineligibleIds = new ArrayList<>();
            for (UUID candidateId : candidateNewWikiIds) {
                if (eligibleFromWiki == null || !eligibleFromWiki.contains(candidateId)) {
                    ineligibleIds.add(candidateId);
                }
            }
            if (!ineligibleIds.isEmpty()) {
                throw InvalidScreenEntryCharacterSelectionException.ineligibleNewCharacters(ineligibleIds);
            }
            preValidatedEligibleNewIds = Set.copyOf(candidateNewWikiIds);
        }

        // 7. Phase B: fresh REQUIRES_NEW locked transaction applying minimal diff + CAS revision bump.
        return replacementTxExecutor.executeLockedReplacement(
                titleId,
                entryId,
                parsedToken.characterRevision(),
                requestedOrderedIds,
                preValidatedEligibleNewIds
        );
    }

    private static List<UUID> validateRequestedCharacterIds(List<UUID> rawIds) {
        if (rawIds == null) {
            throw new InvalidScreenEntryCharacterSelectionException(
                    "Danh sách nhân vật không được để trống (null); truyền danh sách rỗng [] nếu muốn xóa toàn bộ nhân vật."
            );
        }
        if (rawIds.size() > MAX_CHARACTERS_PER_ENTRY) {
            throw new InvalidScreenEntryCharacterSelectionException(
                    "Số lượng nhân vật gắn cho một ScreenEntry không được vượt quá "
                            + MAX_CHARACTERS_PER_ENTRY + "."
            );
        }

        Set<UUID> seen = new LinkedHashSet<>(rawIds.size());
        List<UUID> duplicates = new ArrayList<>();
        for (UUID id : rawIds) {
            if (id == null) {
                throw new InvalidScreenEntryCharacterSelectionException(
                        "Danh sách nhân vật không được chứa phần tử rỗng (null)."
                );
            }
            if (!seen.add(id)) {
                duplicates.add(id);
            }
        }
        if (!duplicates.isEmpty()) {
            throw new InvalidScreenEntryCharacterSelectionException(
                    "Danh sách nhân vật không được chứa ID nhân vật Wiki trùng lặp.",
                    duplicates
            );
        }
        return List.copyOf(seen);
    }
}
