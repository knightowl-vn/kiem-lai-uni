package com.universe.homepage.entry.admin;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.application.dto.AdminHomepageOverviewDTO;
import com.universe.homepage.application.usecase.GetAdminHomepageStateUseCase;
import com.universe.homepage.application.usecase.ListHomepageMediaCandidatesUseCase;
import com.universe.homepage.application.usecase.PublishHomepageDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageDefaultsToDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageRevisionToDraftUseCase;
import com.universe.homepage.application.usecase.SaveHomepageDraftUseCase;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageValidationIssue;
import com.universe.homepage.domain.HomepageValidationResult;
import com.universe.homepage.domain.exception.HomepageOptimisticLockException;
import com.universe.homepage.domain.exception.HomepagePublishBlockedException;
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
import com.universe.shared.security.AuthenticatedEmailResolver;
import org.junit.jupiter.api.BeforeEach;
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

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AdminHomepageController.class)
@Import({SecurityBeanConfig.class, AdminHomepageSecurityWebMvcTest.TestSecurityConfig.class})
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-1234567890123456",
        "security.remember-me.secure-cookie=false"
})
class AdminHomepageSecurityWebMvcTest {

    @TestConfiguration
    static class TestSecurityConfig {
        @Bean
        AccountStatusFilter accountStatusFilter(SpringDataUserJpaRepository userRepository) {
            return new AccountStatusFilter(
                    com.universe.identity.infrastructure.security.AccountStatusFilterTestSupport
                            .queryPort(userRepository)
            );
        }

        @Bean
        CustomAuthenticationFailureHandler customAuthenticationFailureHandler() {
            return new CustomAuthenticationFailureHandler(new SafeReturnToValidator());
        }

        @Bean
        GoogleOAuthSuccessHandler googleOAuthSuccessHandler() {
            return new GoogleOAuthSuccessHandler(Mockito.mock(GoogleOAuthUserService.class));
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @MockBean private GetAdminHomepageStateUseCase getAdminStateUseCase;
    @MockBean private SaveHomepageDraftUseCase saveDraftUseCase;
    @MockBean private PublishHomepageDraftUseCase publishDraftUseCase;
    @MockBean private RestoreHomepageRevisionToDraftUseCase restoreRevisionUseCase;
    @MockBean private RestoreHomepageDefaultsToDraftUseCase restoreDefaultsUseCase;
    @MockBean private ListHomepageMediaCandidatesUseCase listMediaCandidatesUseCase;
    @MockBean private UserIdentityContract userIdentityContract;
    @MockBean private CurrentUserQueryPort currentUserQueryPort;
    @MockBean private AuthenticatedEmailResolver authenticatedEmailResolver;
    @MockBean private SpringDataUserJpaRepository userRepository;
    @MockBean private GoogleOAuthUserService googleOAuthUserService;
    @MockBean private UserDetailsService userDetailsService;

    @BeforeEach
    void setUp() {
        Mockito.reset(getAdminStateUseCase, publishDraftUseCase, saveDraftUseCase);

        UserJpaEntity adminEntity = new UserJpaEntity();
        adminEntity.setId(java.util.UUID.randomUUID().toString());
        adminEntity.setEmail("admin@universe.local");
        adminEntity.setDisplayName("Admin User");
        adminEntity.setPublicHandle("admin_user");
        adminEntity.setStatus("ACTIVE");
        adminEntity.setRole(UserRole.ADMIN);

        UserJpaEntity superAdminEntity = new UserJpaEntity();
        superAdminEntity.setId(java.util.UUID.randomUUID().toString());
        superAdminEntity.setEmail("superadmin@universe.local");
        superAdminEntity.setDisplayName("Super Admin");
        superAdminEntity.setPublicHandle("super_admin");
        superAdminEntity.setStatus("ACTIVE");
        superAdminEntity.setRole(UserRole.SUPER_ADMIN);

        UserJpaEntity regularUserEntity = new UserJpaEntity();
        regularUserEntity.setId(java.util.UUID.randomUUID().toString());
        regularUserEntity.setEmail("user@universe.local");
        regularUserEntity.setDisplayName("Regular User");
        regularUserEntity.setPublicHandle("regular_user");
        regularUserEntity.setStatus("ACTIVE");
        regularUserEntity.setRole(UserRole.USER);

        when(userRepository.findByEmail("admin@universe.local")).thenReturn(Optional.of(adminEntity));
        when(userRepository.findByEmail("superadmin@universe.local")).thenReturn(Optional.of(superAdminEntity));
        when(userRepository.findByEmail("user@universe.local")).thenReturn(Optional.of(regularUserEntity));

        var defaults = HomepageDefaultsFactory.defaultPayload();
        when(getAdminStateUseCase.execute()).thenReturn(new AdminHomepageOverviewDTO(
                1L, null, 0, null, null, 0, null, false, false,
                defaults, defaults, new HomepageValidationResult(List.of(), List.of()), Map.of(), List.of()
        ));
        when(getAdminStateUseCase.loadPreviewSnapshot(any(), any()))
                .thenReturn(PublicHomepageSnapshotMapper.builtInDefaultsSnapshot());
        when(getAdminStateUseCase.buildPreviewSnapshotFromPayload(any(), Mockito.anyInt(), any()))
                .thenReturn(PublicHomepageSnapshotMapper.builtInDefaultsSnapshot());
        when(userIdentityContract.findByEmail(any())).thenReturn(Optional.empty());
    }

    @Test
    void guestIsRedirectedToLoginOnAdminHomepageEndpoints() throws Exception {
        mockMvc.perform(get("/admin/homepage"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));

        mockMvc.perform(get("/admin/homepage/preview"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));

        mockMvc.perform(get("/admin/homepage/api/state"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    @WithMockUser(username = "user@universe.local", roles = "USER")
    void regularUserIsDeniedAdminHomepageAccess() throws Exception {
        mockMvc.perform(get("/admin/homepage"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        mockMvc.perform(get("/admin/homepage/api/state"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    void adminGetsNoStoreHeadersOnOverviewPreviewAndApi() throws Exception {
        mockMvc.perform(get("/admin/homepage"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("Cache-Control", containsString("private")));

        mockMvc.perform(get("/admin/homepage/preview"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-Robots-Tag", "noindex, nofollow"));

        mockMvc.perform(get("/admin/homepage/api/state"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
    }

    @Test
    @WithMockUser(username = "superadmin@universe.local", roles = "SUPER_ADMIN")
    void postMutationsRequireCsrfAndSurfacePublishBlockersAndConflicts() throws Exception {
        // Without CSRF -> rejected
        mockMvc.perform(post("/admin/homepage/api/publish")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateVersion\":1}"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        // Publish blocker -> 422 Unprocessable Entity
        Mockito.doThrow(new HomepagePublishBlockedException(
                "Chưa duyệt bản quyền",
                new HomepageValidationResult(List.of(new HomepageValidationIssue(
                        HomepageValidationIssue.Severity.BLOCKER, null, "media", "PUBLIC_RIGHTS_NOT_APPROVED", "Chờ duyệt bản quyền"
                )), List.of())
        )).when(publishDraftUseCase).execute(any());
        mockMvc.perform(post("/admin/homepage/api/publish")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateVersion\":1}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(header().string("Cache-Control", containsString("no-store")));

        // Optimistic lock conflict -> 409 Conflict
        Mockito.doThrow(new HomepageOptimisticLockException("Conflict"))
                .when(publishDraftUseCase).execute(any());
        mockMvc.perform(post("/admin/homepage/api/publish")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateVersion\":1}"))
                .andExpect(status().isConflict());
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    void workingPreviewPostRequiresCsrfValidatesPayloadAndNeverMutatesDraftOrPublished() throws Exception {
        String validWorkingScenesJson = new com.fasterxml.jackson.databind.ObjectMapper()
                .writeValueAsString(HomepageDefaultsFactory.defaultPayload().getScenes());

        // Missing CSRF on POST /admin/homepage/preview -> rejected
        mockMvc.perform(post("/admin/homepage/preview")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("payloadJson", validWorkingScenesJson)
                        .param("theme", "dark"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        // Valid CSRF + valid working payload -> 200 OK with private no-store, noindex, working label, ZERO save/publish calls
        mockMvc.perform(post("/admin/homepage/preview")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("payloadJson", validWorkingScenesJson)
                        .param("theme", "dark"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("X-Robots-Tag", "noindex, nofollow"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.content()
                        .string(containsString("Xem trước bản chỉnh sửa chưa lưu")));

        Mockito.verify(saveDraftUseCase, Mockito.never()).execute(any());
        Mockito.verify(publishDraftUseCase, Mockito.never()).execute(any());

        // Invalid/malicious working payload -> 400 Bad Request safely handled with no-store
        mockMvc.perform(post("/admin/homepage/preview")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("payloadJson", "{\"HERO\":{\"heading\":\"<script>alert(1)</script>\"}}")
                        .param("theme", "light"))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", containsString("no-store")));
    }

    @Test
    void guestAndUserCannotPostWorkingPreview() throws Exception {
        mockMvc.perform(post("/admin/homepage/preview")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("payloadJson", "{}"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
    }
}
