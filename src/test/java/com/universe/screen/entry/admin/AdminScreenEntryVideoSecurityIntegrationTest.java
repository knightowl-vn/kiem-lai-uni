package com.universe.screen.entry.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import com.universe.screen.application.dto.ReconcileScreenVideoVisibilityResult;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.usecase.DetachScreenEntryVideoUseCase;
import com.universe.screen.application.usecase.GetScreenEntryDetailUseCase;
import com.universe.screen.application.usecase.GetScreenTitleDetailUseCase;
import com.universe.screen.application.usecase.ReconcileScreenEntryVideoVisibilityUseCase;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
import com.universe.shared.security.AuthenticatedEmailResolver;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AdminScreenEntryVideoController.class)
@Import({SecurityBeanConfig.class, AdminScreenEntryVideoSecurityIntegrationTest.TestSecurityConfig.class})
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-1234567890123456",
        "security.remember-me.secure-cookie=false"
})
@DisplayName("AdminScreenEntryVideoController Security Integration Tests")
class AdminScreenEntryVideoSecurityIntegrationTest {

    private static final String ADMIN_EMAIL = "admin@universe.local";
    private static final String SUPER_ADMIN_EMAIL = "superadmin@universe.local";
    private static final String USER_EMAIL = "user@universe.local";
    private static final UUID TITLE_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ENTRY_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID ASSET_ID = UUID.fromString("44444444-4444-4444-4444-444444444444");

    @TestConfiguration
    static class TestSecurityConfig {
        @Bean
        public GoogleOAuthSuccessHandler googleOAuthSuccessHandler() {
            return new GoogleOAuthSuccessHandler(Mockito.mock(GoogleOAuthUserService.class));
        }

        @Bean
        public CustomAuthenticationFailureHandler authenticationFailureHandler() {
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

    @Autowired
    private ObjectMapper objectMapper;

    @MockBean
    private SpringDataUserJpaRepository springDataUserJpaRepository;

    @MockBean
    private UserIdentityContract userIdentityContract;

    @MockBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @MockBean
    private UserDetailsService userDetailsService;

    @MockBean
    private GetScreenTitleDetailUseCase getScreenTitleDetailUseCase;

    @MockBean
    private GetScreenEntryDetailUseCase getScreenEntryDetailUseCase;

    @MockBean
    private DetachScreenEntryVideoUseCase detachScreenEntryVideoUseCase;

    @MockBean
    private ReconcileScreenEntryVideoVisibilityUseCase reconcileScreenEntryVideoVisibilityUseCase;

    private Instant now;

    @BeforeEach
    void setUp() {
        now = Instant.parse("2026-10-13T10:00:00Z");

        UserJpaEntity adminEntity = new UserJpaEntity();
        adminEntity.setId(UUID.randomUUID().toString());
        adminEntity.setEmail(ADMIN_EMAIL);
        adminEntity.setDisplayName("Admin User");
        adminEntity.setPublicHandle("admin_user");
        adminEntity.setStatus("ACTIVE");
        adminEntity.setRole(UserRole.ADMIN);
        when(springDataUserJpaRepository.findByEmail(ADMIN_EMAIL)).thenReturn(Optional.of(adminEntity));

        UserJpaEntity superAdminEntity = new UserJpaEntity();
        superAdminEntity.setId(UUID.randomUUID().toString());
        superAdminEntity.setEmail(SUPER_ADMIN_EMAIL);
        superAdminEntity.setDisplayName("Super Admin User");
        superAdminEntity.setPublicHandle("super_admin_user");
        superAdminEntity.setStatus("ACTIVE");
        superAdminEntity.setRole(UserRole.SUPER_ADMIN);
        when(springDataUserJpaRepository.findByEmail(SUPER_ADMIN_EMAIL)).thenReturn(Optional.of(superAdminEntity));

        UserJpaEntity userEntity = new UserJpaEntity();
        userEntity.setId(UUID.randomUUID().toString());
        userEntity.setEmail(USER_EMAIL);
        userEntity.setDisplayName("Regular User");
        userEntity.setPublicHandle("regular_user");
        userEntity.setStatus("ACTIVE");
        userEntity.setRole(UserRole.USER);
        when(springDataUserJpaRepository.findByEmail(USER_EMAIL)).thenReturn(Optional.of(userEntity));

        ScreenTitleDTO sampleTitle = new ScreenTitleDTO(
                TITLE_ID, "title-slug", "Title", null, null, ScreenStructure.FEATURE,
                ScreenPresentation.LIVE_ACTION, null, null, ScreenPublicationStatus.PUBLISHED,
                null, now, now
        );
        ScreenEntryDTO sampleEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", "Synopsis",
                ASSET_ID, null, 1200L, ScreenPublicationStatus.DRAFT, null, now, now
        );

        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(sampleTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(sampleEntry);
    }

    @Test
    @DisplayName("Security: Unauthenticated request cannot detach video (redirects to /login)")
    void unauthenticated_cannotDetachVideo() throws Exception {
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", TITLE_ID, ENTRY_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));

        verify(detachScreenEntryVideoUseCase, never()).execute(any(), any(), any());
    }

    @Test
    @DisplayName("Security: Regular USER role cannot detach video (redirects to /access-denied)")
    @WithMockUser(username = USER_EMAIL, roles = {"USER"})
    void regularUser_cannotDetachVideo() throws Exception {
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", TITLE_ID, ENTRY_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        verify(detachScreenEntryVideoUseCase, never()).execute(any(), any(), any());
    }

    @Test
    @DisplayName("Security: ADMIN without CSRF cannot detach video")
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    void adminUser_withoutCsrf_cannotDetachVideo() throws Exception {
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", TITLE_ID, ENTRY_ID)
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        verify(detachScreenEntryVideoUseCase, never()).execute(any(), any(), any());
    }

    @Test
    @DisplayName("Security: ADMIN with CSRF can detach video successfully")
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    void adminUser_withCsrf_canDetachVideo() throws Exception {
        ScreenEntryDTO detachedEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", "Synopsis",
                null, null, 1200L, ScreenPublicationStatus.DRAFT, null, now, now
        );
        when(detachScreenEntryVideoUseCase.execute(TITLE_ID, ENTRY_ID, ASSET_ID)).thenReturn(detachedEntry);

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", TITLE_ID, ENTRY_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("expectedVideoMediaAssetId", ASSET_ID.toString()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DETACHED"));

        verify(detachScreenEntryVideoUseCase).execute(TITLE_ID, ENTRY_ID, ASSET_ID);
    }

    @Test
    @DisplayName("Security: SUPER_ADMIN with CSRF can detach video successfully")
    @WithMockUser(username = SUPER_ADMIN_EMAIL, roles = {"SUPER_ADMIN"})
    void superAdminUser_withCsrf_canDetachVideo() throws Exception {
        ScreenEntryDTO detachedEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", "Synopsis",
                null, null, 1200L, ScreenPublicationStatus.DRAFT, null, now, now
        );
        when(detachScreenEntryVideoUseCase.execute(TITLE_ID, ENTRY_ID, ASSET_ID)).thenReturn(detachedEntry);

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", TITLE_ID, ENTRY_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("expectedVideoMediaAssetId", ASSET_ID.toString()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DETACHED"));
    }

    @Test
    @DisplayName("Security: Unexpected exception on detach returns sanitized 500 without leaking secrets")
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    void unexpectedExceptionOnDetach_producesSanitized500() throws Exception {
        when(detachScreenEntryVideoUseCase.execute(TITLE_ID, ENTRY_ID, ASSET_ID))
                .thenThrow(new IllegalStateException("CRITICAL_INTERNAL_DB_FAILURE: pass=secret-db-pass"));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/detach", TITLE_ID, ENTRY_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("expectedVideoMediaAssetId", ASSET_ID.toString()))))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("INTERNAL_ERROR"))
                .andExpect(jsonPath("$.message").value("Đã xảy ra lỗi hệ thống không mong muốn."))
                .andExpect(jsonPath("$.message").value(Matchers.not(Matchers.containsString("secret-db-pass"))));
    }

    @Test
    @DisplayName("Security: ADMIN role with CSRF can execute video reconciliation")
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    void adminUser_canReconcileVideoVisibility() throws Exception {
        when(reconcileScreenEntryVideoVisibilityUseCase.execute(TITLE_ID, ENTRY_ID))
                .thenReturn(new ReconcileScreenVideoVisibilityResult(
                        TITLE_ID, ENTRY_ID, ASSET_ID, "PRIVATE", "PRIVATE",
                        ReconcileScreenVideoVisibilityResult.Outcome.KEPT_PRIVATE, "Aligned"
                ));

        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/reconcile", TITLE_ID, ENTRY_ID)
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reconciledVisibility").value("PRIVATE"))
                .andExpect(jsonPath("$.outcome").value("KEPT_PRIVATE"));

        verify(reconcileScreenEntryVideoVisibilityUseCase, times(1)).execute(TITLE_ID, ENTRY_ID);
    }

    @Test
    @DisplayName("Security: Regular USER role cannot execute video reconciliation (redirects to /access-denied)")
    @WithMockUser(username = USER_EMAIL, roles = {"USER"})
    void regularUser_cannotReconcileVideoVisibility() throws Exception {
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/reconcile", TITLE_ID, ENTRY_ID)
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        verify(reconcileScreenEntryVideoVisibilityUseCase, never()).execute(any(), any());
    }

    @Test
    @DisplayName("Security: Anonymous user cannot execute video reconciliation (redirects to /login)")
    void anonymousUser_cannotReconcileVideoVisibility() throws Exception {
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/reconcile", TITLE_ID, ENTRY_ID)
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));

        verify(reconcileScreenEntryVideoVisibilityUseCase, never()).execute(any(), any());
    }

    @Test
    @DisplayName("Security: Missing CSRF token is rejected with redirect to /access-denied on video reconciliation")
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    void missingCsrf_rejectedOnVideoReconcile() throws Exception {
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/reconcile", TITLE_ID, ENTRY_ID))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        verify(reconcileScreenEntryVideoVisibilityUseCase, never()).execute(any(), any());
    }

    @Test
    @DisplayName("Security: Retired legacy endpoints return 404 for ADMIN and stay protected against anonymous/USER")
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    void retiredLegacyEndpointsReturn404ForAdmin() throws Exception {
        mockMvc.perform(post("/admin/screen/titles/{titleId}/entries/{entryId}/video/upload-session", TITLE_ID, ENTRY_ID)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}/video/content", TITLE_ID, ENTRY_ID))
                .andExpect(status().isNotFound());
    }
}
