package com.universe.screen.entry.admin;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.screen.application.commands.ReplaceScreenEntryCharactersCommand;
import com.universe.screen.application.dto.AdminScreenEntryCharacterItemDTO;
import com.universe.screen.application.dto.AdminScreenEntryCharacterListDTO;
import com.universe.screen.application.dto.ReplaceScreenEntryCharactersResultDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterAssociationDTO;
import com.universe.screen.application.dto.ScreenEntryCharacterStateToken;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterDiagnosticState;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchItemDTO;
import com.universe.screen.application.dto.ScreenWikiCharacterSearchResultDTO;
import com.universe.screen.application.exceptions.DuplicateScreenEntryCharacterException;
import com.universe.screen.application.exceptions.InvalidScreenEntryCharacterSelectionException;
import com.universe.screen.application.exceptions.InvalidScreenEntryCharacterStateTokenException;
import com.universe.screen.application.exceptions.ScreenEntryCharacterConflictException;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.usecase.GetAdminScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.GetScreenEntryDetailUseCase;
import com.universe.screen.application.usecase.ReplaceScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.SearchScreenAdminWikiCharactersUseCase;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.shared.security.AuthenticatedEmailResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = AdminScreenEntryCharacterController.class)
@Import(SecurityBeanConfig.class)
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-admin-characters-security-12345",
        "security.remember-me.secure-cookie=false"
})
@DisplayName("AdminScreenEntryCharacterController — RBAC, CSRF, Ownership, Validation & Error Contract Tests")
class AdminScreenEntryCharacterControllerTest {

    private static final UUID TITLE_ID = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final UUID ENTRY_ID = UUID.fromString("20000000-0000-4000-8000-000000000002");
    private static final UUID WIKI_A = UUID.fromString("30000000-0000-4000-8000-000000000003");
    private static final UUID WIKI_B = UUID.fromString("40000000-0000-4000-8000-000000000004");
    private static final UUID ASSOC_A = UUID.fromString("50000000-0000-4000-8000-000000000005");
    private static final Instant T0 = Instant.parse("2026-12-14T01:00:00Z");
    private static final String BASE = "/admin/screen/titles/" + TITLE_ID + "/entries/" + ENTRY_ID + "/characters";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private GetAdminScreenEntryCharactersUseCase getAdminCharactersUseCase;
    @MockitoBean
    private SearchScreenAdminWikiCharactersUseCase searchWikiCharactersUseCase;
    @MockitoBean
    private ReplaceScreenEntryCharactersUseCase replaceCharactersUseCase;
    @MockitoBean
    private GetScreenEntryDetailUseCase getScreenEntryDetailUseCase;

    @MockitoBean
    private UserDetailsService userDetailsService;
    @MockitoBean
    private ClientRegistrationRepository clientRegistrationRepository;
    @MockitoBean
    private AccountStatusFilter accountStatusFilter;
    @MockitoBean
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;
    @MockitoBean
    private CustomAuthenticationFailureHandler customAuthenticationFailureHandler;
    @MockitoBean
    private CurrentUserQueryPort currentUserQueryPort;
    @MockitoBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @BeforeEach
    void setUp() throws Exception {
        doAnswer(invocation -> {
            ServletRequest req = invocation.getArgument(0);
            ServletResponse res = invocation.getArgument(1);
            FilterChain chain = invocation.getArgument(2);
            chain.doFilter(req, res);
            return null;
        }).when(accountStatusFilter).doFilter(any(), any(), any());
    }

    private ScreenEntryDTO sampleEntryDto() {
        return new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, null, null, 1200L, ScreenPublicationStatus.DRAFT, null, T0, T0
        );
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Anonymous callers are blocked from GET list, GET search, and PUT replace")
    void shouldBlockAnonymousUsers() throws Exception {
        mockMvc.perform(get(BASE))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(get(BASE + "/search").param("q", "Trần"))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"v1:x:0\",\"orderedWikiArticleIds\":[]}"))
                .andExpect(status().is3xxRedirection());

        verifyNoInteractions(
                getAdminCharactersUseCase,
                searchWikiCharactersUseCase,
                replaceCharactersUseCase,
                getScreenEntryDetailUseCase
        );
    }

    @Test
    @WithMockUser(username = "reader@kiemlai.local", roles = {"USER"})
    @DisplayName("Ordinary ROLE_USER callers are denied via /access-denied on all Admin character endpoints")
    void shouldDenyOrdinaryUsers() throws Exception {
        mockMvc.perform(get(BASE))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        mockMvc.perform(get(BASE + "/search").param("q", "Trần"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"v1:x:0\",\"orderedWikiArticleIds\":[]}"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        verifyNoInteractions(
                getAdminCharactersUseCase,
                searchWikiCharactersUseCase,
                replaceCharactersUseCase,
                getScreenEntryDetailUseCase
        );
    }

    @Test
    @WithMockUser(username = "admin@kiemlai.local", roles = {"ADMIN"})
    @DisplayName("PUT replace rejects missing or invalid CSRF token via /access-denied")
    void shouldEnforceCsrfOnPutReplace() throws Exception {
        String body = "{\"expectedStateToken\":\"" + ScreenEntryCharacterStateToken.encode(ENTRY_ID, 0L)
                + "\",\"orderedWikiArticleIds\":[]}";

        mockMvc.perform(put(BASE)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(put(BASE)
                        .with(csrf().useInvalidToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        verifyNoInteractions(replaceCharactersUseCase);
    }

    @Test
    @WithMockUser(username = "admin@kiemlai.local", roles = {"ADMIN"})
    @DisplayName("Authorized GET list returns coherent stateToken, diagnostics, 250 cap, and no-store cache header")
    void shouldReturnAuthorizedCharacterListWithDiagnostics() throws Exception {
        String token = ScreenEntryCharacterStateToken.encode(ENTRY_ID, 3L);
        AdminScreenEntryCharacterListDTO dto = new AdminScreenEntryCharacterListDTO(
                TITLE_ID,
                ENTRY_ID,
                ScreenPublicationStatus.PUBLISHED,
                true,
                3L,
                token,
                List.of(
                        new AdminScreenEntryCharacterItemDTO(
                                ASSOC_A, ENTRY_ID, WIKI_A, 0, T0, T0,
                                ScreenWikiCharacterDiagnosticState.ELIGIBLE,
                                "Trần Bình An", "CHARACTER", "PUBLISHED",
                                "/wiki/character/tran-binh-an", null,
                                "https://cdn.example/tba.webp", "/media/assets/a/content", 50, 30
                        ),
                        new AdminScreenEntryCharacterItemDTO(
                                UUID.randomUUID(), ENTRY_ID, WIKI_B, 1, T0, T0,
                                ScreenWikiCharacterDiagnosticState.MISSING,
                                null, null, null, null, null, null, null, null, null
                        )
                ),
                1,
                false,
                false
        );
        when(getAdminCharactersUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(dto);

        mockMvc.perform(get(BASE))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.stateToken").value(token))
                .andExpect(jsonPath("$.characterRevision").value(3))
                .andExpect(jsonPath("$.editable").value(true))
                .andExpect(jsonPath("$.maxCharactersPerEntry").value(250))
                .andExpect(jsonPath("$.staleCount").value(1))
                .andExpect(jsonPath("$.items[0].diagnosticState").value("ELIGIBLE"))
                .andExpect(jsonPath("$.items[0].title").value("Trần Bình An"))
                .andExpect(jsonPath("$.items[0].coverObjectPosition").value("50% 30%"))
                .andExpect(jsonPath("$.items[1].diagnosticState").value("MISSING"))
                .andExpect(jsonPath("$.items[1].stale").value(true));
    }

    @Test
    @WithMockUser(username = "super@kiemlai.local", roles = {"SUPER_ADMIN"})
    @DisplayName("Authorized SUPER_ADMIN GET search verifies entry ownership and returns bounded Wiki hits")
    void shouldVerifyOwnershipAndSearchWikiCharacters() throws Exception {
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntryDto());
        when(searchWikiCharactersUseCase.execute("Bình An", 10)).thenReturn(
                new ScreenWikiCharacterSearchResultDTO(
                        "Bình An",
                        List.of(new ScreenWikiCharacterSearchItemDTO(
                                new ScreenPublicWikiCharacterSummaryDTO(
                                        WIKI_A, "Trần Bình An", "/wiki/character/tran-binh-an",
                                        null, "https://cdn.example/tba.webp", null, 50, 50
                                ),
                                "Tiểu Bình An"
                        ))
                )
        );

        mockMvc.perform(get(BASE + "/search").param("q", "Bình An").param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.query").value("Bình An"))
                .andExpect(jsonPath("$.maxLimit").value(20))
                .andExpect(jsonPath("$.items[0].matchedAlias").value("Tiểu Bình An"))
                .andExpect(jsonPath("$.items[0].character.wikiArticleId").value(WIKI_A.toString()));

        verify(getScreenEntryDetailUseCase).execute(TITLE_ID, ENTRY_ID);
        verify(searchWikiCharactersUseCase).execute("Bình An", 10);
    }

    @Test
    @WithMockUser(username = "admin@kiemlai.local", roles = {"ADMIN"})
    @DisplayName("Authorized PUT replace delegates command with CSRF, handles non-empty, empty [], and no-op responses")
    void shouldReplaceOrderedCharactersAndEmptyList() throws Exception {
        String token0 = ScreenEntryCharacterStateToken.encode(ENTRY_ID, 0L);
        String token1 = ScreenEntryCharacterStateToken.encode(ENTRY_ID, 1L);

        when(replaceCharactersUseCase.execute(any())).thenReturn(
                new ReplaceScreenEntryCharactersResultDTO(
                        TITLE_ID, ENTRY_ID, ScreenPublicationStatus.DRAFT, 1L, token1, true,
                        List.of(new ScreenEntryCharacterAssociationDTO(ASSOC_A, ENTRY_ID, WIKI_A, 0, T0, T0))
                )
        );

        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"" + token0 + "\",\"orderedWikiArticleIds\":[\"" + WIKI_A + "\"]}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.characterRevision").value(1))
                .andExpect(jsonPath("$.stateToken").value(token1))
                .andExpect(jsonPath("$.mutated").value(true))
                .andExpect(jsonPath("$.items[0].wikiArticleId").value(WIKI_A.toString()));

        ArgumentCaptor<ReplaceScreenEntryCharactersCommand> captor =
                ArgumentCaptor.forClass(ReplaceScreenEntryCharactersCommand.class);
        verify(replaceCharactersUseCase).execute(captor.capture());
        assertThat(captor.getValue().expectedStateToken()).isEqualTo(token0);
        assertThat(captor.getValue().orderedWikiArticleIds()).containsExactly(WIKI_A);

        // Explicit empty list []
        String token2 = ScreenEntryCharacterStateToken.encode(ENTRY_ID, 2L);
        when(replaceCharactersUseCase.execute(any())).thenReturn(
                new ReplaceScreenEntryCharactersResultDTO(
                        TITLE_ID, ENTRY_ID, ScreenPublicationStatus.DRAFT, 2L, token2, true, List.of()
                )
        );
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"" + token1 + "\",\"orderedWikiArticleIds\":[]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.characterRevision").value(2))
                .andExpect(jsonPath("$.items").isEmpty());
    }

    @Test
    @WithMockUser(username = "admin@kiemlai.local", roles = {"ADMIN"})
    @DisplayName("Maps malformed UUIDs, validation errors, conflicts, ownership 404s, and Wiki 503 safely without leaking internals")
    void shouldMapValidationConflictOwnershipAndOutageErrorsSafely() throws Exception {
        String token0 = ScreenEntryCharacterStateToken.encode(ENTRY_ID, 0L);

        // 1. Malformed UUID string rejected cleanly without leaking java.util.UUID internals
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"" + token0 + "\",\"orderedWikiArticleIds\":[\"not-a-uuid\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SCREEN_ENTRY_CHARACTER_INVALID_SELECTION"))
                .andExpect(content().string(not(containsString("java.util.UUID"))))
                .andExpect(content().string(not(containsString("InvalidFormatException"))));

        // 2. Malformed JSON rejected cleanly
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken-json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CHARACTER_REQUEST"))
                .andExpect(content().string(not(containsString("JsonParseException"))));

        // 3. Invalid / missing state token -> 400
        doThrow(new InvalidScreenEntryCharacterStateTokenException("Thiếu mã trạng thái."))
                .when(replaceCharactersUseCase).execute(any());
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"\",\"orderedWikiArticleIds\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SCREEN_ENTRY_CHARACTER_INVALID_STATE_TOKEN"));

        // 4. Duplicate / ineligible selection -> 400 with invalidWikiArticleIds
        doThrow(InvalidScreenEntryCharacterSelectionException.ineligibleNewCharacters(List.of(WIKI_B)))
                .when(replaceCharactersUseCase).execute(any());
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"" + token0 + "\",\"orderedWikiArticleIds\":[\"" + WIKI_B + "\"]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SCREEN_ENTRY_CHARACTER_INVALID_SELECTION"))
                .andExpect(jsonPath("$.invalidWikiArticleIds[0]").value(WIKI_B.toString()));

        // 5. Stale state token conflict -> 409 with structured conflictReason & revisions
        doThrow(ScreenEntryCharacterConflictException.staleStateToken(ENTRY_ID, 0L, 2L))
                .when(replaceCharactersUseCase).execute(any());
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"" + token0 + "\",\"orderedWikiArticleIds\":[]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCREEN_ENTRY_CHARACTER_CONFLICT"))
                .andExpect(jsonPath("$.conflictReason").value("STALE_STATE_TOKEN"))
                .andExpect(jsonPath("$.expectedRevision").value(0))
                .andExpect(jsonPath("$.actualRevision").value(2));

        // 6. Archived entry conflict -> 409 ENTRY_ARCHIVED
        doThrow(ScreenEntryCharacterConflictException.entryArchived(ENTRY_ID))
                .when(replaceCharactersUseCase).execute(any());
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"" + token0 + "\",\"orderedWikiArticleIds\":[]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.conflictReason").value("ENTRY_ARCHIVED"));

        // 7. Duplicate persistence conflict -> 409
        doThrow(new DuplicateScreenEntryCharacterException(ENTRY_ID, WIKI_A))
                .when(replaceCharactersUseCase).execute(any());
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"" + token0 + "\",\"orderedWikiArticleIds\":[\"" + WIKI_A + "\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SCREEN_ENTRY_CHARACTER_DUPLICATE"));

        // 8. Ownership 404s on GET list & GET search
        doThrow(new ScreenEntryNotFoundException(ENTRY_ID))
                .when(getAdminCharactersUseCase).execute(TITLE_ID, ENTRY_ID);
        mockMvc.perform(get(BASE))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCREEN_ENTRY_NOT_FOUND"));

        doThrow(new ScreenTitleNotFoundException(TITLE_ID))
                .when(getScreenEntryDetailUseCase).execute(TITLE_ID, ENTRY_ID);
        mockMvc.perform(get(BASE + "/search").param("q", "Trần"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("SCREEN_TITLE_NOT_FOUND"));

        // 9. Wiki lookup outage -> 503 with safe Vietnamese message (no internal cause leaked)
        doThrow(new ScreenWikiCharacterLookupException("Internal SQL socket timeout", new RuntimeException("jdbc:mysql://secret")))
                .when(replaceCharactersUseCase).execute(any());
        mockMvc.perform(put(BASE)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateToken\":\"" + token0 + "\",\"orderedWikiArticleIds\":[\"" + WIKI_A + "\"]}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("SCREEN_WIKI_CHARACTER_LOOKUP_UNAVAILABLE"))
                .andExpect(content().string(not(containsString("jdbc"))))
                .andExpect(content().string(not(containsString("socket"))));
    }

    @Test
    @DisplayName("Controller carries zero @Transactional annotations to preserve K1C Propagation.NEVER boundaries")
    void shouldNotCarryTransactionalAnnotationsOnController() {
        assertThat(AdminScreenEntryCharacterController.class.isAnnotationPresent(Transactional.class)).isFalse();
        for (Method method : AdminScreenEntryCharacterController.class.getDeclaredMethods()) {
            assertThat(method.isAnnotationPresent(Transactional.class))
                    .as("Controller method %s must not open an ambient transaction", method.getName())
                    .isFalse();
        }
    }
}
