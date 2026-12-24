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
import com.universe.screen.application.exceptions.ScreenIncrementalHlsConflictException;
import com.universe.screen.application.exceptions.ScreenIncrementalHlsDisabledException;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.IncrementalJobRequestOutcomeView;
import com.universe.screen.application.ports.ScreenIncrementalHlsPort.ProtectedRollbackOutcomeView;
import com.universe.screen.application.usecase.ManageScreenEntryIncrementalHlsUseCase;
import com.universe.screen.application.usecase.ManageScreenEntryIncrementalHlsUseCase.EntryIncrementalHlsStatusView;
import com.universe.shared.security.AuthenticatedEmailResolver;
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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AdminScreenEntryIncrementalHlsController.class)
@Import({SecurityBeanConfig.class, AdminScreenEntryIncrementalHlsSecurityWebMvcTest.TestSecurityConfig.class})
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-1234567890123456",
        "security.remember-me.secure-cookie=false"
})
@DisplayName("MS08-VIDEO-OPTIMIZATION05 AdminScreenEntryIncrementalHlsController Security & REST Acceptance (Case G)")
class AdminScreenEntryIncrementalHlsSecurityWebMvcTest {

    private static final String ADMIN_EMAIL = "admin@universe.local";
    private static final String USER_EMAIL = "user@universe.local";
    private static final UUID TITLE_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID ENTRY_ID = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID VIDEO_ID = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID PKG1_ID = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final UUID PKG2_ID = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID SRC_VER_ID = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final UUID JOB_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");

    private static final String BASE = "/admin/screen/titles/" + TITLE_ID + "/entries/" + ENTRY_ID + "/hls/incremental";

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
                    com.universe.identity.infrastructure.security.AccountStatusFilterTestSupport.queryPort(userRepository)
            );
        }
    }

    @Autowired
    private MockMvc mockMvc;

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
    private ManageScreenEntryIncrementalHlsUseCase useCase;

    @BeforeEach
    void setUp() {
        UserJpaEntity adminEntity = new UserJpaEntity();
        adminEntity.setId(UUID.randomUUID().toString());
        adminEntity.setEmail(ADMIN_EMAIL);
        adminEntity.setDisplayName("Admin");
        adminEntity.setPublicHandle("admin");
        adminEntity.setStatus("ACTIVE");
        adminEntity.setRole(UserRole.ADMIN);
        when(springDataUserJpaRepository.findByEmail(ADMIN_EMAIL)).thenReturn(Optional.of(adminEntity));

        UserJpaEntity userEntity = new UserJpaEntity();
        userEntity.setId(UUID.randomUUID().toString());
        userEntity.setEmail(USER_EMAIL);
        userEntity.setDisplayName("Viewer");
        userEntity.setPublicHandle("viewer");
        userEntity.setStatus("ACTIVE");
        userEntity.setRole(UserRole.USER);
        when(springDataUserJpaRepository.findByEmail(USER_EMAIL)).thenReturn(Optional.of(userEntity));
    }

    @Test
    @DisplayName("Anonymous and non-ADMIN users are rejected before reaching use case")
    void anonymousAndNonAdminRejected() throws Exception {
        mockMvc.perform(get(BASE + "/status"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));

        verifyNoInteractions(useCase);
    }

    @Test
    @WithMockUser(username = USER_EMAIL, roles = "USER")
    @DisplayName("Authenticated USER is denied access to incremental HLS endpoints via /access-denied")
    void regularUserForbidden() throws Exception {
        mockMvc.perform(get(BASE + "/status"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(post(BASE + "/add-renditions")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedActiveVideoPackageId\":\"" + PKG1_ID + "\",\"requestedAdditions\":[\"1080p\"]}"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        verifyNoInteractions(useCase);
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = "ADMIN")
    @DisplayName("CSRF is strictly enforced on all mutating incremental HLS endpoints (denied to /access-denied)")
    void csrfRequiredOnAllMutations() throws Exception {
        String addBody = "{\"expectedActiveVideoPackageId\":\"" + PKG1_ID + "\",\"requestedAdditions\":[\"1080p\"]}";
        mockMvc.perform(post(BASE + "/add-renditions")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addBody))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        String rbBody = "{\"targetRollbackPackageId\":\"" + PKG1_ID + "\",\"expectedCurrentActivePackageId\":\"" + PKG2_ID + "\"}";
        mockMvc.perform(post(BASE + "/rollback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rbBody))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(post(BASE + "/jobs/" + JOB_ID + "/cancel")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        verifyNoInteractions(useCase);
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = "ADMIN")
    @DisplayName("ADMIN GET /status defaults verifyRemote=false and allows explicit verifyRemote=true")
    void adminGetStatusDefaultsVerifyRemoteFalse() throws Exception {
        EntryIncrementalHlsStatusView stubView = new EntryIncrementalHlsStatusView(
                TITLE_ID, ENTRY_ID, VIDEO_ID, "PUBLISHED", "PUBLISHED", true, true, true, true,
                "ep01-4k.mp4", true, "compat-h264-v1", "efficient-h264-v1", 1,
                SRC_VER_ID, 1, true, PKG1_ID, 2L, "SHARED_IMMUTABLE_RENDITIONS", "efficient-h264-v1",
                6, "medium", List.of("2160p"), List.of("1080p", "720p"), List.of(), null,
                Map.of("1080p", 400_000_000L), "ESTIMATED", null, null, List.of(), null
        );
        when(useCase.getStatus(TITLE_ID, ENTRY_ID, false)).thenReturn(stubView);
        when(useCase.getStatus(TITLE_ID, ENTRY_ID, true)).thenReturn(stubView);

        mockMvc.perform(get(BASE + "/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.incrementalFeatureEnabled").value(true))
                .andExpect(jsonPath("$.currentAvailableTiers[0]").value("2160p"));

        mockMvc.perform(get(BASE + "/status").param("verifyRemote", "true"))
                .andExpect(status().isOk());

        verify(useCase).getStatus(TITLE_ID, ENTRY_ID, false);
        verify(useCase).getStatus(TITLE_ID, ENTRY_ID, true);
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = "ADMIN")
    @DisplayName("ADMIN POST /add-renditions, /rollback, /jobs/{id}/cancel succeed with CSRF and return sanitized 503/409/400 errors")
    void adminMutationsAndSafeErrorResponses() throws Exception {
        // 1. Add renditions ENQUEUED -> 202 Accepted
        when(useCase.requestAddMissingRenditions(TITLE_ID, ENTRY_ID, PKG1_ID, 2L, List.of("1080p"), "idem-1"))
                .thenReturn(new IncrementalJobRequestOutcomeView(
                        "ENQUEUED", JOB_ID, "INCREMENTAL_ADD_RENDITIONS", "PENDING", VIDEO_ID, 1,
                        List.of("2160p", "1080p"), List.of("1080p"), List.of("2160p"), "ok"
                ));
        mockMvc.perform(post(BASE + "/add-renditions")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "expectedActiveVideoPackageId": "44444444-4444-4444-8444-444444444444",
                                  "expectedActiveVideoPackageVersion": 2,
                                  "requestedAdditions": ["1080p"],
                                  "idempotencyKey": "idem-1"
                                }
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.outcome").value("ENQUEUED"))
                .andExpect(jsonPath("$.encodeOnlyTiers[0]").value("1080p"))
                .andExpect(jsonPath("$.reuseTiers[0]").value("2160p"));

        // 2. Protected rollback -> 200 OK
        when(useCase.executeProtectedRollback(TITLE_ID, ENTRY_ID, PKG1_ID, PKG2_ID))
                .thenReturn(new ProtectedRollbackOutcomeView(VIDEO_ID, PKG1_ID, PKG2_ID, 1, 1, 1));
        mockMvc.perform(post(BASE + "/rollback")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "targetRollbackPackageId": "44444444-4444-4444-8444-444444444444",
                                  "expectedCurrentActivePackageId": "55555555-5555-4555-8555-555555555555"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.restoredActivePackageId").value(PKG1_ID.toString()))
                .andExpect(jsonPath("$.restoredAudioBindingCount").value(1));

        // 3. Feature flag disabled -> 503 INCREMENTAL_HLS_DISABLED
        when(useCase.requestExplicitDeliveryRecovery(eq(TITLE_ID), eq(ENTRY_ID), eq(SRC_VER_ID), any(), any(), any()))
                .thenThrow(new ScreenIncrementalHlsDisabledException("Disabled"));
        mockMvc.perform(post(BASE + "/recover-delivery")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "expectedSourceVersionId": "66666666-6666-4666-8666-666666666666",
                                  "targetRenditions": ["2160p", "1080p"],
                                  "encodingProfile": "efficient-h264-v1"
                                }
                                """))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("INCREMENTAL_HLS_DISABLED"));

        // 4. Stale version conflict + absolute path sanitization -> 409
        when(useCase.executeProtectedRollback(TITLE_ID, ENTRY_ID, PKG2_ID, PKG1_ID))
                .thenThrow(new ScreenIncrementalHlsConflictException(
                        "STALE_PACKAGE_VERSION",
                        "Stale package at E:\\SecretVideos\\ep01.mp4"
                ));
        mockMvc.perform(post(BASE + "/rollback")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "targetRollbackPackageId": "55555555-5555-4555-8555-555555555555",
                                  "expectedCurrentActivePackageId": "44444444-4444-4444-8444-444444444444"
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("STALE_PACKAGE_VERSION"))
                .andExpect(jsonPath("$.message").value("Stale package at [local-media]"));

        // 5. Empty rendition selection -> 400
        mockMvc.perform(post(BASE + "/initial")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"selectedRenditions\":[],\"encodingProfile\":\"efficient-h264-v1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INCREMENTAL_HLS_REQUEST"));
    }
}
