package com.universe.screen.application.usecase;

import com.universe.screen.application.dto.AdminScreenEntryCharacterListDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterStateToken;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterAdminDiagnosticDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterDiagnosticState;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.ports.ScreenAdminAuthorizationPort;
import com.universe.screen.application.ports.ScreenEntryCharacterRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenWikiCharacterAdminPort;
import com.universe.screen.application.ports.ScreenWikiCharacterPublicPort;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryCharacter;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPublicationStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("GetAdminScreenEntryCharactersUseCase Unit Tests")
class GetAdminScreenEntryCharactersUseCaseTest {

    private static final Instant T0 = Instant.parse("2026-12-13T10:00:00Z");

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
    private ScreenWikiCharacterPublicPort wikiPublicPort;

    private GetAdminScreenEntryCharactersUseCase useCase;
    private UUID titleId;
    private UUID entryId;
    private ScreenEntry draftEntry;

    @BeforeEach
    void setUp() {
        ScreenEntryCharacterSnapshotReader snapshotReader = new ScreenEntryCharacterSnapshotReader(
                titleRepository, entryRepository, characterRepository
        );
        useCase = new GetAdminScreenEntryCharactersUseCase(
                adminAuthorizationPort, snapshotReader, wikiAdminPort, wikiPublicPort
        );
        titleId = UUID.randomUUID();
        entryId = UUID.randomUUID();
        draftEntry = ScreenEntry.createDraft(entryId, titleId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", T0);
    }

    @Test
    @DisplayName("Rejects active ambient transaction fail-fast before auth, DB, or Wiki work")
    void shouldRejectActiveAmbientTransaction() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> useCase.execute(titleId, entryId))
                    .isInstanceOf(IllegalStateException.class);
            verifyNoInteractions(adminAuthorizationPort, titleRepository, entryRepository, characterRepository, wikiAdminPort, wikiPublicPort);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test
    @DisplayName("Enforces Admin authorization first with zero DB or Wiki calls")
    void shouldFailClosedWhenUnauthorized() {
        doThrow(new AccessDeniedException("Forbidden")).when(adminAuthorizationPort).requireAdminAccess();

        assertThatThrownBy(() -> useCase.execute(titleId, entryId))
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(titleRepository, entryRepository, characterRepository, wikiAdminPort, wikiPublicPort);
    }

    @Test
    @DisplayName("Validates title existence and entry ownership")
    void shouldValidateTitleAndEntryOwnership() {
        when(entryRepository.findById(entryId)).thenReturn(Optional.empty());
        when(titleRepository.existsById(titleId)).thenReturn(false);
        assertThatThrownBy(() -> useCase.execute(titleId, entryId))
                .isInstanceOf(ScreenTitleNotFoundException.class);

        when(titleRepository.existsById(titleId)).thenReturn(true);
        assertThatThrownBy(() -> useCase.execute(titleId, entryId))
                .isInstanceOf(ScreenEntryNotFoundException.class);

        ScreenEntry otherTitleEntry = ScreenEntry.createDraft(
                entryId, UUID.randomUUID(), "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", T0
        );
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(otherTitleEntry));
        assertThatThrownBy(() -> useCase.execute(titleId, entryId))
                .isInstanceOf(ScreenEntryNotFoundException.class);
        verifyNoInteractions(wikiAdminPort, wikiPublicPort);
    }

    @Test
    @DisplayName("Empty association list returns coherent state token and editable flag with zero Wiki/Media calls")
    void shouldShortCircuitEmptyListWithZeroWikiCalls() {
        draftEntry.archive(T0);
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(4L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of());

        AdminScreenEntryCharacterListDTO result = useCase.execute(titleId, entryId);

        assertThat(result.titleId()).isEqualTo(titleId);
        assertThat(result.entryId()).isEqualTo(entryId);
        assertThat(result.entryStatus()).isEqualTo(ScreenPublicationStatus.ARCHIVED);
        assertThat(result.editable()).isFalse();
        assertThat(result.characterRevision()).isEqualTo(4L);
        assertThat(result.stateToken()).isEqualTo(ScreenEntryCharacterStateToken.encode(entryId, 4L));
        assertThat(result.items()).isEmpty();
        assertThat(result.staleCount()).isZero();
        assertThat(result.wikiDiagnosticsUnavailable()).isFalse();
        verifyNoInteractions(wikiAdminPort, wikiPublicPort);
    }

    @Test
    @DisplayName("Classifies all 5 Wiki diagnostic states and fetches public portraits ONLY for ELIGIBLE characters")
    void shouldClassifyAllFiveDiagnosticStatesAndFetchPortraitsOnlyForEligible() {
        UUID wikiElig = UUID.randomUUID();
        UUID wikiDraft = UUID.randomUUID();
        UUID wikiArch = UUID.randomUUID();
        UUID wikiNonChar = UUID.randomUUID();
        UUID wikiMissing = UUID.randomUUID();
        UUID coverId = UUID.randomUUID();

        List<ScreenEntryCharacter> rows = List.of(
                ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wikiElig, 0, T0),
                ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wikiDraft, 1, T0),
                ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wikiArch, 2, T0),
                ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wikiNonChar, 3, T0),
                ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wikiMissing, 4, T0)
        );

        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(7L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(rows);

        Map<UUID, ScreenWikiCharacterAdminDiagnosticDTO> diagnostics = new LinkedHashMap<>();
        diagnostics.put(wikiElig, new ScreenWikiCharacterAdminDiagnosticDTO(wikiElig, ScreenWikiCharacterDiagnosticState.ELIGIBLE, "Trần Bình An", "CHARACTER", "PUBLISHED"));
        diagnostics.put(wikiDraft, new ScreenWikiCharacterAdminDiagnosticDTO(wikiDraft, ScreenWikiCharacterDiagnosticState.DRAFT_CHARACTER, "Nháp", "CHARACTER", "DRAFT"));
        diagnostics.put(wikiArch, new ScreenWikiCharacterAdminDiagnosticDTO(wikiArch, ScreenWikiCharacterDiagnosticState.ARCHIVED_CHARACTER, "Lưu trữ", "CHARACTER", "ARCHIVED"));
        diagnostics.put(wikiNonChar, new ScreenWikiCharacterAdminDiagnosticDTO(wikiNonChar, ScreenWikiCharacterDiagnosticState.NON_CHARACTER, "Ly Châu Động Thiên", "LOCATION", "PUBLISHED"));
        diagnostics.put(wikiMissing, new ScreenWikiCharacterAdminDiagnosticDTO(wikiMissing, ScreenWikiCharacterDiagnosticState.MISSING, null, null, null));

        when(wikiAdminPort.findCharacterDiagnosticsByIds(List.of(wikiElig, wikiDraft, wikiArch, wikiNonChar, wikiMissing)))
                .thenReturn(diagnostics);
        when(wikiPublicPort.findPublishedCharactersByIds(List.of(wikiElig)))
                .thenReturn(Map.of(wikiElig, new ScreenPublicWikiCharacterSummaryDTO(
                        wikiElig, "Trần Bình An", "/wiki/character/tran-binh-an", coverId,
                        "https://cdn.example/w300.webp", "/media/assets/" + coverId + "/content", 40, 20
                )));

        AdminScreenEntryCharacterListDTO result = useCase.execute(titleId, entryId);

        verify(wikiPublicPort).findPublishedCharactersByIds(List.of(wikiElig));
        assertThat(result.editable()).isTrue();
        assertThat(result.characterRevision()).isEqualTo(7L);
        assertThat(result.staleCount()).isEqualTo(4);
        assertThat(result.wikiDiagnosticsUnavailable()).isFalse();
        assertThat(result.portraitEnrichmentUnavailable()).isFalse();
        assertThat(result.items()).hasSize(5);

        assertThat(result.items().get(0).diagnosticState()).isEqualTo(ScreenWikiCharacterDiagnosticState.ELIGIBLE);
        assertThat(result.items().get(0).isEligible()).isTrue();
        assertThat(result.items().get(0).isStale()).isFalse();
        assertThat(result.items().get(0).canonicalUrl()).isEqualTo("/wiki/character/tran-binh-an");
        assertThat(result.items().get(0).displayCoverImageUrl()).isEqualTo("https://cdn.example/w300.webp");
        assertThat(result.items().get(0).coverObjectPosition()).isEqualTo("40% 20%");

        assertThat(result.items().get(1).diagnosticState()).isEqualTo(ScreenWikiCharacterDiagnosticState.DRAFT_CHARACTER);
        assertThat(result.items().get(1).isStale()).isTrue();
        assertThat(result.items().get(1).displayCoverImageUrl()).isNull();

        assertThat(result.items().get(2).diagnosticState()).isEqualTo(ScreenWikiCharacterDiagnosticState.ARCHIVED_CHARACTER);
        assertThat(result.items().get(3).diagnosticState()).isEqualTo(ScreenWikiCharacterDiagnosticState.NON_CHARACTER);
        assertThat(result.items().get(4).diagnosticState()).isEqualTo(ScreenWikiCharacterDiagnosticState.MISSING);
        assertThat(result.items().get(4).title()).isNull();
    }

    @Test
    @DisplayName("Skips public portrait lookup completely when all associations are stale")
    void shouldSkipPublicPortraitLookupWhenNoEligibleItemsExist() {
        UUID wikiDraft = UUID.randomUUID();
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(2L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of(
                ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wikiDraft, 0, T0)
        ));
        when(wikiAdminPort.findCharacterDiagnosticsByIds(List.of(wikiDraft))).thenReturn(Map.of(
                wikiDraft, new ScreenWikiCharacterAdminDiagnosticDTO(wikiDraft, ScreenWikiCharacterDiagnosticState.DRAFT_CHARACTER, "Nháp", "CHARACTER", "DRAFT")
        ));

        AdminScreenEntryCharacterListDTO result = useCase.execute(titleId, entryId);

        assertThat(result.staleCount()).isEqualTo(1);
        verifyNoInteractions(wikiPublicPort);
    }

    @Test
    @DisplayName("Transient Wiki diagnostics outage marks rows UNAVAILABLE without misclassifying as MISSING or wiping list")
    void shouldDegradeToUnavailableOnTransientWikiDiagnosticsOutage() {
        UUID wikiA = UUID.randomUUID();
        UUID assocA = UUID.randomUUID();
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(5L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of(
                ScreenEntryCharacter.create(assocA, entryId, wikiA, 0, T0)
        ));
        when(wikiAdminPort.findCharacterDiagnosticsByIds(List.of(wikiA)))
                .thenThrow(new ScreenWikiCharacterLookupException("Wiki DB unreachable"));

        AdminScreenEntryCharacterListDTO result = useCase.execute(titleId, entryId);

        assertThat(result.wikiDiagnosticsUnavailable()).isTrue();
        assertThat(result.staleCount()).isZero();
        assertThat(result.stateToken()).isEqualTo(ScreenEntryCharacterStateToken.encode(entryId, 5L));
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).associationId()).isEqualTo(assocA);
        assertThat(result.items().get(0).diagnosticState()).isEqualTo(ScreenWikiCharacterDiagnosticState.UNAVAILABLE);
        assertThat(result.items().get(0).isUnavailable()).isTrue();
        assertThat(result.items().get(0).isStale()).isFalse();
        verifyNoInteractions(wikiPublicPort);
    }

    @Test
    @DisplayName("Transient portrait enrichment outage preserves diagnostics and AccessDeniedException propagates untouched")
    void shouldHandlePortraitOutageAndPropagateAccessDenied() {
        UUID wikiA = UUID.randomUUID();
        when(entryRepository.findById(entryId)).thenReturn(Optional.of(draftEntry));
        when(characterRepository.findCharacterRevision(entryId)).thenReturn(Optional.of(1L));
        when(characterRepository.findByScreenEntryId(entryId)).thenReturn(List.of(
                ScreenEntryCharacter.create(UUID.randomUUID(), entryId, wikiA, 0, T0)
        ));
        when(wikiAdminPort.findCharacterDiagnosticsByIds(List.of(wikiA))).thenReturn(Map.of(
                wikiA, new ScreenWikiCharacterAdminDiagnosticDTO(wikiA, ScreenWikiCharacterDiagnosticState.ELIGIBLE, "Trần Bình An", "CHARACTER", "PUBLISHED")
        ));
        when(wikiPublicPort.findPublishedCharactersByIds(List.of(wikiA)))
                .thenThrow(new ScreenWikiCharacterLookupException("Media timeout"));

        AdminScreenEntryCharacterListDTO result = useCase.execute(titleId, entryId);
        assertThat(result.wikiDiagnosticsUnavailable()).isFalse();
        assertThat(result.portraitEnrichmentUnavailable()).isTrue();
        assertThat(result.items().get(0).isEligible()).isTrue();
        assertThat(result.items().get(0).title()).isEqualTo("Trần Bình An");
        assertThat(result.items().get(0).displayCoverImageUrl()).isNull();

        when(wikiAdminPort.findCharacterDiagnosticsByIds(List.of(wikiA)))
                .thenThrow(new AccessDeniedException("Wiki Admin forbidden"));
        assertThatThrownBy(() -> useCase.execute(titleId, entryId))
                .isInstanceOf(AccessDeniedException.class);
    }
}
