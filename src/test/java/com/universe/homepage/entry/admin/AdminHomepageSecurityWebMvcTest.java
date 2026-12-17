package com.universe.homepage.entry.admin;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidatePageDTO;
import com.universe.homepage.application.dto.AdminHomepageOverviewDTO;
import com.universe.homepage.application.ports.HomepageVideoPosterPort;
import com.universe.homepage.application.ports.HomepageVideoPreparePort;
import com.universe.homepage.application.ports.HomepageVideoProbePort;
import com.universe.homepage.application.usecase.GenerateHomepageVideoPosterUseCase;
import com.universe.homepage.application.usecase.GetAdminHomepageStateUseCase;
import com.universe.homepage.application.usecase.ListHomepageMediaCandidatesUseCase;
import com.universe.homepage.application.usecase.PrepareAndUploadHomepageVideoUseCase;
import com.universe.homepage.application.usecase.PublishHomepageDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageDefaultsToDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageRevisionToDraftUseCase;
import com.universe.homepage.application.usecase.SaveHomepageDraftUseCase;
import com.universe.homepage.application.usecase.UploadHomepageImageUseCase;
import com.universe.homepage.application.usecase.UploadHomepageVideoUseCase;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepagePosterProvenance;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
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
    @MockBean private UploadHomepageImageUseCase uploadHomepageImageUseCase;
    @MockBean private UploadHomepageVideoUseCase uploadHomepageVideoUseCase;
    @MockBean private PrepareAndUploadHomepageVideoUseCase prepareAndUploadHomepageVideoUseCase;
    @MockBean private GenerateHomepageVideoPosterUseCase generateHomepageVideoPosterUseCase;
    @MockBean private UserIdentityContract userIdentityContract;
    @MockBean private CurrentUserQueryPort currentUserQueryPort;
    @MockBean private AuthenticatedEmailResolver authenticatedEmailResolver;
    @MockBean private SpringDataUserJpaRepository userRepository;
    @MockBean private GoogleOAuthUserService googleOAuthUserService;
    @MockBean private UserDetailsService userDetailsService;

    @BeforeEach
    void setUp() {
        Mockito.reset(getAdminStateUseCase, publishDraftUseCase, saveDraftUseCase,
                listMediaCandidatesUseCase, uploadHomepageImageUseCase,
                uploadHomepageVideoUseCase, prepareAndUploadHomepageVideoUseCase,
                generateHomepageVideoPosterUseCase);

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

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    void adminMediaPickerEndpointHandlesNormalEmptyInvalidAndErrorStatesSafely() throws Exception {
        java.util.UUID assetId = java.util.UUID.randomUUID();
        java.util.UUID versionId = java.util.UUID.randomUUID();

        // 1. Normal eligible candidate response -> 200 OK with private no-store
        when(listMediaCandidatesUseCase.execute("homepage", 24)).thenReturn(List.of(
                new AdminHomepageMediaCandidateDTO(
                        assetId, versionId, 1, "IMAGE", "PUBLIC", "ACTIVE",
                        "hero.webp", "image/webp", 64_000L,
                        "https://res.cloudinary.com/demo/image/upload/v1/hero.webp",
                        "https://res.cloudinary.com/demo/image/upload/w_600/v1/hero.webp",
                        false, "PUBLIC_RIGHTS_APPROVED", true
                )
        ));
        mockMvc.perform(get("/admin/homepage/api/media-candidates").param("tag", "homepage").param("limit", "24"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$[0].assetId").value(assetId.toString()))
                .andExpect(jsonPath("$[0].currentVersionId").value(versionId.toString()))
                .andExpect(jsonPath("$[0].publishEligible").value(true));

        // 2. Empty result -> 200 OK empty JSON array
        when(listMediaCandidatesUseCase.execute("homepage", 24)).thenReturn(List.of());
        mockMvc.perform(get("/admin/homepage/api/media-candidates"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(content().json("[]"));

        // 3. Invalid client tag -> 400 Bad Request with localized Vietnamese ApiErrorBody
        Mockito.doThrow(new IllegalArgumentException("Client tag cannot exceed 64 characters."))
                .when(listMediaCandidatesUseCase).execute(anyString(), anyInt());
        mockMvc.perform(get("/admin/homepage/api/media-candidates").param("tag", "x".repeat(80)))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("INVALID_MEDIA_FILTER"))
                .andExpect(content().string(not(containsString("Client tag cannot exceed"))));

        // 4. Unexpected runtime error -> 500 with non-sensitive Vietnamese error, never leaking raw Java NPE message
        Mockito.doThrow(new NullPointerException("Created before upper bound cannot be null."))
                .when(listMediaCandidatesUseCase).execute(anyString(), anyInt());
        mockMvc.perform(get("/admin/homepage/api/media-candidates"))
                .andExpect(status().isInternalServerError())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("MEDIA_PICKER_LOAD_FAILED"))
                .andExpect(content().string(not(containsString("Created before upper bound"))))
                .andExpect(content().string(not(containsString("NullPointerException"))));

        // 5. Keyset paged=true mode returns cursor metadata and rejects malformed Instant cursor with 400
        java.time.Instant t0 = java.time.Instant.parse("2026-12-16T09:30:00Z");
        when(listMediaCandidatesUseCase.executePage("homepage", null, null, null, 24)).thenReturn(
                new AdminHomepageMediaCandidatePageDTO(List.of(), true, t0, t0.minusSeconds(10), assetId)
        );
        mockMvc.perform(get("/admin/homepage/api/media-candidates").param("paged", "true"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.nextAfterAssetId").value(assetId.toString()));

        mockMvc.perform(get("/admin/homepage/api/media-candidates").param("paged", "true").param("upperBound", "not-an-instant"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_MEDIA_FILTER"));
    }

    @Test
    void guestCannotUploadHomepageImage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "hero.png", "image/png", new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
        mockMvc.perform(multipart("/admin/homepage/api/media-upload").file(file).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    @WithMockUser(username = "user@universe.local", roles = "USER")
    void regularUserCannotUploadHomepageImage() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "hero.png", "image/png", new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
        mockMvc.perform(multipart("/admin/homepage/api/media-upload").file(file).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    void adminDirectImageUploadEnforcesCsrfValidationSizeProviderErrorsAndNoAutoPublishOrRights() throws Exception {
        byte[] pngHeader = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0};
        MockMultipartFile validFile = new MockMultipartFile("file", "hero.png", "image/png", pngHeader);

        // 1. Missing CSRF -> rejected
        mockMvc.perform(multipart("/admin/homepage/api/media-upload").file(validFile))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        // 2. Valid authorized upload -> 201 Created, no-store, immediately publishEligible=true, zero auto-save/publish
        java.util.UUID assetId = java.util.UUID.randomUUID();
        java.util.UUID versionId = java.util.UUID.randomUUID();
        when(uploadHomepageImageUseCase.execute(any(), Mockito.anyLong(), anyString(), anyString())).thenReturn(
                new AdminHomepageMediaCandidateDTO(
                        assetId, versionId, 1, "IMAGE", "PUBLIC", "ACTIVE",
                        "hero.png", "image/png", pngHeader.length,
                        "https://res.cloudinary.com/demo/image/upload/v1/hero.png",
                        "https://res.cloudinary.com/demo/image/upload/w_600/v1/hero.png",
                        false, "PENDING_RIGHTS", true
                )
        );
        mockMvc.perform(multipart("/admin/homepage/api/media-upload").file(validFile).with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.assetId").value(assetId.toString()))
                .andExpect(jsonPath("$.currentVersionId").value(versionId.toString()))
                .andExpect(jsonPath("$.publishEligible").value(true));
        Mockito.verify(saveDraftUseCase, Mockito.never()).execute(any());
        Mockito.verify(publishDraftUseCase, Mockito.never()).execute(any());

        // 3. Empty file -> 400 INVALID_MEDIA_FILE
        MockMultipartFile emptyFile = new MockMultipartFile("file", "empty.png", "image/png", new byte[0]);
        mockMvc.perform(multipart("/admin/homepage/api/media-upload").file(emptyFile).with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_MEDIA_FILE"));

        // 4. Invalid file type -> 400 INVALID_MEDIA_FILE
        Mockito.doThrow(new IllegalArgumentException("Chỉ hỗ trợ ảnh định dạng JPG, PNG hoặc WEBP."))
                .when(uploadHomepageImageUseCase).execute(any(), Mockito.anyLong(), anyString(), anyString());
        MockMultipartFile svgFile = new MockMultipartFile("file", "evil.svg", "image/svg+xml", "<svg/>".getBytes());
        mockMvc.perform(multipart("/admin/homepage/api/media-upload").file(svgFile).with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_MEDIA_FILE"));

        // 5. Storage provider failure -> 502 MEDIA_UPLOAD_FAILED without leaking provider secrets/stack
        Mockito.doThrow(new RuntimeException("Cloudinary API secret_xyz connection timeout"))
                .when(uploadHomepageImageUseCase).execute(any(), Mockito.anyLong(), anyString(), anyString());
        mockMvc.perform(multipart("/admin/homepage/api/media-upload").file(validFile).with(csrf()))
                .andExpect(status().isBadGateway())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("MEDIA_UPLOAD_FAILED"))
                .andExpect(content().string(not(containsString("secret_xyz"))));
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    void adminVideoUploadAndTypedMediaLibraryWorkWithoutManualRightsApprovalUi() throws Exception {
        byte[] mp4Header = new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 0, 0};
        MockMultipartFile validVideo = new MockMultipartFile("file", "hero-loop.mp4", "video/mp4", mp4Header);

        // 1. Missing CSRF -> rejected
        mockMvc.perform(multipart("/admin/homepage/api/media-upload-video")
                        .file(validVideo)
                        .param("sceneKey", "HERO")
                        .param("slot", "DESKTOP_VIDEO"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        // 2. Valid authorized video upload -> 201 Created, immediately publishEligible=true, no confirmation checkbox needed
        java.util.UUID assetId = java.util.UUID.randomUUID();
        java.util.UUID versionId = java.util.UUID.randomUUID();
        when(uploadHomepageVideoUseCase.execute(any(), Mockito.anyLong(), anyString(), anyString(), any(), any()))
                .thenReturn(new AdminHomepageMediaCandidateDTO(
                        assetId, versionId, 1, "VIDEO", "PUBLIC", "ACTIVE",
                        "hero-loop.mp4", "video/mp4", mp4Header.length,
                        "https://home-media.kiemlaiuni.com/homepage/videos/v1", null,
                        false, "PENDING_RIGHTS", true
                ));
        mockMvc.perform(multipart("/admin/homepage/api/media-upload-video")
                        .file(validVideo)
                        .param("sceneKey", "HERO")
                        .param("slot", "DESKTOP_VIDEO")
                        .with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.assetId").value(assetId.toString()))
                .andExpect(jsonPath("$.mediaType").value("VIDEO"))
                .andExpect(jsonPath("$.publishEligible").value(true));
        Mockito.verify(saveDraftUseCase, Mockito.never()).execute(any());
        Mockito.verify(publishDraftUseCase, Mockito.never()).execute(any());

        // 3. Invalid slot -> 400 INVALID_VIDEO_SLOT
        mockMvc.perform(multipart("/admin/homepage/api/media-upload-video")
                        .file(validVideo)
                        .param("sceneKey", "HERO")
                        .param("slot", "DESKTOP_IMAGE")
                        .with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_VIDEO_SLOT"));

        // 3b. Server-side FFprobe timeout -> 504 VIDEO_PROBE_TIMEOUT with no-store (never HTTP 400 blaming oversized video)
        Mockito.doThrow(new HomepageVideoProbePort.HomepageVideoProbeTimeoutException(
                "Quá thời gian phân tích tệp video trên máy chủ. Vui lòng thử tải lên lại sau giây lát.",
                HomepageVideoProbePort.TimeoutPhase.SUBPROCESS_EXECUTION,
                30_000L,
                30_050L
        )).when(uploadHomepageVideoUseCase).execute(any(), Mockito.anyLong(), anyString(), anyString(), any(), any());
        mockMvc.perform(multipart("/admin/homepage/api/media-upload-video")
                        .file(validVideo)
                        .param("sceneKey", "HERO")
                        .param("slot", "DESKTOP_VIDEO")
                        .with(csrf()))
                .andExpect(status().isGatewayTimeout())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("VIDEO_PROBE_TIMEOUT"))
                .andExpect(content().string(not(containsString("ngắn và nhẹ hơn"))));

        // 3c. Server-side FFprobe unavailable -> 503 VIDEO_PROBE_UNAVAILABLE with no-store
        Mockito.doThrow(new HomepageVideoProbePort.HomepageVideoProbeUnavailableException(
                "Dịch vụ kiểm tra định dạng video (FFprobe) hiện không khả dụng trên máy chủ.",
                new java.io.IOException("cannot run")
        )).when(uploadHomepageVideoUseCase).execute(any(), Mockito.anyLong(), anyString(), anyString(), any(), any());
        mockMvc.perform(multipart("/admin/homepage/api/media-upload-video")
                        .file(validVideo)
                        .param("sceneKey", "HERO")
                        .param("slot", "DESKTOP_VIDEO")
                        .with(csrf()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("VIDEO_PROBE_UNAVAILABLE"));

        // 4. Typed media-candidates VIDEO query routes to executePageForMediaType
        java.time.Instant t0 = java.time.Instant.parse("2026-12-16T10:30:00Z");
        when(listMediaCandidatesUseCase.executePageForMediaType("VIDEO", null, null, null, 24))
                .thenReturn(new AdminHomepageMediaCandidatePageDTO(List.of(), false, t0, null, null));
        mockMvc.perform(get("/admin/homepage/api/media-candidates")
                        .param("mediaType", "VIDEO")
                        .param("paged", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasMore").value(false));

        // 5. Overview page no longer exposes obsolete manual rights modal or rights-approval controls
        mockMvc.perform(get("/admin/homepage"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("hpRightsModal"))))
                .andExpect(content().string(not(containsString("data-can-manage-rights"))))
                .andExpect(content().string(not(containsString("Quyền sử dụng công khai"))));

        // 6. Obsolete manual UI rights endpoint is removed from AdminHomepageController
        mockMvc.perform(post("/admin/homepage/api/media-rights")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mediaAssetId\":\"" + assetId + "\",\"mediaVersionId\":\"" + versionId + "\",\"rightsStatus\":\"PUBLIC_RIGHTS_APPROVED\",\"rightsNote\":\"ok\",\"publicUsageConfirmed\":true}"))
                .andExpect(status().isNotFound());
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    void adminVideoPreparationEndpointEnforcesCsrfDiagnosticsAndBoundedErrors() throws Exception {
        byte[] mp4Header = new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 0, 0};
        MockMultipartFile srcVideo = new MockMultipartFile("file", "portrait-clip.mp4", "video/mp4", mp4Header);

        // 1. Fast-path dimension failure includes structured diagnostics payload for UI preparation prompt
        Mockito.doThrow(new UploadHomepageVideoUseCase.HomepageVideoValidationException(
                "Kích thước video Desktop phải nằm trong khoảng 640×360 đến 1920×1080 px (hiện tại: 1080×1920 px).",
                new UploadHomepageVideoUseCase.VideoDiagnostics(1080, 1920, 5.0d, 2_000_000L, "h264", 0, 1_270_000L, true, List.of("DIMENSIONS"))
        )).when(uploadHomepageVideoUseCase).execute(any(), Mockito.anyLong(), anyString(), anyString(), any(), any());
        mockMvc.perform(multipart("/admin/homepage/api/media-upload-video")
                        .file(srcVideo)
                        .param("sceneKey", "HERO")
                        .param("slot", "DESKTOP_VIDEO")
                        .with(csrf()))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("INVALID_MEDIA_FILE"))
                .andExpect(jsonPath("$.details.width").value(1080))
                .andExpect(jsonPath("$.details.height").value(1920))
                .andExpect(jsonPath("$.details.preparable").value(true));

        // 2. Missing CSRF on /media-prepare-video -> rejected
        mockMvc.perform(multipart("/admin/homepage/api/media-prepare-video")
                        .file(srcVideo)
                        .param("sceneKey", "HERO")
                        .param("slot", "DESKTOP_VIDEO")
                        .param("confirmPrepare", "true"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        // 3. Valid confirmed prepare -> 201 Created, no-store, zero auto-save/publish
        java.util.UUID assetId = java.util.UUID.randomUUID();
        java.util.UUID versionId = java.util.UUID.randomUUID();
        when(prepareAndUploadHomepageVideoUseCase.execute(any())).thenReturn(new AdminHomepageMediaCandidateDTO(
                assetId, versionId, 1, "VIDEO", "PUBLIC", "ACTIVE",
                "portrait-clip.mp4", "video/mp4", 900_000L,
                "https://home-media.kiemlaiuni.com/homepage/videos/prepared-v1", null,
                false, "PENDING_RIGHTS", true
        ));
        mockMvc.perform(multipart("/admin/homepage/api/media-prepare-video")
                        .file(srcVideo)
                        .param("sceneKey", "HERO")
                        .param("slot", "DESKTOP_VIDEO")
                        .param("confirmPrepare", "true")
                        .param("aspectMode", "16:9")
                        .param("focalX", "50")
                        .param("focalY", "25")
                        .param("trimStartSeconds", "0")
                        .param("trimDurationSeconds", "5")
                        .with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.assetId").value(assetId.toString()))
                .andExpect(jsonPath("$.publishEligible").value(true));
        Mockito.verify(saveDraftUseCase, Mockito.never()).execute(any());
        Mockito.verify(publishDraftUseCase, Mockito.never()).execute(any());

        // 4. Busy concurrency cap -> 429 VIDEO_PREPARE_BUSY
        Mockito.doThrow(new HomepageVideoPreparePort.HomepageVideoPrepareBusyException("Máy chủ đang chuẩn hóa một video khác."))
                .when(prepareAndUploadHomepageVideoUseCase).execute(any());
        mockMvc.perform(multipart("/admin/homepage/api/media-prepare-video")
                        .file(srcVideo).param("sceneKey", "HERO").param("slot", "DESKTOP_VIDEO").param("confirmPrepare", "true").with(csrf()))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("VIDEO_PREPARE_BUSY"));

        // 5. Timeout -> 504 VIDEO_PREPARE_TIMEOUT
        Mockito.doThrow(new HomepageVideoPreparePort.HomepageVideoPrepareTimeoutException("Quá thời gian chuẩn hóa.", 60_000L, 60_100L))
                .when(prepareAndUploadHomepageVideoUseCase).execute(any());
        mockMvc.perform(multipart("/admin/homepage/api/media-prepare-video")
                        .file(srcVideo).param("sceneKey", "HERO").param("slot", "DESKTOP_VIDEO").param("confirmPrepare", "true").with(csrf()))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.code").value("VIDEO_PREPARE_TIMEOUT"));

        // 6. Feature toggle disabled -> 503 VIDEO_PREPARE_UNAVAILABLE
        Mockito.doThrow(new HomepageVideoPreparePort.HomepageVideoPrepareUnavailableException("Tính năng chuẩn hóa video đang tạm tắt.", null))
                .when(prepareAndUploadHomepageVideoUseCase).execute(any());
        mockMvc.perform(multipart("/admin/homepage/api/media-prepare-video")
                        .file(srcVideo).param("sceneKey", "HERO").param("slot", "DESKTOP_VIDEO").param("confirmPrepare", "true").with(csrf()))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("VIDEO_PREPARE_UNAVAILABLE"));
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    void adminVideoPosterEndpointAndInlineUploadPosterEnforceCsrfNoStoreAndBoundedErrors() throws Exception {
        java.util.UUID videoId = java.util.UUID.randomUUID();
        java.util.UUID videoVer = java.util.UUID.randomUUID();
        java.util.UUID posterId = java.util.UUID.randomUUID();
        java.util.UUID posterVer = java.util.UUID.randomUUID();

        AdminHomepageMediaCandidateDTO posterDto = new AdminHomepageMediaCandidateDTO(
                posterId, posterVer, 1, "IMAGE", "PUBLIC", "ACTIVE",
                "hero-loop-poster-1000ms.jpg", "image/jpeg", 48_000L,
                "https://res.cloudinary.com/demo/image/upload/v1/kiemlai/homepage/hero-poster.jpg",
                "https://res.cloudinary.com/demo/image/upload/w_600/v1/kiemlai/homepage/hero-poster.jpg",
                false, "PENDING_RIGHTS", true
        );
        HomepagePosterProvenance prov = HomepagePosterProvenance.autoVideoFrame(videoId, videoVer, 1000);

        // 1. Missing CSRF on /media-video-poster -> rejected
        mockMvc.perform(post("/admin/homepage/api/media-video-poster")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"videoAssetId\":\"" + videoId + "\",\"videoVersionId\":\"" + videoVer + "\"}"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        // 2. Valid /media-video-poster -> 200 OK with no-store, poster, provenance, reusedExisting
        when(generateHomepageVideoPosterUseCase.generateOrReuseForStoredVideo(videoId, videoVer, null))
                .thenReturn(new GenerateHomepageVideoPosterUseCase.VideoPosterResult(posterDto, prov, true));
        mockMvc.perform(post("/admin/homepage/api/media-video-poster")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"videoAssetId\":\"" + videoId + "\",\"videoVersionId\":\"" + videoVer + "\"}"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.poster.assetId").value(posterId.toString()))
                .andExpect(jsonPath("$.provenance.source").value("AUTO_VIDEO_FRAME"))
                .andExpect(jsonPath("$.reusedExisting").value(true));

        // 3. Busy -> 429 VIDEO_POSTER_BUSY
        Mockito.doThrow(new HomepageVideoPosterPort.HomepageVideoPosterBusyException("Đang trích xuất ảnh chờ khác."))
                .when(generateHomepageVideoPosterUseCase).generateOrReuseForStoredVideo(any(), any(), any());
        mockMvc.perform(post("/admin/homepage/api/media-video-poster")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"videoAssetId\":\"" + videoId + "\"}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("VIDEO_POSTER_BUSY"));

        // 4. Timeout -> 504 VIDEO_POSTER_TIMEOUT
        Mockito.doThrow(new HomepageVideoPosterPort.HomepageVideoPosterTimeoutException("Quá thời gian.", 20_000L, 20_100L))
                .when(generateHomepageVideoPosterUseCase).generateOrReuseForStoredVideo(any(), any(), any());
        mockMvc.perform(post("/admin/homepage/api/media-video-poster")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"videoAssetId\":\"" + videoId + "\"}"))
                .andExpect(status().isGatewayTimeout())
                .andExpect(jsonPath("$.code").value("VIDEO_POSTER_TIMEOUT"));

        // 5. Disabled -> 503 VIDEO_POSTER_UNAVAILABLE
        Mockito.doThrow(new HomepageVideoPosterPort.HomepageVideoPosterUnavailableException("Tính năng tạo poster đang tắt.", null))
                .when(generateHomepageVideoPosterUseCase).generateOrReuseForStoredVideo(any(), any(), any());
        mockMvc.perform(post("/admin/homepage/api/media-video-poster")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"videoAssetId\":\"" + videoId + "\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("VIDEO_POSTER_UNAVAILABLE"));

        // 6. Inline generatePoster=true on /media-upload-video returns unwrapped top-level assetId + generatedPoster + posterProvenance
        byte[] mp4Header = new byte[]{0, 0, 0, 20, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 0, 0, 0, 0};
        MockMultipartFile validVideo = new MockMultipartFile("file", "hero-loop.mp4", "video/mp4", mp4Header);
        AdminHomepageMediaCandidateDTO videoDto = new AdminHomepageMediaCandidateDTO(
                videoId, videoVer, 1, "VIDEO", "PUBLIC", "ACTIVE",
                "hero-loop.mp4", "video/mp4", mp4Header.length,
                "https://home-media.kiemlaiuni.com/homepage/videos/v1", null,
                false, "PENDING_RIGHTS", true
        );
        when(uploadHomepageVideoUseCase.executeForSceneWithPoster(
                any(), Mockito.anyLong(), anyString(), anyString(), anyString(), any(),
                Mockito.anyBoolean(), Mockito.anyBoolean(), any(), any()
        )).thenReturn(new UploadHomepageVideoUseCase.VideoUploadWithPosterResult(
                videoDto, posterDto, prov, false, null
        ));
        mockMvc.perform(multipart("/admin/homepage/api/media-upload-video")
                        .file(validVideo)
                        .param("sceneKey", "HERO")
                        .param("slot", "DESKTOP_VIDEO")
                        .param("generatePoster", "true")
                        .with(csrf()))
                .andExpect(status().isCreated())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.assetId").value(videoId.toString()))
                .andExpect(jsonPath("$.generatedPoster.assetId").value(posterId.toString()))
                .andExpect(jsonPath("$.posterProvenance.source").value("AUTO_VIDEO_FRAME"));
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    void publishMapsHibernateStaleObjectAndJpaOptimisticLockExceptionsToHttp409WithoutLeakingInternals() throws Exception {
        // 1. Reproduce UAT-F04 runtime stack: Spring ObjectOptimisticLockingFailureException wrapping Hibernate StaleObjectStateException
        var hibernateStale = new org.hibernate.StaleObjectStateException(
                "com.universe.homepage.infrastructure.persistence.HomepageConfigStateJpaEntity", "DEFAULT"
        );
        var springOptLock = new org.springframework.orm.ObjectOptimisticLockingFailureException(
                "com.universe.homepage.infrastructure.persistence.HomepageConfigStateJpaEntity", "DEFAULT", hibernateStale
        );
        Mockito.doThrow(springOptLock).when(publishDraftUseCase).execute(any());

        mockMvc.perform(post("/admin/homepage/api/publish")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateVersion\":3}"))
                .andExpect(status().isConflict())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("OPTIMISTIC_LOCK_CONFLICT"))
                .andExpect(content().string(not(containsString("StaleObjectStateException"))))
                .andExpect(content().string(not(containsString("HomepageConfigStateJpaEntity"))));

        // 2. Direct Jakarta OptimisticLockException (e.g., commit-time flush boundary) -> also HTTP 409
        Mockito.doThrow(new jakarta.persistence.OptimisticLockException("Row was updated concurrently"))
                .when(publishDraftUseCase).execute(any());

        mockMvc.perform(post("/admin/homepage/api/publish")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"expectedStateVersion\":3}"))
                .andExpect(status().isConflict())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.code").value("OPTIMISTIC_LOCK_CONFLICT"))
                .andExpect(content().string(not(containsString("Row was updated concurrently"))));
    }
}
