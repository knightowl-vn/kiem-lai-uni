package com.universe.screen.application.usecase;

import com.universe.screen.application.commands.ReplaceScreenEntryCharactersCommand;
import com.universe.screen.application.dto.ReplaceScreenEntryCharactersResultDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterStateToken;
import com.universe.screen.application.exceptions.InvalidScreenEntryCharacterSelectionException;
import com.universe.screen.application.exceptions.InvalidScreenEntryCharacterStateTokenException;
import com.universe.screen.application.exceptions.ScreenEntryCharacterConflictException;
import com.universe.screen.application.exceptions.ScreenEntryCharacterConflictException.ConflictReason;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.ports.ScreenAdminAuthorizationPort;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenWikiCharacterAdminPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("ReplaceScreenEntryCharactersUseCase Unit Tests")
class ReplaceScreenEntryCharactersUseCaseTest {

    private static final Instant T0 = Instant.parse("2026-12-13T10:00:00Z");
    private static final Instant T1 = Instant.parse("2026-12-13T10:05:00Z");

    @Mock
    private ScreenAdminAuthorizationPort adminAuthorizationPort;
    @Mock
    private ScreenTitleRepositoryPort titleRepository;
    @Mock
    private ScreenEntryRepositoryPort entryRepository;
    @Mock
    private ScreenEntryCharacterRepositoryPort characterRepository;
    @Mock
    private ScreenWikiCharacterAdminPort wikiAdminPort;
    @Mock
    private IdGeneratorPort idGeneratorPort;
    @Mock
    private ClockPort clockPort;

    private ReplaceScreenEntryCharactersUseCase useCase;
    private UUID titleId;
    private UUID entryId;
    private ScreenEntry draftEntry;

    @BeforeEach
    void setUp() {
        ScreenEntryCharacterSnapshotReader snapshotReader = new ScreenEntryCharacterSnapshotReader(
                titleRepository, entryRepository, characterRepository
        );
        ScreenEntryCharacterReplacementTxExecutor txExecutor = new ScreenEntryCharacterReplacementTxExecutor(
                titleRepository, entryRepository, characterRepository, idGeneratorPort, clockPort
        );
        useCase = new ReplaceScreenEntryCharactersUseCase(
                adminAuthorizationPort, snapshotReader, wikiAdminPort, txExecutor
        );
        titleId = UUID.randomUUID();
        entryId = UUID.randomUUID();
        draftEntry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", T0);
    }

    @Test
    @DisplayName("Enforces Admin authorization FIRST even before token or list validation")
    void shouldFailClosedOnUnauthorizedCallerBeforeValidation() {
        doThrow(new AccessDeniedException("Forbidden")).when(adminAuthorizationPort).requireAdminAccess();

        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, "bad", null)))
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(titleRepository, entryRepository, characterRepository, wikiAdminPort);
    }

    @Test
    @DisplayName("Rejects ambient active transaction fail-fast before any DB or Wiki work")
    void shouldRejectActiveAmbientTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(
                    titleId, entryId, ScreenEntryCharacterStateToken.encode(entryId, 0L), List.of()
            ))).isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(adminAuthorizationPort, entryRepository, characterRepository, wikiAdminPort);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    @DisplayName("Rejects invalid state tokens, null list, null elements, duplicates, and over-limit lists")
    void shouldRejectInvalidTokensAndSelections() {
        String validToken = ScreenEntryCharacterStateToken.encode(entryId, 0L);

        // Missing/cross-entry token
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, "", List.of())))
                .isInstanceOf(InvalidScreenEntryCharacterStateTokenException.class);
        String otherEntryToken = ScreenEntryCharacterStateToken.encode(UUID.randomUUID(), 0L);
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, otherEntryToken, List.of())))
                .isInstanceOf(InvalidScreenEntryCharacterStateTokenException.class);

        // Null list != empty list
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, validToken, null)))
                .isInstanceOf(InvalidScreenEntryCharacterSelectionException.class);

        // Null element
        UUID charA = UUID.randomUUID();
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, validToken, Arrays.asList(charA, null))))
                .isInstanceOf(InvalidScreenEntryCharacterSelectionException.class);

        // Duplicate IDs rejected without silent deduplication
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, validToken, List.of(charA, charA))))
                .isInstanceOf(InvalidScreenEntryCharacterSelectionException.class)
                .satisfies(ex -> assertThat(((InvalidScreenEntryCharacterSelectionException) ex).getInvalidWikiArticleIds())
                        .containsExactly(charA));

        // Exceeding MAX_CHARACTERS_PER_ENTRY rejected
        List<UUID> oversized = new ArrayList<>();
        for (int i = 0; i <= ReplaceScreenEntryCharactersUseCase.MAX_CHARACTERS_PER_ENTRY; i++) {
            oversized.add(UUID.randomUUID());
        }
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, validToken, oversized)))
                .isInstanceOf(InvalidScreenEntryCharacterSelectionException.class);

        verifyNoInteractions(titleRepository, entryRepository, characterRepository, wikiAdminPort);
    }

    @Test
    @DisplayName("Rejects missing title, missing/wrong-title entry, archived entry, and stale revision in Phase A before calling Wiki")
    void shouldRejectOwnershipArchivedAndStaleRevisionBeforeWiki() {
        UUID charA = UUID.randomUUID();
        String token0 = ScreenEntryCharacterStateToken.encode(entryId, 0L);

        when(entryRepository.findById(entryId)).thenReturn(Optional.empty());
        when(titleRepository.existsById(titleId)).thenReturn(false);
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, token0, List.of(charA))))
                .isInstanceOf(ScreenTitleNotFoundException.class);

        when(titleRepository.existsById(titleId)).thenReturn(true);
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, token0, List.of(charA))))
                .isInstanceOf(ScreenEntryNotFoundException.class);

        // Archived entry rejected before Wiki
        ScreenEntry archived = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", T0);
        archived.archive(T0);
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(archived));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(0L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of());

        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, token0, List.of(charA))))
                .isInstanceOf(ScreenEntryCharacterConflictException.class)
                .satisfies(ex -> assertThat(((ScreenEntryCharacterConflictException) ex).getReason())
                        .isEqualTo(ConflictReason.ENTRY_ARCHIVED));

        // Stale revision rejected before Wiki
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(3L));
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, token0, List.of(charA))))
                .isInstanceOf(ScreenEntryCharacterConflictException.class)
                .satisfies(ex -> {
                    ScreenEntryCharacterConflictException conflict = (ScreenEntryCharacterConflictException) ex;
                    assertThat(conflict.getReason()).isEqualTo(ConflictReason.STALE_STATE_TOKEN);
                    assertThat(conflict.getExpectedRevision()).isEqualTo(0L);
                    assertThat(conflict.getActualRevision()).isEqualTo(3L);
                });

        verifyNoInteractions(wikiAdminPort);
        verify(entryRepository, never()).findByIdForUpdate(any());
    }

    @Test
    @DisplayName("Initial attach on DRAFT entry validates new IDs, saves dense order 0..N-1, and advances revision 0 -> 1")
    @SuppressWarnings("unchecked")
    void shouldAttachInitialCharactersAndAdvanceRevision() {
        UUID wikiA = UUID.randomUUID();
        UUID wikiB = UUID.randomUUID();
        UUID assocA = UUID.randomUUID();
        UUID assocB = UUID.randomUUID();
        String token0 = ScreenEntryCharacterStateToken.encode(entryId, 0L);

        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(0L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(wikiAdminPort.findEligibleCharacterIds(List.of(wikiA, wikiB))).thenReturn(Set.of(wikiA, wikiB));

        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevisionForUpdate(entryId)).thenReturn(Optional.of(0L));
        when(characterRepository.findByScreenEntryIdForUpdate(entryId)).thenReturn(List.of());
        when(clockPort.now()).thenReturn(T1);
        when(idGeneratorPort.generate()).thenReturn(assocA, assocB);
        when(characterRepository.saveAll(any())).thenAnswer(inv -> new ArrayList<>((Collection<ScreenEntryCharacter>) inv.getArgument(0)));
        when(characterRepository.advanceCharacterRevision(entryId, 0L)).thenReturn(true);

        ReplaceScreenEntryCharactersResultDTO result = useCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entryId, token0, List.of(wikiA, wikiB))
        );

        assertThat(result.mutated()).isTrue();
        assertThat(result.characterRevision()).isEqualTo(1L);
        assertThat(result.stateToken()).isEqualTo(ScreenEntryCharacterStateToken.encode(entryId, 1L));
        assertThat(result.items()).hasSize(2);
        assertThat(result.items().get(0).associationId()).isEqualTo(assocA);
        assertThat(result.items().get(0).wikiArticleId()).isEqualTo(wikiA);
        assertThat(result.items().get(0).displayOrder()).isEqualTo(0);
        assertThat(result.items().get(1).associationId()).isEqualTo(assocB);
        assertThat(result.items().get(1).wikiArticleId()).isEqualTo(wikiB);
        assertThat(result.items().get(1).displayOrder()).isEqualTo(1);
        verify(characterRepository, never()).deleteByScreenEntryIdAndIds(any(), any());
    }

    @Test
    @DisplayName("Minimal diff on PUBLISHED entry keeps untouched row out of saveAll, reorders retained row preserving identity/createdAt, deletes removed, and validates ONLY newly added ID")
    @SuppressWarnings("unchecked")
    void shouldApplyMinimalDiffAndValidateOnlyNewlyAddedCharacters() {
        ScreenEntry published = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", T0);
        published.publish(T0);

        UUID wikiStaleKept = UUID.randomUUID(); // e.g., became DRAFT in Wiki, kept at order 0
        UUID wikiRemoved = UUID.randomUUID();
        UUID wikiReordered = UUID.randomUUID();
        UUID wikiNewEligible = UUID.randomUUID();

        UUID assocKept = UUID.randomUUID();
        UUID assocRemoved = UUID.randomUUID();
        UUID assocReordered = UUID.randomUUID();
        UUID assocNew = UUID.randomUUID();

        ScreenEntryCharacter rowKept = ScreenEntryCharacter.create(assocKept, entryId, wikiStaleKept, 0, T0);
        ScreenEntryCharacter rowRemoved = ScreenEntryCharacter.create(assocRemoved, entryId, wikiRemoved, 1, T0);
        ScreenEntryCharacter rowReordered = ScreenEntryCharacter.create(assocReordered, entryId, wikiReordered, 2, T0);

        when(entryRepository.findById(entryId)).thenReturn(Optional.of(published));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(5L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of(rowKept, rowRemoved, rowReordered));
        // ONLY wikiNewEligible must be checked against Wiki!
        when(wikiAdminPort.findEligibleCharacterIds(List.of(wikiNewEligible))).thenReturn(Set.of(wikiNewEligible));

        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(published));
        when(characterRepository.findCharacterRevisionForUpdate(entryId)).thenReturn(Optional.of(5L));
        when(characterRepository.findByScreenEntryIdForUpdate(entryId)).thenReturn(List.of(rowKept, rowRemoved, rowReordered));
        when(clockPort.now()).thenReturn(T1);
        when(idGeneratorPort.generate()).thenReturn(assocNew);
        when(characterRepository.saveAll(any())).thenAnswer(inv -> new ArrayList<>((Collection<ScreenEntryCharacter>) inv.getArgument(0)));
        when(characterRepository.advanceCharacterRevision(entryId, 5L)).thenReturn(true);

        String token5 = ScreenEntryCharacterStateToken.encode(entryId, 5L);
        ReplaceScreenEntryCharactersResultDTO result = useCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entryId, token5, List.of(wikiStaleKept, wikiReordered, wikiNewEligible)
        ));

        verify(wikiAdminPort).findEligibleCharacterIds(List.of(wikiNewEligible));
        verify(characterRepository).deleteByScreenEntryIdAndIds(entryId, List.of(assocRemoved));

        ArgumentCaptor<Collection<ScreenEntryCharacter>> saveCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(characterRepository).saveAll(saveCaptor.capture());
        List<ScreenEntryCharacter> savedRows = new ArrayList<>(saveCaptor.getValue());
        // Untouched rowKept MUST NOT be in saveAll!
        assertThat(savedRows).extracting(ScreenEntryCharacter::getId).containsExactly(assocReordered, assocNew);
        assertThat(savedRows.get(0).getCreatedAt()).isEqualTo(T0);
        assertThat(savedRows.get(0).getUpdatedAt()).isEqualTo(T1);
        assertThat(savedRows.get(0).getDisplayOrder()).isEqualTo(1);

        assertThat(result.mutated()).isTrue();
        assertThat(result.entryStatus()).isEqualTo(ScreenPublicationStatus.PUBLISHED);
        assertThat(result.characterRevision()).isEqualTo(6L);
        assertThat(result.items()).hasSize(3);
        assertThat(result.items().get(0).associationId()).isEqualTo(assocKept);
        assertThat(result.items().get(0).updatedAt()).isEqualTo(T0); // unchanged updatedAt preserved!
        assertThat(result.items().get(1).associationId()).isEqualTo(assocReordered);
        assertThat(result.items().get(2).associationId()).isEqualTo(assocNew);
    }

    @Test
    @DisplayName("Pure reorder and explicit clear-all make ZERO Wiki calls, and logical no-op performs ZERO writes and ZERO revision increment")
    @SuppressWarnings("unchecked")
    void shouldHandlePureReorderClearAllAndNoOp() {
        UUID wikiA = UUID.randomUUID();
        UUID wikiB = UUID.randomUUID();
        UUID assocA = UUID.randomUUID();
        UUID assocB = UUID.randomUUID();

        ScreenEntryCharacter rowA = ScreenEntryCharacter.create(assocA, entryId, wikiA, 0, T0);
        ScreenEntryCharacter rowB = ScreenEntryCharacter.create(assocB, entryId, wikiB, 1, T0);
        String token2 = ScreenEntryCharacterStateToken.encode(entryId, 2L);

        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(2L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of(rowA, rowB));
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevisionForUpdate(entryId)).thenReturn(Optional.of(2L));
        when(characterRepository.findByScreenEntryIdForUpdate(entryId)).thenReturn(List.of(rowA, rowB));

        // 1. Exact logical no-op -> zero Wiki, zero writes, zero revision bump
        ReplaceScreenEntryCharactersResultDTO noOp = useCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entryId, token2, List.of(wikiA, wikiB))
        );
        assertThat(noOp.mutated()).isFalse();
        assertThat(noOp.characterRevision()).isEqualTo(2L);
        assertThat(noOp.stateToken()).isEqualTo(token2);
        verifyNoInteractions(wikiAdminPort);
        verify(characterRepository, never()).deleteByScreenEntryIdAndIds(any(), any());
        verify(characterRepository, never()).saveAll(any());
        verify(characterRepository, never()).advanceCharacterRevision(any(), eq(2L));

        // 2. Explicit clear-all -> zero Wiki, deletes both, zero saveAll, advances revision 2 -> 3
        when(clockPort.now()).thenReturn(T1);
        when(characterRepository.advanceCharacterRevision(entryId, 2L)).thenReturn(true);
        ReplaceScreenEntryCharactersResultDTO cleared = useCase.execute(
                new ReplaceScreenEntryCharactersCommand(titleId, entryId, token2, List.of())
        );
        assertThat(cleared.mutated()).isTrue();
        assertThat(cleared.items()).isEmpty();
        assertThat(cleared.characterRevision()).isEqualTo(3L);
        verify(characterRepository).deleteByScreenEntryIdAndIds(entryId, List.of(assocA, assocB));
        verify(characterRepository, never()).saveAll(any());
        verifyNoInteractions(wikiAdminPort);
    }

    @Test
    @DisplayName("Rejects ineligible newly added Wiki characters and fails closed on Wiki lookup outage with zero Phase B locks")
    void shouldRejectIneligibleNewCharactersAndFailClosedOnWikiOutage() {
        UUID wikiGood = UUID.randomUUID();
        UUID wikiDraftOrMissing = UUID.randomUUID();
        String token0 = ScreenEntryCharacterStateToken.encode(entryId, 0L);

        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(0L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(wikiAdminPort.findEligibleCharacterIds(List.of(wikiGood, wikiDraftOrMissing)))
                .thenReturn(Set.of(wikiGood));

        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entryId, token0, List.of(wikiGood, wikiDraftOrMissing)
        )))
                .isInstanceOf(InvalidScreenEntryCharacterSelectionException.class)
                .satisfies(ex -> assertThat(((InvalidScreenEntryCharacterSelectionException) ex).getInvalidWikiArticleIds())
                        .containsExactly(wikiDraftOrMissing));

        when(wikiAdminPort.findEligibleCharacterIds(List.of(wikiGood)))
                .thenThrow(new ScreenWikiCharacterLookupException("Wiki timeout"));
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(
                titleId, entryId, token0, List.of(wikiGood)
        ))).isInstanceOf(ScreenWikiCharacterLookupException.class);

        verify(entryRepository, never()).findByIdForUpdate(any());
    }

    @Test
    @DisplayName("Phase B authoritatively rejects concurrent archive, concurrent revision bump, and CAS failure")
    void shouldRejectConcurrentArchiveRevisionAdvanceAndCasFailureInPhaseB() {
        UUID wikiA = UUID.randomUUID();
        String token1 = ScreenEntryCharacterStateToken.encode(entryId, 1L);

        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(1L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of());
        when(wikiAdminPort.findEligibleCharacterIds(List.of(wikiA))).thenReturn(Set.of(wikiA));

        // Concurrent archive between Phase A and Phase B
        ScreenEntry archivedByPhaseB = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", T0);
        archivedByPhaseB.archive(T1);
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(archivedByPhaseB));
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, token1, List.of(wikiA))))
                .isInstanceOf(ScreenEntryCharacterConflictException.class)
                .satisfies(ex -> assertThat(((ScreenEntryCharacterConflictException) ex).getReason())
                        .isEqualTo(ConflictReason.ENTRY_ARCHIVED));

        // Concurrent revision bump / ABA between Phase A and Phase B
        when(entryRepository.findByIdForUpdate(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevisionForUpdate(entryId)).thenReturn(Optional.of(3L));
        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, token1, List.of(wikiA))))
                .isInstanceOf(ScreenEntryCharacterConflictException.class)
                .satisfies(ex -> assertThat(((ScreenEntryCharacterConflictException) ex).getReason())
                        .isEqualTo(ConflictReason.STALE_STATE_TOKEN));

        // CAS failure forces CONCURRENT_MODIFICATION (triggering full Spring tx rollback)
        when(characterRepository.findCharacterRevisionForUpdate(entryId)).thenReturn(Optional.of(1L));
        when(characterRepository.findByScreenEntryIdForUpdate(entryId)).thenReturn(List.of());
        when(clockPort.now()).thenReturn(T1);
        when(idGeneratorPort.generate()).thenReturn(UUID.randomUUID());
        when(characterRepository.saveAll(any())).thenReturn(List.of());
        when(characterRepository.advanceCharacterRevision(entryId, 1L)).thenReturn(false);

        assertThatThrownBy(() -> useCase.execute(new ReplaceScreenEntryCharactersCommand(titleId, entryId, token1, List.of(wikiA))))
                .isInstanceOf(ScreenEntryCharacterConflictException.class)
                .satisfies(ex -> assertThat(((ScreenEntryCharacterConflictException) ex).getReason())
                        .isEqualTo(ConflictReason.CONCURRENT_MODIFICATION));
    }
}
