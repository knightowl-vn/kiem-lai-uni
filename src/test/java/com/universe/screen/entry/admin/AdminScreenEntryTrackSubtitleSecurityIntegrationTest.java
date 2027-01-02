package com.universe.screen.entry.admin;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.screen.application.dto.ScreenEntrySubtitleDTO;
import com.universe.screen.application.exceptions.ScreenEntryNotFoundException;
import com.universe.screen.application.exceptions.ScreenTrackConcurrentModificationException;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.WebVttContentPayload;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase;
import com.universe.screen.application.usecase.GetScreenHybridPlaybackUseCase.AdminPreviewPlaybackView;
import com.universe.screen.application.usecase.ManageScreenEntryHybridPackagingUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.application.usecase.ManageScreenTrackVisibilityTransitionUseCase;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackPublicationStatus;
import com.universe.shared.security.AuthenticatedEmailResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = AdminScreenEntryTrackController.class)
@Import(SecurityBeanConfig.class)
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-admin-subtitles-security-12345",
        "security.remember-me.secure-cookie=false"
})
@DisplayName("AdminScreenEntryTrackController — Subtitle RBAC, CSRF, Ownership & Preview Security Integration Tests")
class AdminScreenEntryTrackSubtitleSecurityIntegrationTest {

    private static final UUID TITLE_ID = UUID.fromString("10000000-0000-4000-8000-000000000001");
    private static final UUID ENTRY_ID = UUID.fromString("20000000-0000-4000-8000-000000000002");
    private static final UUID SUBTITLE_ID = UUID.fromString("30000000-0000-4000-8000-000000000003");
    private static final UUID ASSET_ID = UUID.fromString("40000000-0000-4000-8000-000000000004");
    private static final String BASE = "/admin/screen/titles/" + TITLE_ID + "/entries/" + ENTRY_ID + "/tracks";

    private static final byte[] VALID_VTT_BYTES = """
            WEBVTT

            00:00:01.000 --> 00:00:04.000
            Trần Bình An bước vào Ly Châu.
            """.getBytes(StandardCharsets.UTF_8);

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ManageScreenEntryTracksUseCase tracksUseCase;

    @MockitoBean
    private ManageScreenTrackVisibilityTransitionUseCase visibilityTransitionUseCase;

    @MockitoBean
    private ManageScreenEntryHybridPackagingUseCase hybridPackagingUseCase;

    @MockitoBean
    private GetScreenHybridPlaybackUseCase hybridPlaybackUseCase;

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

    private ScreenEntrySubtitleDTO sampleSubtitleDto(ScreenTrackPublicationStatus status) {
        Instant now = Instant.parse("2026-12-10T02:00:00Z");
        return new ScreenEntrySubtitleDTO(
                SUBTITLE_ID, ENTRY_ID, ASSET_ID, "vi", "Tiếng Việt", "WEBVTT",
                ScreenTrackAccessMode.PUBLIC, status, true, 0, now, now
        );
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Anonymous users are blocked from all subtitle preview, manifest, and mutation endpoints")
    void anonymousBlockedFromSubtitleEndpoints() throws Exception {
        mockMvc.perform(get(BASE + "/preview-playback"))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(get(BASE + "/preview-manifest.m3u8"))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(get(BASE + "/subtitles/" + SUBTITLE_ID + "/content"))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(post(BASE + "/subtitles/" + SUBTITLE_ID + "/publish").with(csrf()))
                .andExpect(status().is3xxRedirection());
        verifyNoInteractions(tracksUseCase, hybridPlaybackUseCase);
    }

    @Test
    @WithMockUser(roles = "USER")
    @DisplayName("Non-ADMIN authenticated users are denied via /access-denied on subtitle endpoints")
    void nonAdminForbiddenOnSubtitleEndpoints() throws Exception {
        MockMultipartFile vtt = new MockMultipartFile("file", "vi.vtt", "text/vtt", VALID_VTT_BYTES);

        mockMvc.perform(get(BASE + "/preview-playback"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        mockMvc.perform(get(BASE + "/preview-manifest.m3u8"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        mockMvc.perform(multipart(BASE + "/subtitles/upload")
                        .file(vtt)
                        .param("languageCode", "vi")
                        .param("displayLabel", "Tiếng Việt")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        mockMvc.perform(post(BASE + "/subtitles/" + SUBTITLE_ID + "/presentation")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayLabel\":\"New\",\"isDefault\":true,\"displayOrder\":1}")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        verifyNoInteractions(tracksUseCase, hybridPlaybackUseCase);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    @DisplayName("ADMIN mutating subtitle endpoints require valid CSRF token (denied via /access-denied without CSRF)")
    void adminMutationsRequireCsrf() throws Exception {
        MockMultipartFile vtt = new MockMultipartFile("file", "vi.vtt", "text/vtt", VALID_VTT_BYTES);

        mockMvc.perform(multipart(BASE + "/subtitles/upload")
                        .file(vtt)
                        .param("languageCode", "vi")
                        .param("displayLabel", "Tiếng Việt"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(multipart(BASE + "/subtitles/" + SUBTITLE_ID + "/replace").file(vtt))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(post(BASE + "/subtitles/" + SUBTITLE_ID + "/presentation")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayLabel\":\"New\",\"isDefault\":true,\"displayOrder\":1}"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(post(BASE + "/subtitles/" + SUBTITLE_ID + "/publish"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(post(BASE + "/subtitles/" + SUBTITLE_ID + "/archive"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        verifyNoInteractions(tracksUseCase);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    @DisplayName("ADMIN + CSRF succeeds for upload, replace with stale guard, presentation update, publish, and archive")
    void adminWithCsrfSucceedsAcrossSubtitleLifecycle() throws Exception {
        MockMultipartFile vtt = new MockMultipartFile("file", "vi.vtt", "text/vtt", VALID_VTT_BYTES);
        when(tracksUseCase.uploadAndAttachSubtitle(
                eq(TITLE_ID), eq(ENTRY_ID), any(), anyLong(), any(), any(), eq("vi"), eq("Tiếng Việt"), any(), anyBoolean(), anyInt()
        )).thenReturn(sampleSubtitleDto(ScreenTrackPublicationStatus.DRAFT));

        mockMvc.perform(multipart(BASE + "/subtitles/upload")
                        .file(vtt)
                        .param("languageCode", "vi")
                        .param("displayLabel", "Tiếng Việt")
                        .with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(SUBTITLE_ID.toString()))
                .andExpect(jsonPath("$.publicationStatus").value("DRAFT"));

        // Replace with expectedCurrentMediaAssetId propagates optimistic guard and maps 409 conflict
        UUID staleAssetId = UUID.randomUUID();
        when(tracksUseCase.replaceSubtitleFile(
                eq(TITLE_ID), eq(ENTRY_ID), eq(SUBTITLE_ID), any(), anyLong(), any(), any(), eq(staleAssetId)
        )).thenThrow(new ScreenTrackConcurrentModificationException(SUBTITLE_ID, "Stale edit conflict"));

        mockMvc.perform(multipart(BASE + "/subtitles/" + SUBTITLE_ID + "/replace")
                        .file(vtt)
                        .param("expectedCurrentMediaAssetId", staleAssetId.toString())
                        .with(csrf()))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONCURRENT_STATE_MISMATCH"));

        // Presentation update (IMP-05)
        when(tracksUseCase.updateSubtitlePresentation(TITLE_ID, ENTRY_ID, SUBTITLE_ID, "Tiếng Việt Mới", true, 2))
                .thenReturn(sampleSubtitleDto(ScreenTrackPublicationStatus.PUBLISHED));

        mockMvc.perform(post(BASE + "/subtitles/" + SUBTITLE_ID + "/presentation")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"displayLabel\":\"Tiếng Việt Mới\",\"isDefault\":true,\"displayOrder\":2}")
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(SUBTITLE_ID.toString()));
        verify(tracksUseCase).updateSubtitlePresentation(TITLE_ID, ENTRY_ID, SUBTITLE_ID, "Tiếng Việt Mới", true, 2);

        // Publish & Archive
        when(tracksUseCase.publishSubtitle(TITLE_ID, ENTRY_ID, SUBTITLE_ID))
                .thenReturn(sampleSubtitleDto(ScreenTrackPublicationStatus.PUBLISHED));
        mockMvc.perform(post(BASE + "/subtitles/" + SUBTITLE_ID + "/publish").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.publicationStatus").value("PUBLISHED"));

        when(tracksUseCase.archiveSubtitle(TITLE_ID, ENTRY_ID, SUBTITLE_ID))
                .thenReturn(sampleSubtitleDto(ScreenTrackPublicationStatus.ARCHIVED));
        mockMvc.perform(post(BASE + "/subtitles/" + SUBTITLE_ID + "/archive").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.publicationStatus").value("ARCHIVED"));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    @DisplayName("ADMIN preview endpoints enforce private/no-store headers and scoped ownership (IMP-01)")
    void adminPreviewEndpointsEnforceHeadersAndOwnership() throws Exception {
        when(hybridPlaybackUseCase.getAdminPreviewPlaybackStatus(TITLE_ID, ENTRY_ID))
                .thenReturn(new AdminPreviewPlaybackView(true, "HLS", BASE + "/preview-manifest.m3u8", null, null));

        mockMvc.perform(get(BASE + "/preview-playback"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-cache, no-store, must-revalidate"))
                .andExpect(jsonPath("$.available").value(true))
                .andExpect(jsonPath("$.mode").value("HLS"));

        when(hybridPlaybackUseCase.getAdminPreviewMasterPlaylist(TITLE_ID, ENTRY_ID))
                .thenReturn(Optional.of("#EXTM3U\n#EXT-X-VERSION:7\n"));

        mockMvc.perform(get(BASE + "/preview-manifest.m3u8"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-cache, no-store, must-revalidate"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(content().string("#EXTM3U\n#EXT-X-VERSION:7\n"));

        // Subtitle content preview headers
        when(tracksUseCase.loadSubtitlePreviewContent(TITLE_ID, ENTRY_ID, SUBTITLE_ID))
                .thenReturn(new WebVttContentPayload(ASSET_ID, 1, "hash", VALID_VTT_BYTES));

        mockMvc.perform(get(BASE + "/subtitles/" + SUBTITLE_ID + "/content"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-cache, no-store, must-revalidate"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));

        // Cross-title entry ownership mismatch fails closed with 404
        UUID wrongEntryId = UUID.randomUUID();
        when(hybridPlaybackUseCase.getAdminPreviewPlaybackStatus(TITLE_ID, wrongEntryId))
                .thenThrow(new ScreenEntryNotFoundException(wrongEntryId));

        mockMvc.perform(get("/admin/screen/titles/" + TITLE_ID + "/entries/" + wrongEntryId + "/tracks/preview-playback"))
                .andExpect(status().isNotFound());
    }
}
