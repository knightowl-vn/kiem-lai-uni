package com.universe.screen.entry.admin;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.identity.application.oauth.GoogleOAuthUserService;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.contracts.interfaces.UserIdentityContract;
import com.universe.identity.domain.UserRole;
import com.universe.identity.infrastructure.persistence.SpringDataUserJpaRepository;
import com.universe.identity.infrastructure.persistence.UserJpaEntity;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.identity.infrastructure.security.SafeReturnToValidator;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort.WebVttContentPayload;
import com.universe.screen.application.usecase.ManageScreenEntryHybridPackagingUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryTracksUseCase;
import com.universe.screen.application.usecase.ManageScreenTrackVisibilityTransitionUseCase;
import com.universe.shared.security.AuthenticatedEmailResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AdminScreenEntryTrackController.class)
@Import({SecurityBeanConfig.class, AdminScreenEntryTrackSubtitlePreviewSecurityTest.TestSecurityConfig.class})
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-subtitle-preview-12345",
        "security.remember-me.secure-cookie=false"
})
@DisplayName("AUD-19 & AUD-26 Prerequisite: Admin Subtitle Preview Security & Delivery Tests")
class AdminScreenEntryTrackSubtitlePreviewSecurityTest {

    private static final UUID TITLE_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ENTRY_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID SUBTITLE_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final String PREVIEW_PATH =
            "/admin/screen/titles/" + TITLE_ID + "/entries/" + ENTRY_ID + "/tracks/subtitles/" + SUBTITLE_ID + "/content";
    private static final String SAMPLE_VTT = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nXin chào Kiếm Lai.\n";

    @TestConfiguration
    static class TestSecurityConfig {
        @Bean
        public GoogleOAuthSuccessHandler googleOAuthSuccessHandler() {
            return new GoogleOAuthSuccessHandler(Mockito.mock(GoogleOAuthUserService.class));
        }

        @Bean
        public CustomAuthenticationFailureHandler customAuthenticationFailureHandler() {
            return new CustomAuthenticationFailureHandler(new SafeReturnToValidator());
        }

        @Bean
        public AccountStatusFilter accountStatusFilter(SpringDataUserJpaRepository userRepository) {
            return new AccountStatusFilter(
                    com.universe.identity.infrastructure.security.AccountStatusFilterTestSupport
                            .queryPort(userRepository)
            );
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ManageScreenEntryTracksUseCase tracksUseCase;

    @MockitoBean
    private ManageScreenTrackVisibilityTransitionUseCase visibilityTransitionUseCase;

    @MockitoBean
    private ManageScreenEntryHybridPackagingUseCase hybridPackagingUseCase;

    @MockitoBean
    private SpringDataUserJpaRepository userJpaRepository;

    @MockitoBean
    private UserDetailsService userDetailsService;

    @MockitoBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockitoBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @MockitoBean
    private UserIdentityContract userIdentityContract;

    @BeforeEach
    void setUpActiveUsers() {
        UserJpaEntity adminEntity = new UserJpaEntity();
        adminEntity.setId(UUID.randomUUID().toString());
        adminEntity.setEmail("admin@universe.local");
        adminEntity.setDisplayName("Admin");
        adminEntity.setPublicHandle("admin");
        adminEntity.setStatus("ACTIVE");
        adminEntity.setRole(UserRole.ADMIN);

        UserJpaEntity superAdminEntity = new UserJpaEntity();
        superAdminEntity.setId(UUID.randomUUID().toString());
        superAdminEntity.setEmail("superadmin@universe.local");
        superAdminEntity.setDisplayName("Super Admin");
        superAdminEntity.setPublicHandle("superadmin");
        superAdminEntity.setStatus("ACTIVE");
        superAdminEntity.setRole(UserRole.SUPER_ADMIN);

        UserJpaEntity regularUserEntity = new UserJpaEntity();
        regularUserEntity.setId(UUID.randomUUID().toString());
        regularUserEntity.setEmail("user@universe.local");
        regularUserEntity.setDisplayName("User");
        regularUserEntity.setPublicHandle("user");
        regularUserEntity.setStatus("ACTIVE");
        regularUserEntity.setRole(UserRole.USER);

        when(userJpaRepository.findByEmail("admin@universe.local")).thenReturn(Optional.of(adminEntity));
        when(userJpaRepository.findByEmail("superadmin@universe.local")).thenReturn(Optional.of(superAdminEntity));
        when(userJpaRepository.findByEmail("user@universe.local")).thenReturn(Optional.of(regularUserEntity));
    }

    @Test
    @DisplayName("Unauthenticated visitor is rejected and subtitle preview use case is never invoked")
    void unauthenticatedVisitorIsDenied() throws Exception {
        mockMvc.perform(get(PREVIEW_PATH))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", containsString("/login")));

        verify(tracksUseCase, never()).loadSubtitlePreviewContent(any(), any(), any());
    }

    @Test
    @WithMockUser(username = "user@universe.local", roles = "USER")
    @DisplayName("Regular USER role is denied access and subtitle preview use case is never invoked")
    void regularUserIsForbidden() throws Exception {
        mockMvc.perform(get(PREVIEW_PATH))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", containsString("/access-denied")));

        verify(tracksUseCase, never()).loadSubtitlePreviewContent(any(), any(), any());
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    @DisplayName("ADMIN receives 200 text/vtt; charset=utf-8 with private no-store and nosniff headers")
    void adminReceivesScopedWebVttPreviewWithSafeHeaders() throws Exception {
        when(tracksUseCase.loadSubtitlePreviewContent(TITLE_ID, ENTRY_ID, SUBTITLE_ID))
                .thenReturn(new WebVttContentPayload(UUID.randomUUID(), 1, "sha256-sample", SAMPLE_VTT.getBytes(StandardCharsets.UTF_8)));

        mockMvc.perform(get(PREVIEW_PATH))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "text/vtt; charset=utf-8"))
                .andExpect(header().string("Cache-Control", "private, no-cache, no-store, must-revalidate"))
                .andExpect(header().string("Pragma", "no-cache"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(content().string(SAMPLE_VTT));
    }

    @Test
    @WithMockUser(username = "superadmin@universe.local", roles = "SUPER_ADMIN")
    @DisplayName("SUPER_ADMIN receives 200 WebVTT preview")
    void superAdminReceivesScopedWebVttPreview() throws Exception {
        when(tracksUseCase.loadSubtitlePreviewContent(TITLE_ID, ENTRY_ID, SUBTITLE_ID))
                .thenReturn(new WebVttContentPayload(UUID.randomUUID(), 1, "sha256-sample", SAMPLE_VTT.getBytes(StandardCharsets.UTF_8)));

        mockMvc.perform(get(PREVIEW_PATH))
                .andExpect(status().isOk())
                .andExpect(content().string(SAMPLE_VTT));
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    @DisplayName("Missing or cross-entry subtitle returns 404 JSON error")
    void missingOrCrossEntrySubtitleReturns404() throws Exception {
        when(tracksUseCase.loadSubtitlePreviewContent(TITLE_ID, ENTRY_ID, SUBTITLE_ID))
                .thenThrow(new ScreenMediaAssetNotFoundException(SUBTITLE_ID));

        mockMvc.perform(get(PREVIEW_PATH))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_FOUND"));
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    @DisplayName("Malformed WebVTT returns 400 validation error")
    void malformedWebVttReturns400() throws Exception {
        when(tracksUseCase.loadSubtitlePreviewContent(TITLE_ID, ENTRY_ID, SUBTITLE_ID))
                .thenThrow(new IllegalArgumentException("Invalid WebVTT header."));

        mockMvc.perform(get(PREVIEW_PATH))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_TRACK_REQUEST"));
    }
}
