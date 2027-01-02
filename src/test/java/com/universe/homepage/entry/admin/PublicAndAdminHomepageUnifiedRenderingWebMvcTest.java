package com.universe.homepage.entry.admin;

import tools.jackson.databind.ObjectMapper;
import com.universe.configuration.SecurityBeanConfig;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.usecase.GetAdminHomepageStateUseCase;
import com.universe.homepage.application.usecase.ListHomepageMediaCandidatesUseCase;
import com.universe.homepage.application.usecase.PublishHomepageDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageDefaultsToDraftUseCase;
import com.universe.homepage.application.usecase.RestoreHomepageRevisionToDraftUseCase;
import com.universe.homepage.application.usecase.SaveHomepageDraftUseCase;
import com.universe.homepage.application.usecase.UpdateHomepageMediaRightsUseCase;
import com.universe.homepage.application.usecase.UploadHomepageImageUseCase;
import com.universe.homepage.application.usecase.UploadHomepageVideoUseCase;
import com.universe.homepage.contracts.dto.HomepageFontFamily;
import com.universe.homepage.contracts.dto.HomepageFontWeight;
import com.universe.homepage.contracts.dto.HomepageTextAlign;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageSceneKey;
import com.universe.homepage.domain.HomepageScrimConfig;
import com.universe.homepage.domain.HomepageTextBackdropConfig;
import com.universe.homepage.domain.HomepageTextMotionConfig;
import com.universe.homepage.domain.HomepageTypographyConfig;
import com.universe.identity.application.oauth.GoogleOAuthUserService;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.contracts.interfaces.UserIdentityContract;
import com.universe.identity.domain.UserRole;
import com.universe.identity.entry.web.IdentityPageController;
import com.universe.identity.infrastructure.persistence.SpringDataUserJpaRepository;
import com.universe.identity.infrastructure.persistence.UserJpaEntity;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.identity.infrastructure.security.SafeReturnToValidator;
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
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {IdentityPageController.class, AdminHomepageController.class})
@Import({SecurityBeanConfig.class, PublicAndAdminHomepageUnifiedRenderingWebMvcTest.TestSecurityConfig.class})
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-unified-home-render-12345",
        "security.remember-me.secure-cookie=false"
})
class PublicAndAdminHomepageUnifiedRenderingWebMvcTest {

    @TestConfiguration
    static class TestSecurityConfig {
        @Bean
        AccountStatusFilter accountStatusFilter(SpringDataUserJpaRepository userRepository) {
            return new AccountStatusFilter(
                    com.universe.identity.infrastructure.security.AccountStatusFilterTestSupport.queryPort(userRepository)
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

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    @MockitoBean private PublicHomepageReadContract publicHomepageReadContract;
    @MockitoBean private GetAdminHomepageStateUseCase getAdminStateUseCase;
    @MockitoBean private SaveHomepageDraftUseCase saveDraftUseCase;
    @MockitoBean private PublishHomepageDraftUseCase publishDraftUseCase;
    @MockitoBean private RestoreHomepageRevisionToDraftUseCase restoreRevisionUseCase;
    @MockitoBean private RestoreHomepageDefaultsToDraftUseCase restoreDefaultsUseCase;
    @MockitoBean private ListHomepageMediaCandidatesUseCase listMediaCandidatesUseCase;
    @MockitoBean private UploadHomepageImageUseCase uploadHomepageImageUseCase;
    @MockitoBean private UploadHomepageVideoUseCase uploadHomepageVideoUseCase;
    @MockitoBean private UpdateHomepageMediaRightsUseCase updateHomepageMediaRightsUseCase;
    @MockitoBean private UserIdentityContract userIdentityContract;
    @MockitoBean private CurrentUserQueryPort currentUserQueryPort;
    @MockitoBean private AuthenticatedEmailResolver authenticatedEmailResolver;
    @MockitoBean private SpringDataUserJpaRepository userRepository;
    @MockitoBean private GoogleOAuthUserService googleOAuthUserService;
    @MockitoBean private UserDetailsService userDetailsService;

    @BeforeEach
    void setUp() {
        UserJpaEntity adminEntity = new UserJpaEntity();
        adminEntity.setId(UUID.randomUUID().toString());
        adminEntity.setEmail("admin@universe.local");
        adminEntity.setDisplayName("Admin");
        adminEntity.setPublicHandle("admin");
        adminEntity.setStatus("ACTIVE");
        adminEntity.setRole(UserRole.ADMIN);
        when(userRepository.findByEmail("admin@universe.local")).thenReturn(Optional.of(adminEntity));
        when(publicHomepageReadContract.getActivePublishedSnapshot())
                .thenReturn(PublicHomepageSnapshotMapper.builtInDefaultsSnapshot());
    }

    @Test
    @WithAnonymousUser
    @DisplayName("I1: Native HOME04 defaults emit zero custom-position or typography attributes and keep X-Frame-Options DENY")
    void publicDefaultsPreserveNativeHome04FastPathAndFrameDeny() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(content().string(containsString("id=\"sceneHero\"")))
                .andExpect(content().string(containsString("id=\"sceneFooter\"")))
                .andExpect(content().string(containsString("data-fixture=\"placeholder\"")))
                .andExpect(content().string(not(containsString("data-content-pos-desktop="))))
                .andExpect(content().string(not(containsString("data-content-pos-mobile="))))
                .andExpect(content().string(not(containsString("data-typo-desktop-"))))
                .andExpect(content().string(not(containsString("data-typo-mobile-"))))
                .andExpect(content().string(not(containsString("data-admin-preview="))));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("I1: Published snapshot dynamically binds custom copy, focal points, positions, typography, and pinned image URLs safely")
    void publicHomepageDynamicallyBindsPublishedSnapshot() throws Exception {
        UUID assetId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        String deskUrl = "https://res.cloudinary.com/demo/image/upload/v1/hero-desk.webp";
        String mobUrl = "https://res.cloudinary.com/demo/image/upload/v1/hero-mob.webp";

        HomepageConfigurationPayload payload = customPayload(assetId, versionId, "Kiếm Lai Custom", 50, 40, 120);
        HomepageRevision rev = new HomepageRevision(
                UUID.randomUUID(), 7, HomepageRevisionStatus.PUBLISHED, payload,
                "Release 7", null, Instant.now(), null, Instant.now(), null
        );
        HomepageMediaAssetInfo info = new HomepageMediaAssetInfo(
                assetId, versionId, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                "hero.webp", "image/webp", 50_000L, deskUrl, deskUrl, false
        );
        UUID mobAssetId = payload.scene(HomepageSceneKey.HERO).mobileImageAssetId();
        UUID mobVersionId = payload.scene(HomepageSceneKey.HERO).mobileImageVersionId();
        HomepageMediaAssetInfo mobInfo = new HomepageMediaAssetInfo(
                mobAssetId, mobVersionId, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                "hero-m.webp", "image/webp", 40_000L, mobUrl, mobUrl, false
        );

        PublicHomepageSnapshotDTO snapshot = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                rev,
                Map.of(
                        HomepageAssetVersionKey.of(assetId, versionId), info,
                        HomepageAssetVersionKey.of(mobAssetId, mobVersionId), mobInfo
                ),
                Map.of(
                        HomepageAssetVersionKey.of(assetId, versionId), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED,
                        HomepageAssetVersionKey.of(mobAssetId, mobVersionId), HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED
                )
        );
        assertThat(snapshot.usingBuiltInDefaults()).isFalse();
        when(publicHomepageReadContract.getActivePublishedSnapshot()).thenReturn(snapshot);

        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Kiếm Lai Custom")))
                .andExpect(content().string(containsString(deskUrl)))
                .andExpect(content().string(containsString(mobUrl)))
                .andExpect(content().string(containsString("--kl-focal-desktop:42% 33%;--kl-focal-mobile:55% 28%;")))
                .andExpect(content().string(containsString("data-content-pos-desktop=\"50,40\"")))
                .andExpect(content().string(containsString("data-typo-desktop-font=\"BE_VIETNAM_PRO\"")))
                .andExpect(content().string(containsString("data-typo-desktop-heading-scale=\"120\"")))
                .andExpect(content().string(containsString("data-typo-desktop-weight=\"BOLD\"")))
                .andExpect(content().string(containsString("data-typo-desktop-color=\"#FAF7F0\"")))
                .andExpect(content().string(containsString("data-typo-desktop-align=\"CENTER\"")));
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    @DisplayName("I2 + INT-F04 + INT-F05: Unified Admin preview uses shared home.html, renders unsaved edits with usingBuiltInDefaults=false, isolates theme & SAMEORIGIN framing, and obsolete preview.html is deleted")
    void unifiedAdminPreviewRendersUnsavedChangesThroughSharedHomeRenderer() throws Exception {
        assertThat(Files.exists(Path.of("src/main/resources/templates/admin/homepage/preview.html")))
                .as("Obsolete duplicate Admin preview template must be removed (INT-F04)")
                .isFalse();

        HomepageConfigurationPayload workingPayload = customPayload(null, null, "Bản Chưa Lưu", 50, 50, 115);
        PublicHomepageSnapshotDTO workingSnapshot = PublicHomepageSnapshotMapper.toAdminPreviewSnapshotByVersion(
                null, 0, workingPayload, Map.of(), Map.of()
        );
        // INT-F05: Unsaved custom configuration must NOT be classified as built-in defaults merely because revisionId == null
        assertThat(workingSnapshot.revisionId()).isNull();
        assertThat(workingSnapshot.usingBuiltInDefaults()).isFalse();

        // Restoring built-in defaults payload still sets usingBuiltInDefaults = true
        PublicHomepageSnapshotDTO defaultPreview = PublicHomepageSnapshotMapper.toAdminPreviewSnapshotByVersion(
                null, 0, HomepageDefaultsFactory.defaultPayload(), Map.of(), Map.of()
        );
        assertThat(defaultPreview.usingBuiltInDefaults()).isTrue();

        when(getAdminStateUseCase.buildPreviewSnapshotFromPayload(any(), anyInt(), any())).thenReturn(workingSnapshot);

        String payloadJson = objectMapper.writeValueAsString(workingPayload.getScenes());
        mockMvc.perform(post("/admin/homepage/preview")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("payloadJson", payloadJson)
                        .param("theme", "dark"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(header().string("Cache-Control", containsString("private")))
                .andExpect(header().string("X-Robots-Tag", "noindex, nofollow"))
                .andExpect(header().string("X-Frame-Options", "SAMEORIGIN"))
                .andExpect(header().string("Content-Security-Policy", "frame-ancestors 'self'"))
                .andExpect(content().string(containsString("data-admin-preview=\"true\"")))
                .andExpect(content().string(containsString("data-preview-source=\"working\"")))
                .andExpect(content().string(containsString("data-preview-theme=\"dark\"")))
                .andExpect(content().string(containsString("data-preview-poster-first=\"true\"")))
                .andExpect(content().string(containsString("/css/home-cinema.css")))
                .andExpect(content().string(containsString("/js/home/home-content-position.js")))
                .andExpect(content().string(containsString("Xem trước bản chỉnh sửa chưa lưu")))
                .andExpect(content().string(containsString("Bản Chưa Lưu")))
                .andExpect(content().string(containsString("data-content-pos-desktop=\"50,50\"")))
                .andExpect(content().string(containsString("data-typo-desktop-heading-scale=\"115\"")));

        // Verify Public "/" still serves unchanged default published state and DENY framing
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(content().string(not(containsString("Bản Chưa Lưu"))));

        // Verify Admin overview page loads shared home-content-position.js, home-text-motion.js, and home-scrim.js and stays X-Frame-Options DENY
        mockMvc.perform(get("/admin/homepage"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(content().string(containsString("/js/home/home-content-position.js")))
                .andExpect(content().string(containsString("/js/home/home-text-motion.js")))
                .andExpect(content().string(containsString("/js/home/home-scrim.js")))
                .andExpect(content().string(containsString("hp-drawer--studio")));
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    @DisplayName("HOME06C.2C: Public /home and Admin POST /preview render dynamic custom scene, dynamic nav rail, Hero cue target, and text motion attributes")
    void dynamicCustomSceneAndTextMotionRenderAcrossPublicAndAdminPreview() throws Exception {
        java.util.List<HomepageSceneConfig> ordered = new java.util.ArrayList<>(
                HomepageDefaultsFactory.defaultPayload().orderedScenes()
        );
        ordered.set(0, ordered.get(0).withMotion(
                new HomepageTextMotionConfig("STAGGER_REVEAL", 1100, 100, 36, "CINEMATIC", "ONCE_PER_PAGE"),
                new HomepageTextMotionConfig("FADE_IN", 650, 0, 0, "EASE_OUT", "EVERY_ENTRY")
        ));
        HomepageSceneConfig comics = new HomepageSceneConfig(
                "CUSTOM_C011C011C011", true, true, "Truyện tranh", "Truyện tranh", null,
                null, null, null, null, false, null, null, false, null, null,
                50, 50, 50, 45, 24, 52, 50, 66,
                "Truyện tranh Kiếm Lai", "Sắp ra mắt", "Nét vẽ thủy mặc", "Chuyển thể truyện tranh màu chính thức.",
                "Sắp ra mắt", null, "Ảnh bìa truyện tranh",
                null, null,
                new HomepageTextMotionConfig("BLUR_REVEAL", 950, 50, 20, "EASE_OUT", "EVERY_ENTRY"),
                new HomepageTextMotionConfig("FADE_UP", 700, 0, 24, "EASE_OUT", "EVERY_ENTRY")
        );
        // Insert immediately after HERO so Hero scroll cue targets #sceneCustom_C011C011C011
        ordered.add(1, comics);
        HomepageConfigurationPayload dynamicPayload = new HomepageConfigurationPayload(3, ordered);
        PublicHomepageSnapshotDTO dynamicSnapshot = PublicHomepageSnapshotMapper.toAdminPreviewSnapshotByVersion(
                null, 0, dynamicPayload, Map.of(), Map.of()
        );

        when(publicHomepageReadContract.getActivePublishedSnapshot()).thenReturn(dynamicSnapshot);
        when(getAdminStateUseCase.buildPreviewSnapshotFromPayload(any(), anyInt(), any())).thenReturn(dynamicSnapshot);

        // 1. Public / renders custom scene, dynamic Hero cue, dynamic rail, and motion attributes (with zero broken CTA link)
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"sceneCustom_C011C011C011\"")))
                .andExpect(content().string(containsString("data-scene-custom=\"true\"")))
                .andExpect(content().string(containsString("Truyện tranh Kiếm Lai")))
                .andExpect(content().string(containsString("data-rail-target=\"sceneCustom_C011C011C011\"")))
                .andExpect(content().string(containsString("href=\"#sceneCustom_C011C011C011\"")))
                .andExpect(content().string(containsString("data-motion-desktop-preset=\"STAGGER_REVEAL\"")))
                .andExpect(content().string(containsString("data-motion-desktop-preset=\"BLUR_REVEAL\"")))
                .andExpect(content().string(containsString("/js/home/home-text-motion.js")))
                .andExpect(content().string(not(containsString("/comics"))));

        // 2. Admin POST /preview with orderedScenes JSON renders exact same custom scene & motion
        String orderedPayloadJson = objectMapper.writeValueAsString(Map.of("orderedScenes", dynamicPayload.orderedScenes()));
        mockMvc.perform(post("/admin/homepage/preview")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("payloadJson", orderedPayloadJson)
                        .param("theme", "light"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"sceneCustom_C011C011C011\"")))
                .andExpect(content().string(containsString("data-motion-desktop-preset=\"BLUR_REVEAL\"")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("CLOSE06 Addendum: Public SSR emits independent Desktop TOP custom scrim and Mobile disabled scrim without extra DB queries")
    void publicHomepageSsrRendersIndependentDesktopAndMobileScrimOverrides() throws Exception {
        UUID imgId = UUID.randomUUID();
        UUID imgVer = UUID.randomUUID();
        HomepageConfigurationPayload base = HomepageDefaultsFactory.defaultPayload();
        java.util.List<HomepageSceneConfig> scenes = new java.util.ArrayList<>();
        for (HomepageSceneConfig s : base.orderedScenes()) {
            HomepageScrimConfig sd = "NOVEL".equals(s.sceneIdKey())
                    ? new HomepageScrimConfig(true, "#1A2233", 55, "TOP", 35, 75, 0)
                    : ("SCREEN".equals(s.sceneIdKey())
                        ? new HomepageScrimConfig(true, "#0C1018", 50, "LEFT", 45, 67, 0) : null);
            HomepageScrimConfig sm = "NOVEL".equals(s.sceneIdKey())
                    ? new HomepageScrimConfig(false, "#0C1018", 0, "BOTTOM", 35, 70, 0)
                    : ("SCREEN".equals(s.sceneIdKey())
                        ? new HomepageScrimConfig(true, "#0C1018", 50, "RIGHT", 45, 100, 0) : null);
            scenes.add(new HomepageSceneConfig(
                    s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                    imgId, imgVer, imgId, imgVer,
                    false, null, null, false, null, null,
                    s.focalDesktopX(), s.focalDesktopY(), s.focalMobileX(), s.focalMobileY(),
                    s.contentDesktopX(), s.contentDesktopY(), s.contentMobileX(), s.contentMobileY(),
                    s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                    s.typographyDesktop(), s.typographyMobile(), s.motionDesktop(), s.motionMobile(),
                    null, null, sd, sm
            ));
        }
        HomepageRevision rev = new HomepageRevision(
                UUID.randomUUID(), 9, HomepageRevisionStatus.PUBLISHED,
                new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, scenes),
                "Scrim release", null, Instant.now(), null, Instant.now(), null
        );
        HomepageMediaAssetInfo info = new HomepageMediaAssetInfo(
                imgId, imgVer, 1, true, "IMAGE", "PUBLIC", "ACTIVE",
                "novel.webp", "image/webp", 44_000L, "https://res.cloudinary.com/demo/image/upload/v1/novel.webp", null, false
        );
        PublicHomepageSnapshotDTO snapshot = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                rev,
                Map.of(HomepageAssetVersionKey.of(imgId, imgVer), info),
                Map.of()
        );
        when(publicHomepageReadContract.getActivePublishedSnapshot()).thenReturn(snapshot);

        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-scrim-desktop=\"custom\"")))
                .andExpect(content().string(containsString("data-scrim-mobile=\"off\"")))
                .andExpect(content().string(containsString("--kl-scrim-desktop:linear-gradient(180deg, rgba(26,34,51,0.550)")))
                .andExpect(content().string(containsString("--kl-scrim-mobile:none;")))
                .andExpect(content().string(containsString("--kl-scrim-desktop:linear-gradient(90deg, rgba(12,16,24,0.500) 0%")))
                .andExpect(content().string(containsString("--kl-scrim-mobile:linear-gradient(270deg, rgba(12,16,24,0.500) 0%")))
                .andExpect(content().string(not(containsString("--kl-scrim-mask-desktop"))))
                .andExpect(content().string(not(containsString("--kl-scrim-mask-mobile"))))
                .andExpect(content().string(containsString("kl-seam--suppressed-desktop")))
                .andExpect(content().string(containsString("kl-seam--suppressed-mobile")));

        // Verify untouched default snapshot does NOT suppress the locked HOME04 Hero->Novel ink seam
        when(publicHomepageReadContract.getActivePublishedSnapshot())
                .thenReturn(PublicHomepageSnapshotMapper.toAdminPreviewSnapshotByVersion(
                        null, 0, HomepageDefaultsFactory.defaultPayload(), Map.of(), Map.of()
                ));
        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("kl-seam--suppressed-desktop"))))
                .andExpect(content().string(not(containsString("kl-seam--suppressed-mobile"))))
                .andExpect(content().string(not(containsString("data-text-backdrop-desktop"))))
                .andExpect(content().string(not(containsString("data-text-backdrop-mobile"))));

        // CLOSE08: Public SSR emits independent Desktop custom text backdrop & Mobile off text backdrop
        java.util.List<HomepageSceneConfig> tbScenes = new java.util.ArrayList<>();
        for (HomepageSceneConfig s : base.orderedScenes()) {
            HomepageTextBackdropConfig tbd = "NOVEL".equals(s.sceneIdKey())
                    ? new HomepageTextBackdropConfig(true, "#F4F1EC", 88, 100, 40) : null;
            HomepageTextBackdropConfig tbm = "NOVEL".equals(s.sceneIdKey())
                    ? new HomepageTextBackdropConfig(false, "#0C1018", 0, 90, 35) : null;
            tbScenes.add(new HomepageSceneConfig(
                    s.sceneIdKey(), false, true, s.adminName(), s.navLabel(), s.ctaDestination(),
                    imgId, imgVer, imgId, imgVer,
                    false, null, null, false, null, null,
                    s.focalDesktopX(), s.focalDesktopY(), s.focalMobileX(), s.focalMobileY(),
                    s.contentDesktopX(), s.contentDesktopY(), s.contentMobileX(), s.contentMobileY(),
                    s.heading(), s.subtitle(), s.tagline(), s.description(), s.ctaLabel(), s.copyrightLine(), s.altText(),
                    s.typographyDesktop(), s.typographyMobile(), s.motionDesktop(), s.motionMobile(),
                    null, null, null, null, tbd, tbm
            ));
        }
        HomepageRevision tbRev = new HomepageRevision(
                UUID.randomUUID(), 10, HomepageRevisionStatus.PUBLISHED,
                new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, tbScenes),
                "Text backdrop release", null, Instant.now(), null, Instant.now(), null
        );
        PublicHomepageSnapshotDTO tbSnapshot = PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                tbRev, Map.of(HomepageAssetVersionKey.of(imgId, imgVer), info), Map.of()
        );
        when(publicHomepageReadContract.getActivePublishedSnapshot()).thenReturn(tbSnapshot);
        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-text-backdrop-desktop=\"custom\"")))
                .andExpect(content().string(containsString("data-text-backdrop-mobile=\"off\"")))
                .andExpect(content().string(containsString("--kl-tb-bg-desktop:linear-gradient(0deg, rgba(244,241,236,0.880), rgba(244,241,236,0.880));")))
                .andExpect(content().string(containsString("--kl-tb-mask-desktop:linear-gradient(90deg, rgba(0,0,0,0) 0%, rgba(0,0,0,0.42) 14.4%, rgba(0,0,0,1) 32.0%, rgba(0,0,0,1) 68.0%, rgba(0,0,0,0.42) 85.6%, rgba(0,0,0,0) 100%), linear-gradient(180deg,")))
                .andExpect(content().string(containsString("--kl-tb-inset-desktop:-72px -86px;")))
                .andExpect(content().string(containsString("--kl-tb-radius-desktop:0px;")))
                .andExpect(content().string(containsString("--kl-tb-bg-mobile:none;")))
                .andExpect(content().string(containsString("--kl-tb-mask-mobile:none;")));
    }

    private static HomepageConfigurationPayload customPayload(
            UUID deskAssetId,
            UUID deskVersionId,
            String heroHeading,
            int posX,
            int posY,
            int headingScale
    ) {
        UUID mobAssetId = deskAssetId != null ? UUID.randomUUID() : null;
        UUID mobVersionId = deskVersionId != null ? UUID.randomUUID() : null;
        Map<HomepageSceneKey, HomepageSceneConfig> scenes = new EnumMap<>(HomepageSceneKey.class);
        for (HomepageSceneKey key : HomepageSceneKey.values()) {
            HomepageSceneConfig d = HomepageDefaultsFactory.defaultScene(key);
            if (key == HomepageSceneKey.HERO) {
                scenes.put(key, new HomepageSceneConfig(
                        key,
                        deskAssetId, deskVersionId,
                        mobAssetId, mobVersionId,
                        false, null, null,
                        false, null, null,
                        42, 33, 55, 28,
                        posX, posY, d.contentMobileX(), d.contentMobileY(),
                        heroHeading, d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                        new HomepageTypographyConfig(
                                HomepageFontFamily.BE_VIETNAM_PRO.name(),
                                headingScale,
                                100,
                                null,
                                HomepageFontWeight.BOLD.name(),
                                "#FAF7F0",
                                HomepageTextAlign.CENTER.name()
                        ),
                        null
                ));
            } else {
                scenes.put(key, new HomepageSceneConfig(
                        key,
                        deskAssetId, deskVersionId,
                        mobAssetId, mobVersionId,
                        false, null, null,
                        false, null, null,
                        d.focalDesktopX(), d.focalDesktopY(), d.focalMobileX(), d.focalMobileY(),
                        d.contentDesktopX(), d.contentDesktopY(), d.contentMobileX(), d.contentMobileY(),
                        d.heading(), d.subtitle(), d.tagline(), d.description(), d.ctaLabel(), d.copyrightLine(), d.altText(),
                        null, null
                ));
            }
        }
        return new HomepageConfigurationPayload(2, scenes);
    }
}
