package com.universe.screen.infrastructure.wiki;

import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterAdminDiagnosticDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterDiagnosticState;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchResultDTO;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.infrastructure.security.SpringSecurityScreenAdminAuthorizationAdapter;
import com.universe.wiki.contracts.dto.character.WikiCharacterAdminDiagnosticDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterDiagnosticState;
import com.universe.wiki.contracts.dto.character.WikiCharacterSearchItemDTO;
import com.universe.wiki.contracts.dto.character.WikiCharacterSearchResultDTO;
import com.universe.wiki.contracts.dto.character.WikiPublicCharacterSummaryDTO;
import com.universe.wiki.contracts.interfaces.WikiCharacterAdminContract;
import com.universe.wiki.contracts.interfaces.WikiCharacterPublicContract;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("Screen Wiki Character Adapters & Security Adapter Unit Tests")
class ScreenWikiCharacterAdaptersTest {

    @Mock
    private WikiCharacterPublicContract publicContract;

    @Mock
    private WikiCharacterAdminContract adminContract;

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Public adapter short-circuits blank search, clamps limit, maps DTOs, and translates transient failures")
    void shouldHandlePublicSearchAndFailureTranslation() {
        ScreenWikiCharacterPublicAdapter adapter = new ScreenWikiCharacterPublicAdapter(publicContract);

        // Blank short-circuit
        ScreenWikiCharacterSearchResultDTO blankResult = adapter.searchPublishedCharacters("   ", 10);
        assertThat(blankResult.query()).isEmpty();
        assertThat(blankResult.items()).isEmpty();
        verifyNoInteractions(publicContract);

        UUID charId = UUID.randomUUID();
        UUID coverId = UUID.randomUUID();
        WikiPublicCharacterSummaryDTO wikiSummary = new WikiPublicCharacterSummaryDTO(
                charId,
                "Trần Bình An",
                "/wiki/character/tran-binh-an",
                coverId,
                "https://cdn.example/char.webp",
                "/media/assets/" + coverId + "/content",
                45,
                25
        );
        when(publicContract.searchPublishedCharacters("Bình An", 20))
                .thenReturn(new WikiCharacterSearchResultDTO(
                        "Bình An",
                        List.of(new WikiCharacterSearchItemDTO(wikiSummary, "Tiểu Bình An"))
                ));

        // Limit > 20 clamped to 20
        ScreenWikiCharacterSearchResultDTO result = adapter.searchPublishedCharacters("Bình An", 99);
        assertThat(result.query()).isEqualTo("Bình An");
        assertThat(result.items()).hasSize(1);
        assertThat(result.items().get(0).matchedAlias()).isEqualTo("Tiểu Bình An");
        assertThat(result.items().get(0).character().wikiArticleId()).isEqualTo(charId);
        assertThat(result.items().get(0).character().canonicalUrl()).isEqualTo("/wiki/character/tran-binh-an");
        assertThat(result.items().get(0).character().coverObjectPosition()).isEqualTo("45% 25%");

        // Limit <= 0 defaults to 20
        adapter.searchPublishedCharacters("Bình An", 0);
        verify(publicContract, times(2)).searchPublishedCharacters("Bình An", 20);

        // Transient failure translates to ScreenWikiCharacterLookupException
        when(publicContract.searchPublishedCharacters("Lỗi", 10)).thenThrow(new RuntimeException("DB timeout"));
        assertThatThrownBy(() -> adapter.searchPublishedCharacters("Lỗi", 10))
                .isInstanceOf(ScreenWikiCharacterLookupException.class)
                .hasCauseInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("Public adapter chunks >100 distinct IDs cleanly without truncation and preserves first-seen order")
    @SuppressWarnings("unchecked")
    void shouldChunkPublicSummaryBatchOverOneHundredWithoutTruncation() {
        ScreenWikiCharacterPublicAdapter adapter = new ScreenWikiCharacterPublicAdapter(publicContract);

        assertThat(adapter.findPublishedCharactersByIds(null)).isEmpty();
        assertThat(adapter.findPublishedCharactersByIds(List.of())).isEmpty();
        verifyNoInteractions(publicContract);

        List<UUID> input = new ArrayList<>();
        List<UUID> expectedDistinct = new ArrayList<>();
        for (int i = 0; i < 205; i++) {
            UUID id = UUID.randomUUID();
            input.add(id);
            expectedDistinct.add(id);
            if (i % 50 == 0) {
                input.add(null);
                input.add(id); // duplicate
            }
        }

        when(publicContract.findPublishedCharactersByIds(any())).thenAnswer(invocation -> {
            Collection<UUID> chunk = invocation.getArgument(0);
            assertThat(chunk).hasSizeLessThanOrEqualTo(WikiCharacterPublicContract.MAX_BATCH_IDS);
            Map<UUID, WikiPublicCharacterSummaryDTO> map = new LinkedHashMap<>();
            for (UUID id : chunk) {
                map.put(id, new WikiPublicCharacterSummaryDTO(
                        id, "Char-" + id, "/wiki/character/" + id, null, null, null, 50, 50
                ));
            }
            return map;
        });

        Map<UUID, ScreenPublicWikiCharacterSummaryDTO> result = adapter.findPublishedCharactersByIds(input);

        ArgumentCaptor<Collection<UUID>> chunkCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(publicContract, times(3)).findPublishedCharactersByIds(chunkCaptor.capture());
        assertThat(chunkCaptor.getAllValues()).extracting(Collection::size).containsExactly(100, 100, 5);
        assertThat(new ArrayList<>(result.keySet())).containsExactlyElementsOf(expectedDistinct);
    }

    @Test
    @DisplayName("Admin adapter chunks >100 IDs for eligibility & diagnostics, maps all 5 states, and preserves fail-closed semantics")
    @SuppressWarnings("unchecked")
    void shouldChunkAdminContractCallsMapAllDiagnosticStatesAndPropagateFailures() {
        ScreenWikiCharacterAdminAdapter adapter = new ScreenWikiCharacterAdminAdapter(adminContract);

        // Empty input still delegates to WikiCharacterAdminContract so Admin auth is enforced fail-closed
        when(adminContract.findEligibleCharacterIds(List.of())).thenReturn(Set.of());
        when(adminContract.findCharacterDiagnosticsByIds(List.of())).thenReturn(Map.of());
        assertThat(adapter.findEligibleCharacterIds(List.of())).isEmpty();
        assertThat(adapter.findCharacterDiagnosticsByIds(List.of())).isEmpty();
        verify(adminContract).findEligibleCharacterIds(List.of());
        verify(adminContract).findCharacterDiagnosticsByIds(List.of());

        // >100 eligibility chunking (205 -> 100, 100, 5)
        List<UUID> ids205 = new ArrayList<>();
        for (int i = 0; i < 205; i++) {
            ids205.add(UUID.randomUUID());
        }
        when(adminContract.findEligibleCharacterIds(any())).thenAnswer(invocation -> {
            Collection<UUID> chunk = invocation.getArgument(0);
            assertThat(chunk).hasSizeLessThanOrEqualTo(WikiCharacterAdminContract.MAX_BATCH_IDS);
            return new LinkedHashSet<>(chunk);
        });
        Set<UUID> eligible = adapter.findEligibleCharacterIds(ids205);
        assertThat(new ArrayList<>(eligible)).containsExactlyElementsOf(ids205);

        ArgumentCaptor<Collection<UUID>> eligCaptor = ArgumentCaptor.forClass(Collection.class);
        verify(adminContract, times(4)).findEligibleCharacterIds(eligCaptor.capture()); // 1 empty + 3 chunks
        assertThat(eligCaptor.getAllValues()).extracting(Collection::size).containsExactly(0, 100, 100, 5);

        // All 5 diagnostic states mapped faithfully
        UUID idElig = UUID.randomUUID();
        UUID idDraft = UUID.randomUUID();
        UUID idArch = UUID.randomUUID();
        UUID idNonChar = UUID.randomUUID();
        UUID idMissing = UUID.randomUUID();
        List<UUID> diagIds = List.of(idElig, idDraft, idArch, idNonChar, idMissing);

        when(adminContract.findCharacterDiagnosticsByIds(diagIds)).thenReturn(Map.of(
                idElig, new WikiCharacterAdminDiagnosticDTO(idElig, WikiCharacterDiagnosticState.ELIGIBLE, "A", "CHARACTER", "PUBLISHED"),
                idDraft, new WikiCharacterAdminDiagnosticDTO(idDraft, WikiCharacterDiagnosticState.DRAFT_CHARACTER, "B", "CHARACTER", "DRAFT"),
                idArch, new WikiCharacterAdminDiagnosticDTO(idArch, WikiCharacterDiagnosticState.ARCHIVED_CHARACTER, "C", "CHARACTER", "ARCHIVED"),
                idNonChar, new WikiCharacterAdminDiagnosticDTO(idNonChar, WikiCharacterDiagnosticState.NON_CHARACTER, "D", "LOCATION", "PUBLISHED"),
                idMissing, new WikiCharacterAdminDiagnosticDTO(idMissing, WikiCharacterDiagnosticState.MISSING, null, null, null)
        ));

        Map<UUID, ScreenWikiCharacterAdminDiagnosticDTO> diagMap = adapter.findCharacterDiagnosticsByIds(diagIds);
        assertThat(diagMap.get(idElig).state()).isEqualTo(ScreenWikiCharacterDiagnosticState.ELIGIBLE);
        assertThat(diagMap.get(idDraft).state()).isEqualTo(ScreenWikiCharacterDiagnosticState.DRAFT_CHARACTER);
        assertThat(diagMap.get(idArch).state()).isEqualTo(ScreenWikiCharacterDiagnosticState.ARCHIVED_CHARACTER);
        assertThat(diagMap.get(idNonChar).state()).isEqualTo(ScreenWikiCharacterDiagnosticState.NON_CHARACTER);
        assertThat(diagMap.get(idMissing).state()).isEqualTo(ScreenWikiCharacterDiagnosticState.MISSING);

        // >100 diagnostics chunking (150 -> 100, 50)
        List<UUID> ids150 = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            ids150.add(UUID.randomUUID());
        }
        when(adminContract.findCharacterDiagnosticsByIds(any())).thenAnswer(invocation -> {
            Collection<UUID> chunk = invocation.getArgument(0);
            assertThat(chunk).hasSizeLessThanOrEqualTo(WikiCharacterAdminContract.MAX_BATCH_IDS);
            Map<UUID, WikiCharacterAdminDiagnosticDTO> map = new LinkedHashMap<>();
            for (UUID id : chunk) {
                map.put(id, new WikiCharacterAdminDiagnosticDTO(
                        id, WikiCharacterDiagnosticState.ELIGIBLE, "Char-" + id, "CHARACTER", "PUBLISHED"
                ));
            }
            return map;
        });
        Map<UUID, ScreenWikiCharacterAdminDiagnosticDTO> chunkedDiag = adapter.findCharacterDiagnosticsByIds(ids150);
        assertThat(new ArrayList<>(chunkedDiag.keySet())).containsExactlyElementsOf(ids150);

        // AccessDeniedException propagates untouched (never wrapped as lookup unavailable)
        UUID deniedId = UUID.randomUUID();
        doThrow(new AccessDeniedException("Forbidden"))
                .when(adminContract).findEligibleCharacterIds(eq(List.of(deniedId)));
        assertThatThrownBy(() -> adapter.findEligibleCharacterIds(List.of(deniedId)))
                .isInstanceOf(AccessDeniedException.class);

        // Infrastructure failure translates to ScreenWikiCharacterLookupException (never converted to MISSING)
        UUID failedId = UUID.randomUUID();
        doThrow(new RuntimeException("Connection lost"))
                .when(adminContract).findCharacterDiagnosticsByIds(eq(List.of(failedId)));
        assertThatThrownBy(() -> adapter.findCharacterDiagnosticsByIds(List.of(failedId)))
                .isInstanceOf(ScreenWikiCharacterLookupException.class);

        // Incomplete contract map omitting a requested ID fails closed instead of fabricating MISSING
        UUID omittedId = UUID.randomUUID();
        org.mockito.Mockito.doReturn(Map.of())
                .when(adminContract).findCharacterDiagnosticsByIds(eq(List.of(omittedId)));
        assertThatThrownBy(() -> adapter.findCharacterDiagnosticsByIds(List.of(omittedId)))
                .isInstanceOf(ScreenWikiCharacterLookupException.class);
    }

    @Test
    @DisplayName("SpringSecurityScreenAdminAuthorizationAdapter enforces fail-closed ADMIN / SUPER_ADMIN access")
    void shouldEnforceFailClosedScreenAdminAuthorization() {
        SpringSecurityScreenAdminAuthorizationAdapter authAdapter = new SpringSecurityScreenAdminAuthorizationAdapter();

        // Unauthenticated
        SecurityContextHolder.clearContext();
        assertThatThrownBy(authAdapter::requireAdminAccess).isInstanceOf(AccessDeniedException.class);

        // Anonymous token
        SecurityContextHolder.getContext().setAuthentication(
                new AnonymousAuthenticationToken("key", "anon", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"))
        );
        assertThatThrownBy(authAdapter::requireAdminAccess).isInstanceOf(AccessDeniedException.class);

        // Ordinary ROLE_USER
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("reader@test.local", "N/A", AuthorityUtils.createAuthorityList("ROLE_USER"))
        );
        assertThatThrownBy(authAdapter::requireAdminAccess).isInstanceOf(AccessDeniedException.class);

        // Unauthenticated Authentication object with ROLE_ADMIN
        UsernamePasswordAuthenticationToken unauthAdmin = new UsernamePasswordAuthenticationToken("admin@test.local", "pw");
        SecurityContextHolder.getContext().setAuthentication(unauthAdmin);
        assertThatThrownBy(authAdapter::requireAdminAccess).isInstanceOf(AccessDeniedException.class);

        // ROLE_ADMIN allowed
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("admin@test.local", "N/A", AuthorityUtils.createAuthorityList("ROLE_ADMIN"))
        );
        assertThatCode(authAdapter::requireAdminAccess).doesNotThrowAnyException();

        // ROLE_SUPER_ADMIN allowed
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("super@test.local", "N/A", AuthorityUtils.createAuthorityList("ROLE_SUPER_ADMIN"))
        );
        assertThatCode(authAdapter::requireAdminAccess).doesNotThrowAnyException();
    }
}
