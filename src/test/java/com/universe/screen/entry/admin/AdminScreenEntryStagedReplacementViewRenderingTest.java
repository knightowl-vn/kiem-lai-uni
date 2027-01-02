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
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.media.contracts.interfaces.MediaHlsLocalFirstContract;
import com.universe.screen.application.dto.ScreenEntryDTO;
import com.universe.screen.application.dto.ScreenTitleDTO;
import com.universe.screen.application.usecase.GetScreenEntryDetailUseCase;
import com.universe.screen.application.usecase.GetScreenEntryListUseCase;
import com.universe.screen.application.usecase.GetScreenTitleDetailUseCase;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenPublicationStatus;
import com.universe.screen.domain.ScreenStructure;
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

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(AdminScreenEntryPageController.class)
@Import({SecurityBeanConfig.class, AdminScreenEntryStagedReplacementViewRenderingTest.TestSecurityConfig.class})
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-1234567890123456",
        "security.remember-me.secure-cookie=false",
        "media.hls.local-first.staged-replacement.enabled=true"
})
class AdminScreenEntryStagedReplacementViewRenderingTest {

    private static final String ADMIN_EMAIL = "admin@universe.local";
    private static final UUID TITLE_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID ENTRY_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID VIDEO_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");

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

    @MockitoBean
    private SpringDataUserJpaRepository springDataUserJpaRepository;

    @MockitoBean
    private UserIdentityContract userIdentityContract;

    @MockitoBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockitoBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @MockitoBean
    private UserDetailsService userDetailsService;

    @MockitoBean
    private GetScreenTitleDetailUseCase getScreenTitleDetailUseCase;

    @MockitoBean
    private GetScreenEntryListUseCase getScreenEntryListUseCase;

    @MockitoBean
    private GetScreenEntryDetailUseCase getScreenEntryDetailUseCase;

    @MockitoBean
    private MediaContract mediaContract;

    @MockitoBean
    private MediaHlsLocalFirstContract mediaHlsLocalFirstContract;

    private ScreenTitleDTO publishedTitle;
    private ScreenTitleDTO draftTitle;
    private ScreenEntryDTO publishedEntryWithVideo;

    @BeforeEach
    void setUp() {
        UserJpaEntity adminEntity = new UserJpaEntity();
        adminEntity.setId(UUID.randomUUID().toString());
        adminEntity.setEmail(ADMIN_EMAIL);
        adminEntity.setDisplayName("Admin User");
        adminEntity.setPublicHandle("admin_user");
        adminEntity.setStatus("ACTIVE");
        adminEntity.setRole(UserRole.ADMIN);

        when(springDataUserJpaRepository.findByEmail(ADMIN_EMAIL)).thenReturn(Optional.of(adminEntity));
        when(mediaHlsLocalFirstContract.isLocalFirstEnabled()).thenReturn(true);

        Instant now = Instant.parse("2026-12-08T12:00:00Z");
        publishedTitle = new ScreenTitleDTO(
                TITLE_ID, "kiem-lai", "Kiếm Lai", null, "Synopsis",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.PUBLISHED, now, now, now
        );
        draftTitle = new ScreenTitleDTO(
                TITLE_ID, "kiem-lai", "Kiếm Lai", null, "Synopsis",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, ScreenPublicationStatus.DRAFT, null, now, now
        );
        publishedEntryWithVideo = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Xuất Thế",
                "Tóm tắt tập 1", VIDEO_ID, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                now, now, now
        );
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("CP04-C1 Rendering: PUBLISHED entry with video and feature enabled renders staged replacement UI cleanly separated from active video")
    void shouldRenderStagedReplacementSectionWhenEligible() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(publishedTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(publishedEntryWithVideo);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"activeVideoEyebrow\"")))
                .andExpect(content().string(containsString("Video đang phát")))
                .andExpect(content().string(containsString("id=\"openStagedReplacementBtn\"")))
                .andExpect(content().string(containsString("Thay video")))
                .andExpect(content().string(containsString("id=\"stagedReplacementSection\"")))
                .andExpect(content().string(containsString("Bản video thay thế")))
                .andExpect(content().string(containsString("id=\"stagedReplacementDrawer\"")))
                .andExpect(content().string(containsString("id=\"stagedReplStatusCard\"")))
                .andExpect(content().string(containsString("id=\"stagedReplCutoverDialog\"")))
                .andExpect(content().string(containsString("Xác nhận chuyển sang video mới?")))
                .andExpect(content().string(containsString("id=\"stagedReplUpdateDurationCheckbox\"")))
                .andExpect(content().string(containsString("<details id=\"stagedReplTechnicalDetails\"")))
                .andExpect(content().string(containsString("/js/screen/screen-admin-staged-replacement.js")))
                .andExpect(content().string(not(containsString("id=\"simplePublishedReplacementNotice\""))))
                .andExpect(content().string(not(containsString("id=\"openSimpleVideoPickerBtn\""))));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("CP04-C1 Rendering: DRAFT entry does not expose staged replacement controls even when feature is enabled")
    void shouldNotRenderStagedReplacementControlsForDraftEntry() throws Exception {
        Instant now = Instant.parse("2026-12-08T12:00:00Z");
        ScreenEntryDTO draftEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, VIDEO_ID, null, 1200L, ScreenPublicationStatus.DRAFT,
                null, now, now
        );
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(publishedTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(draftEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"openSimpleVideoPickerBtn\"")))
                .andExpect(content().string(containsString("id=\"simpleVideoIngestForm\"")))
                .andExpect(content().string(not(containsString("id=\"stagedReplacementSection\""))))
                .andExpect(content().string(not(containsString("id=\"openStagedReplacementBtn\""))));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("CP04-C1 Rendering: ARCHIVED entry remains read-only and does not expose staged replacement controls")
    void shouldNotRenderStagedReplacementControlsForArchivedEntry() throws Exception {
        Instant now = Instant.parse("2026-12-08T12:00:00Z");
        ScreenEntryDTO archivedEntry = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, VIDEO_ID, null, 1200L, ScreenPublicationStatus.ARCHIVED,
                now, now, now
        );
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(publishedTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(archivedEntry);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"simpleArchivedReadOnlyNotice\"")))
                .andExpect(content().string(not(containsString("id=\"stagedReplacementSection\""))))
                .andExpect(content().string(not(containsString("id=\"openStagedReplacementBtn\""))));
    }

    @Test
    @WithMockUser(username = ADMIN_EMAIL, roles = {"ADMIN"})
    @DisplayName("CP04-C1 Rendering: PUBLISHED entry under DRAFT title or without video does not expose staged replacement controls")
    void shouldNotRenderStagedReplacementWhenTitleNotPublishedOrVideoMissing() throws Exception {
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(draftTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(publishedEntryWithVideo);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("id=\"stagedReplacementSection\""))))
                .andExpect(content().string(not(containsString("id=\"openStagedReplacementBtn\""))));

        Instant now = Instant.parse("2026-12-08T12:00:00Z");
        ScreenEntryDTO publishedNoVideo = new ScreenEntryDTO(
                ENTRY_ID, TITLE_ID, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1",
                null, null, null, 1200L, ScreenPublicationStatus.PUBLISHED,
                now, now, now
        );
        when(getScreenTitleDetailUseCase.execute(TITLE_ID)).thenReturn(publishedTitle);
        when(getScreenEntryDetailUseCase.execute(TITLE_ID, ENTRY_ID)).thenReturn(publishedNoVideo);

        mockMvc.perform(get("/admin/screen/titles/{titleId}/entries/{entryId}", TITLE_ID, ENTRY_ID))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("id=\"stagedReplacementSection\""))))
                .andExpect(content().string(not(containsString("id=\"openStagedReplacementBtn\""))));
    }
}
