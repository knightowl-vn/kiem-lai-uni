package com.universe.screen.entry.web;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.screen.application.dto.PublicScreenCharacterListDTO;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.exceptions.PublishedScreenTitleNotFoundException;
import com.universe.screen.application.exceptions.ScreenWikiCharacterLookupException;
import com.universe.screen.application.usecase.GetPublicScreenTitleCharactersUseCase;
import com.universe.shared.security.AuthenticatedEmailResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = PublicScreenCharacterController.class)
@Import(SecurityBeanConfig.class)
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-screen-public-characters-12345",
        "security.remember-me.secure-cookie=false"
})
@DisplayName("PublicScreenCharacterController WebMvc & Security Tests")
class PublicScreenCharacterControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private GetPublicScreenTitleCharactersUseCase getPublicScreenTitleCharactersUseCase;

    @MockBean
    private UserDetailsService userDetailsService;

    @MockBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockBean
    private AccountStatusFilter accountStatusFilter;

    @MockBean
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;

    @MockBean
    private CustomAuthenticationFailureHandler customAuthenticationFailureHandler;

    @MockBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @BeforeEach
    void setUp() throws Exception {
        doAnswer(invocation -> {
            ServletRequest request = invocation.getArgument(0);
            ServletResponse response = invocation.getArgument(1);
            FilterChain chain = invocation.getArgument(2);
            chain.doFilter(request, response);
            return null;
        }).when(accountStatusFilter).doFilter(any(), any(), any());
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Anonymous guest GET /api/screen/titles/{slug}/characters returns 200 JSON with public character fields only and zero Admin metadata")
    void anonymousGuestGetsPublicCharactersJsonWithoutAdminLeakage() throws Exception {
        UUID char1Id = UUID.randomUUID();
        UUID coverAssetId = UUID.randomUUID();
        ScreenPublicWikiCharacterSummaryDTO char1 = new ScreenPublicWikiCharacterSummaryDTO(
                char1Id,
                "Trần Bình An",
                "/wiki/character/tran-binh-an",
                coverAssetId,
                "https://cdn.example.com/tran-binh-an.webp",
                "/media/assets/" + coverAssetId + "/content",
                40,
                20
        );
        when(getPublicScreenTitleCharactersUseCase.execute("kiem-lai-1"))
                .thenReturn(PublicScreenCharacterListDTO.available(List.of(char1)));

        mockMvc.perform(get("/api/screen/titles/kiem-lai-1/characters").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-Content-Type-Options", is("nosniff")))
                .andExpect(jsonPath("$.items", hasSize(1)))
                .andExpect(jsonPath("$.items[0].wikiArticleId", is(char1Id.toString())))
                .andExpect(jsonPath("$.items[0].title", is("Trần Bình An")))
                .andExpect(jsonPath("$.items[0].canonicalUrl", is("/wiki/character/tran-binh-an")))
                .andExpect(jsonPath("$.items[0].displayCoverImageUrl", is("https://cdn.example.com/tran-binh-an.webp")))
                .andExpect(jsonPath("$.items[0].fallbackCoverImageUrl", is("/media/assets/" + coverAssetId + "/content")))
                .andExpect(jsonPath("$.items[0].coverObjectPosition", is("40% 20%")))
                // Strictly forbid Admin / private / out-of-scope metadata fields
                .andExpect(content().string(not(containsString("characterRevision"))))
                .andExpect(content().string(not(containsString("stateToken"))))
                .andExpect(content().string(not(containsString("diagnosticState"))))
                .andExpect(content().string(not(containsString("wikiStatus"))))
                .andExpect(content().string(not(containsString("appearanceCount"))));
    }

    @Test
    @WithMockUser(username = "reader@example.com", roles = "USER")
    @DisplayName("Authenticated USER GET /api/screen/titles/{slug}/characters returns 200 OK for confirmed empty list")
    void authenticatedUserGetsEmptyPublicCharactersJson() throws Exception {
        when(getPublicScreenTitleCharactersUseCase.execute("kiem-lai-empty"))
                .thenReturn(PublicScreenCharacterListDTO.empty());

        mockMvc.perform(get("/api/screen/titles/kiem-lai-empty/characters").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items", hasSize(0)));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Missing, DRAFT, or ARCHIVED title returns consistent 404 JSON without leaking internal status")
    void unpublishedOrMissingTitleReturns404Json() throws Exception {
        when(getPublicScreenTitleCharactersUseCase.execute("draft-title"))
                .thenThrow(new PublishedScreenTitleNotFoundException("draft-title"));

        mockMvc.perform(get("/api/screen/titles/draft-title/characters").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code", is("PUBLISHED_SCREEN_TITLE_NOT_FOUND")))
                .andExpect(content().string(not(containsString("DRAFT"))))
                .andExpect(content().string(not(containsString("ARCHIVED"))));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Wiki outage returns 503 Service Unavailable JSON instead of fabricating an empty 200 response")
    void wikiOutageReturns503Json() throws Exception {
        when(getPublicScreenTitleCharactersUseCase.execute("kiem-lai-1"))
                .thenThrow(new ScreenWikiCharacterLookupException("Wiki down"));

        mockMvc.perform(get("/api/screen/titles/kiem-lai-1/characters").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code", is("WIKI_CHARACTER_LOOKUP_UNAVAILABLE")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Anonymous mutation requests to /api/screen/titles/{slug}/characters are rejected")
    void anonymousMutationIsRejected() throws Exception {
        mockMvc.perform(post("/api/screen/titles/kiem-lai-1/characters").with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    @WithMockUser(username = "reader@example.com", roles = "USER")
    @DisplayName("Authenticated mutation requests to /api/screen/titles/{slug}/characters are rejected (read-only)")
    void authenticatedMutationsAreRejected() throws Exception {
        mockMvc.perform(post("/api/screen/titles/kiem-lai-1/characters"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        mockMvc.perform(put("/api/screen/titles/kiem-lai-1/characters").with(csrf()))
                .andExpect(status().isMethodNotAllowed());
        mockMvc.perform(delete("/api/screen/titles/kiem-lai-1/characters").with(csrf()))
                .andExpect(status().isMethodNotAllowed());
    }
}
