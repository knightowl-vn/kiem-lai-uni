package com.universe.wiki.application.article.query.character;

import com.universe.wiki.application.ports.WikiAdminAuthorizationPort;
import com.universe.wiki.application.ports.WikiArticleQueryPort;
import com.universe.wiki.contracts.dto.character.WikiCharacterAdminDiagnosticDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterDiagnosticState;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;
import com.universe.wiki.contracts.interfaces.WikiCharacterAdminContract;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;

import java.lang.reflect.Field;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("WikiCharacterAdminQueryService Tests")
class WikiCharacterAdminQueryServiceTest {

    @Mock
    private WikiArticleQueryPort wikiArticleQueryPort;

    @Mock
    private WikiAdminAuthorizationPort wikiAdminAuthorizationPort;

    @Captor
    private ArgumentCaptor<Set<UUID>> idsCaptor;

    private WikiCharacterAdminQueryService service;

    @BeforeEach
    void setUp() {
        service = new WikiCharacterAdminQueryService(wikiArticleQueryPort, wikiAdminAuthorizationPort);
    }

    // =========================================================================
    // 1. AUTHORIZATION ENFORCEMENT
    // =========================================================================

    @Test
    @DisplayName("Rejects unauthorized callers on both eligibility validation and diagnostics before any DB work")
    void shouldFailClosedWhenCallerIsNotAuthorizedAdmin() {
        doThrow(new AccessDeniedException("Forbidden"))
                .when(wikiAdminAuthorizationPort).requireAdminAccess();

        UUID sampleId = UUID.randomUUID();

        // Even empty/null inputs must fail closed on authorization
        assertThatThrownBy(() -> service.findEligibleCharacterIds(List.of()))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.findEligibleCharacterIds(List.of(sampleId)))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.findCharacterDiagnosticsByIds(null))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> service.findCharacterDiagnosticsByIds(List.of(sampleId)))
                .isInstanceOf(AccessDeniedException.class);

        verifyNoInteractions(wikiArticleQueryPort);
    }

    // =========================================================================
    // 2. LIGHTWEIGHT ATTACHMENT ELIGIBILITY VALIDATION
    // =========================================================================

    @Test
    @DisplayName("Eligibility validation short-circuits empty/null/all-null inputs with zero DB calls")
    void shouldShortCircuitEmptyEligibilityInputs() {
        assertThat(service.findEligibleCharacterIds(null)).isEmpty();
        assertThat(service.findEligibleCharacterIds(List.of())).isEmpty();
        assertThat(service.findEligibleCharacterIds(Arrays.asList(null, null))).isEmpty();

        verify(wikiAdminAuthorizationPort, times(3)).requireAdminAccess();
        verifyNoInteractions(wikiArticleQueryPort);
    }

    @Test
    @DisplayName("Eligibility validation accepts only PUBLISHED CHARACTER IDs, deduplicates input, and reflects lifecycle changes")
    void shouldValidateEligibleCharacterIdsAndReflectLifecycleTransitions() {
        UUID publishedCharId = UUID.randomUUID();
        UUID draftCharId = UUID.randomUUID();
        UUID archivedCharId = UUID.randomUUID();
        UUID nonCharId = UUID.randomUUID();
        UUID missingId = UUID.randomUUID();

        List<UUID> input = Arrays.asList(
                publishedCharId, null, draftCharId, publishedCharId, archivedCharId, nonCharId, missingId
        );

        // First lookup: publishedCharId is PUBLISHED CHARACTER
        when(wikiArticleQueryPort.findPublishedCharacterIdsByIds(any()))
                .thenReturn(Set.of(publishedCharId))
                // Second lookup after article is unpublished/archived or reclassified
                .thenReturn(Set.of());

        Set<UUID> first = service.findEligibleCharacterIds(input);
        assertThat(first).containsExactly(publishedCharId);

        verify(wikiArticleQueryPort, times(1)).findPublishedCharacterIdsByIds(idsCaptor.capture());
        assertThat(idsCaptor.getValue()).containsExactly(publishedCharId, draftCharId, archivedCharId, nonCharId, missingId);

        // Full content or list-item methods are never invoked
        verify(wikiArticleQueryPort, never()).findDetailById(any());
        verify(wikiArticleQueryPort, never()).findPublishedById(any());

        // Second lookup reflects current post-transition eligibility
        Set<UUID> afterTransition = service.findEligibleCharacterIds(List.of(publishedCharId));
        assertThat(afterTransition).isEmpty();
    }

    @Test
    @DisplayName("Eligibility validation enforces 100 distinct ID limit without silent truncation")
    void shouldEnforceBatchBoundOnEligibilityValidation() {
        List<UUID> hundredWithDupes = new ArrayList<>();
        for (int i = 0; i < WikiCharacterAdminContract.MAX_BATCH_IDS; i++) {
            hundredWithDupes.add(UUID.randomUUID());
        }
        hundredWithDupes.add(hundredWithDupes.get(0));

        when(wikiArticleQueryPort.findPublishedCharacterIdsByIds(any())).thenReturn(Set.of());
        assertThat(service.findEligibleCharacterIds(hundredWithDupes)).isEmpty();

        List<UUID> overLimit = new ArrayList<>(hundredWithDupes);
        overLimit.add(UUID.randomUUID());
        assertThatThrownBy(() -> service.findEligibleCharacterIds(overLimit))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("100");
        verify(wikiArticleQueryPort, times(1)).findPublishedCharacterIdsByIds(any());
    }

    @Test
    @DisplayName("Admin service has structurally zero dependency on Media or cover delivery ports")
    void shouldHaveZeroMediaOrCoverPortDependencies() {
        for (Field field : WikiCharacterAdminQueryService.class.getDeclaredFields()) {
            String typeName = field.getType().getName();
            assertThat(typeName).doesNotContain("Media");
            assertThat(typeName).doesNotContain("Cover");
        }
    }

    // =========================================================================
    // 3. ADMIN STALE-REFERENCE DIAGNOSTICS
    // =========================================================================

    @Test
    @DisplayName("Diagnostics distinguishes ELIGIBLE, DRAFT_CHARACTER, ARCHIVED_CHARACTER, NON_CHARACTER, and MISSING")
    void shouldClassifyAllFiveDiagnosticStates() {
        UUID eligibleId = UUID.randomUUID();
        UUID draftId = UUID.randomUUID();
        UUID archivedId = UUID.randomUUID();
        UUID nonCharacterId = UUID.randomUUID();
        UUID missingId = UUID.randomUUID();

        when(wikiArticleQueryPort.findCharacterDiagnosticsByIds(any()))
                .thenReturn(Map.of(
                        eligibleId, new WikiCharacterDiagnosticRecord(eligibleId, "Trần Bình An", "CHARACTER", "PUBLISHED"),
                        draftId, new WikiCharacterDiagnosticRecord(draftId, "Nhân Vật Nháp", "CHARACTER", "DRAFT"),
                        archivedId, new WikiCharacterDiagnosticRecord(archivedId, "Nhân Vật Cũ", "CHARACTER", "ARCHIVED"),
                        nonCharacterId, new WikiCharacterDiagnosticRecord(nonCharacterId, "Ly Châu Động Thiên", "LOCATION", "PUBLISHED")
                ));

        Map<UUID, WikiCharacterAdminDiagnosticDTO> result = service.findCharacterDiagnosticsByIds(
                Arrays.asList(eligibleId, draftId, null, archivedId, nonCharacterId, missingId, eligibleId)
        );

        assertThat(result.keySet()).containsExactly(eligibleId, draftId, archivedId, nonCharacterId, missingId);

        WikiCharacterAdminDiagnosticDTO eligible = result.get(eligibleId);
        assertThat(eligible.state()).isEqualTo(WikiCharacterDiagnosticState.ELIGIBLE);
        assertThat(eligible.isEligible()).isTrue();
        assertThat(eligible.title()).isEqualTo("Trần Bình An");
        assertThat(eligible.articleType()).isEqualTo("CHARACTER");
        assertThat(eligible.status()).isEqualTo("PUBLISHED");

        WikiCharacterAdminDiagnosticDTO draft = result.get(draftId);
        assertThat(draft.state()).isEqualTo(WikiCharacterDiagnosticState.DRAFT_CHARACTER);
        assertThat(draft.isEligible()).isFalse();
        assertThat(draft.status()).isEqualTo("DRAFT");

        WikiCharacterAdminDiagnosticDTO archived = result.get(archivedId);
        assertThat(archived.state()).isEqualTo(WikiCharacterDiagnosticState.ARCHIVED_CHARACTER);
        assertThat(archived.isEligible()).isFalse();
        assertThat(archived.status()).isEqualTo("ARCHIVED");

        WikiCharacterAdminDiagnosticDTO nonChar = result.get(nonCharacterId);
        assertThat(nonChar.state()).isEqualTo(WikiCharacterDiagnosticState.NON_CHARACTER);
        assertThat(nonChar.isEligible()).isFalse();
        assertThat(nonChar.articleType()).isEqualTo("LOCATION");
        assertThat(nonChar.status()).isEqualTo("PUBLISHED");

        WikiCharacterAdminDiagnosticDTO missing = result.get(missingId);
        assertThat(missing.state()).isEqualTo(WikiCharacterDiagnosticState.MISSING);
        assertThat(missing.isEligible()).isFalse();
        assertThat(missing.title()).isNull();
        assertThat(missing.articleType()).isNull();
        assertThat(missing.status()).isNull();
    }

    @Test
    @DisplayName("Diagnostics propagates lookup failures instead of misreporting them as MISSING")
    void shouldDistinguishLookupFailureFromMissingArticle() {
        UUID existingId = UUID.randomUUID();
        when(wikiArticleQueryPort.findCharacterDiagnosticsByIds(Set.of(existingId)))
                .thenThrow(new IllegalStateException("Transient persistence error"));

        assertThatThrownBy(() -> service.findCharacterDiagnosticsByIds(List.of(existingId)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Transient persistence error");
    }

    @Test
    @DisplayName("Diagnostics DTO and Public summary DTO expose strictly minimal scoped fields")
    void shouldExposeOnlyMinimalContractFieldsWithoutBodyOrPrivateMediaLeakage() {
        List<String> diagnosticFields = Arrays.stream(WikiCharacterAdminDiagnosticDTO.class.getRecordComponents())
                .map(RecordComponent::getName)
                .toList();
        assertThat(diagnosticFields).containsExactly("articleId", "state", "title", "articleType", "status");
        assertThat(diagnosticFields).doesNotContain("content", "summary", "coverMediaAssetId", "displayCoverImageUrl");

        List<String> publicSummaryFields = Arrays.stream(WikiPublicCharacterSummaryDTO.class.getRecordComponents())
                .map(RecordComponent::getName)
                .toList();
        assertThat(publicSummaryFields).doesNotContain("status", "state", "content", "updatedBy", "contentVersion");
    }
}
