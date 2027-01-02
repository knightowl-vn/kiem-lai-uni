package com.universe.screen.entry.web;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.screen.application.dto.PublicScreenCharacterListDTO;
import com.universe.screen.application.dto.PublicScreenEntryDTO;
import com.universe.screen.application.dto.PublicScreenSubtitleDTO;
import com.universe.screen.application.dto.PublicScreenWatchDTO;
import com.universe.screen.application.dto.ScreenPublicWikiCharacterSummaryDTO;
import com.universe.screen.application.usecase.GetPublicScreenCatalogUseCase;
import com.universe.screen.application.usecase.GetPublicScreenEntryCharactersUseCase;
import com.universe.screen.application.usecase.GetPublicScreenTitleDetailUseCase;
import com.universe.screen.application.usecase.GetPublicScreenWatchUseCase;
import com.universe.screen.domain.ScreenAiringStatus;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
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
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = PublicScreenController.class)
@Import(SecurityBeanConfig.class)
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-screen-watch-rendering-12345",
        "security.remember-me.secure-cookie=false"
})
@DisplayName("PublicScreenWatchViewRendering SSR Tests (Thymeleaf)")
class PublicScreenWatchViewRenderingTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private GetPublicScreenCatalogUseCase getPublicScreenCatalogUseCase;

    @MockitoBean
    private GetPublicScreenTitleDetailUseCase getPublicScreenTitleDetailUseCase;

    @MockitoBean
    private GetPublicScreenWatchUseCase getPublicScreenWatchUseCase;

    @MockitoBean
    private GetPublicScreenEntryCharactersUseCase getPublicScreenEntryCharactersUseCase;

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
            ServletRequest request = invocation.getArgument(0);
            ServletResponse response = invocation.getArgument(1);
            FilterChain chain = invocation.getArgument(2);
            chain.doFilter(request, response);
            return null;
        }).when(accountStatusFilter).doFilter(any(), any(), any());
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: Renders watch page with native HTML5 video player when content is playable")
    void shouldRenderWatchPageWithPlayableVideoPlayer() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID thumbnailId = UUID.randomUUID();

        PublicScreenEntryDTO prev = new PublicScreenEntryDTO(
                UUID.randomUUID(), "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Khởi đầu", null, 1440L, null, true
        );
        PublicScreenEntryDTO next = new PublicScreenEntryDTO(
                UUID.randomUUID(), "tap-3", ScreenEntryType.EPISODE, 3, "Tập 3: Tiếp diễn", null, 1500L, null, true
        );
        PublicScreenEntryDTO curr = new PublicScreenEntryDTO(
                entryId, "tap-2", ScreenEntryType.EPISODE, 2, "Tập 2: Phong Vân", "Tóm tắt tập 2", 1440L, thumbnailId, true
        );

        UUID posterId = UUID.randomUUID();
        PublicScreenWatchDTO watchDTO = new PublicScreenWatchDTO(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                posterId, null, entryId, "tap-2", ScreenEntryType.EPISODE, 2,
                "Tập 2: Phong Vân", "Tóm tắt tập 2", 1440L, thumbnailId,
                true, "/media/assets/" + videoAssetId + "/content", "video/mp4",
                prev, next, List.of(prev, curr, next),
                10L, 100L, true,
                1300L, 1400L, true
        );

        when(getPublicScreenWatchUseCase.execute("kiem-lai-1", "tap-2")).thenReturn(watchDTO);

        mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-2"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<title>Tập 2 - Kiếm Lai Phần 1 - Kiếm Lai Universe</title>")))
                // Compact now-playing heading above the stage
                .andExpect(content().string(containsString("class=\"screen-watch-now-playing-title\"")))
                .andExpect(content().string(containsString("Kiếm Lai Phần 1 · Tập 2")))
                // Breadcrumb and back links
                .andExpect(content().string(containsString("Quay lại")))
                .andExpect(content().string(containsString("Quay lại tác phẩm: Kiếm Lai Phần 1")))
                .andExpect(content().string(containsString("href=\"/screen/kiem-lai-1\"")))
                .andExpect(content().string(not(containsString("href=\"/screen/kiem-lai-1/entries/tap-2\""))))
                // Redundant below-stage entry header was removed
                .andExpect(content().string(not(containsString("screen-watch-entry-header"))))
                // Canonical HLS player element rendered with poster and ZERO direct MP4 URLs
                .andExpect(content().string(containsString("<video controls")))
                .andExpect(content().string(containsString("poster=\"/media/assets/" + thumbnailId + "/variants/w600\"")))
                .andExpect(content().string(not(containsString("src=\"/media/assets/" + videoAssetId + "/content\""))))
                .andExpect(content().string(not(containsString("data-video-src="))))
                .andExpect(content().string(not(containsString("Video chưa sẵn sàng"))))
                // MS-08G2: Compact runtime player error overlay & ScreenPlayer progressive enhancement
                .andExpect(content().string(containsString("class=\"screen-watch-player-error\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerError\"")))
                .andExpect(content().string(containsString("role=\"alert\"")))
                .andExpect(content().string(containsString("aria-live=\"assertive\"")))
                .andExpect(content().string(containsString("hidden")))
                .andExpect(content().string(containsString("Không thể phát video")))
                .andExpect(content().string(containsString("id=\"screenPlayerErrorMessage\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerRetryBtn\"")))
                .andExpect(content().string(containsString("Thử lại")))
                .andExpect(content().string(containsString("src=\"/js/screen/screen-player.js\"")))
                .andExpect(content().string(containsString("window.ScreenPlayer.init(document)")))
                // MS-08G2-UX01: Modern player controls, resume dialog, and next episode action
                .andExpect(content().string(containsString("id=\"screenPlayerWrap\"")))
                .andExpect(content().string(containsString("data-entry-id=\"" + entryId + "\"")))
                .andExpect(content().string(containsString("data-entry-label=\"Tập 2\"")))
                // MS-08G3-UX02-C2.1 & C3: Outro boundary dataset, Skip Intro & Skip Outro buttons
                .andExpect(content().string(containsString("data-has-intro=\"true\"")))
                .andExpect(content().string(containsString("data-intro-start-seconds=\"10\"")))
                .andExpect(content().string(containsString("data-intro-end-seconds=\"100\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSkipIntroBtn\"")))
                .andExpect(content().string(containsString("Bỏ qua mở đầu")))
                .andExpect(content().string(containsString("data-progress-source-key=")))
                .andExpect(content().string(containsString("id=\"screenPlayerQualitySection\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerAudioSection\"")))
                .andExpect(content().string(containsString("data-has-outro=\"true\"")))
                .andExpect(content().string(containsString("data-outro-start-seconds=\"1300\"")))
                .andExpect(content().string(containsString("data-outro-end-seconds=\"1400\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSkipOutroBtn\"")))
                .andExpect(content().string(containsString("class=\"screen-player-skip-outro-btn\"")))
                .andExpect(content().string(containsString("Bỏ qua phần kết")))
                .andExpect(content().string(containsString("id=\"screenPlayerNextOutroLink\"")))
                .andExpect(content().string(containsString("Tập tiếp theo")))
                // MS-08G2-UX01-P1: Pre-playback poster stage image layer & integrated 10s seek icons
                .andExpect(content().string(containsString("id=\"screenPlayerPoster\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerPosterImg\"")))
                .andExpect(content().string(containsString("data-fallback-src=")))
                .andExpect(content().string(containsString("data-secondary-fallback-src=")))
                .andExpect(content().string(containsString("id=\"screenPlayerControls\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerPlayPauseBtn\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerRewindBtn\"")))
                .andExpect(content().string(containsString("Tua lùi 10 giây")))
                .andExpect(content().string(containsString("id=\"screenPlayerForwardBtn\"")))
                .andExpect(content().string(containsString("Tua tới 10 giây")))
                .andExpect(content().string(containsString("class=\"screen-player-seek-icon\"")))
                .andExpect(content().string(containsString(">10</text>")))
                .andExpect(content().string(not(containsString("<span class=\"screen-player-seek-badge\">-10s</span>"))))
                .andExpect(content().string(not(containsString("<span class=\"screen-player-seek-badge\">+10s</span>"))))
                .andExpect(content().string(containsString("id=\"screenPlayerSeekSlider\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSpeedBtn\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSpeedMenu\"")))
                .andExpect(content().string(containsString("data-speed=\"0.5\"")))
                .andExpect(content().string(containsString("data-speed=\"2\"")))
                // MS-08G2-UX01-M1: Responsive controls, standalone PiP, and extensible Settings menu
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsWrap\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsBtn\"")))
                .andExpect(content().string(containsString("aria-label=\"Cài đặt\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsMenu\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsSpeedBadge\"")))
                .andExpect(content().string(not(containsString("id=\"screenPlayerMiniBtn\""))))
                .andExpect(content().string(containsString("id=\"screenPlayerPipBtn\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerFullscreenBtn\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerResumeModal\"")))
                .andExpect(content().string(containsString("Tiếp tục xem Tập 2?")))
                .andExpect(content().string(containsString("id=\"screenPlayerResumeConfirmBtn\"")))
                .andExpect(content().string(containsString("Xem tiếp")))
                .andExpect(content().string(containsString("id=\"screenPlayerResumeResetBtn\"")))
                .andExpect(content().string(containsString("Xem từ đầu")))
                .andExpect(content().string(containsString("id=\"screenPlayerNextEpBtn\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerNextUpPrompt\"")))
                // SERIES synopsis label
                .andExpect(content().string(containsString("Tóm tắt tập</h2>")))
                // Navigation controls
                .andExpect(content().string(containsString("href=\"/screen/kiem-lai-1/watch/tap-1\"")))
                .andExpect(content().string(containsString("href=\"/screen/kiem-lai-1/watch/tap-3\"")))
                // Unboxed playlist header & count
                .andExpect(content().string(containsString("class=\"screen-watch-playlist-title\"")))
                .andExpect(content().string(containsString("Danh sách tập")))
                .andExpect(content().string(containsString("class=\"screen-watch-playlist-count\"")))
                .andExpect(content().string(containsString("3 tập")))
                // Playlist chips with current episode marked and 3-column episode layout
                .andExpect(content().string(containsString("screen-watch-grid--episodes")))
                .andExpect(content().string(containsString("class=\"screen-episode-chip is-current\"")))
                .andExpect(content().string(containsString("aria-current=\"page\"")))
                // Discussion / Comments section integration
                .andExpect(content().string(containsString("id=\"screenDiscussion\"")))
                .andExpect(content().string(containsString("data-title-id=\"" + titleId + "\"")))
                .andExpect(content().string(containsString("data-entry-id=\"" + entryId + "\"")))
                .andExpect(content().string(containsString("href=\"/css/shared/comments.css\"")))
                .andExpect(content().string(containsString("src=\"/js/screen/screen-comments.js\"")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: Renders watch page with accelerated direct Cloudinary stage image URL while preserving fallbacks")
    void shouldRenderWatchPageWithAcceleratedDirectStageImageUrl() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID thumbnailId = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();
        UUID backdropId = UUID.randomUUID();
        String directCloudinaryUrl = "https://res.cloudinary.com/demo/image/upload/v123456/w_600/thumbnail.jpg";

        PublicScreenWatchDTO watchDTO = new PublicScreenWatchDTO(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                posterId, backdropId, entryId, "tap-2", ScreenEntryType.EPISODE, 2,
                "Tập 2: Phong Vân", "Tóm tắt tập 2", 1440L, thumbnailId,
                true, "/media/assets/" + videoAssetId + "/content", "video/mp4",
                null, null, List.of(),
                10L, 100L, true,
                1300L, 1400L, true,
                directCloudinaryUrl
        );

        when(getPublicScreenWatchUseCase.execute("kiem-lai-1", "tap-2")).thenReturn(watchDTO);

        mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-2"))
                .andExpect(status().isOk())
                // Native HTML5 video poster directly accelerated
                .andExpect(content().string(containsString("poster=\"" + directCloudinaryUrl + "\"")))
                // Stage poster image directly accelerated
                .andExpect(content().string(containsString("id=\"screenPlayerPosterImg\"")))
                .andExpect(content().string(containsString("src=\"" + directCloudinaryUrl + "\"")))
                // Primary canonical fallback is preserved
                .andExpect(content().string(containsString("data-fallback-src=\"/media/assets/" + thumbnailId + "/content\"")))
                // Secondary fallback is preserved
                .andExpect(content().string(containsString("data-secondary-fallback-src=\"/media/assets/" + backdropId + "/content\"")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: Unplayable watch stage renders episode thumbnail image when present")
    void shouldRenderUnavailableStageWithThumbnailImage() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID thumbnailId = UUID.randomUUID();

        PublicScreenWatchDTO watchDTO = new PublicScreenWatchDTO(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, entryId, "tap-1", ScreenEntryType.EPISODE, 1,
                "Tập 1: Xuất Thế", null, null, thumbnailId,
                false, null, null,
                null, null, List.of()
        );

        when(getPublicScreenWatchUseCase.execute("kiem-lai-1", "tap-1")).thenReturn(watchDTO);

        mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-1"))
                .andExpect(status().isOk())
                // Visual stage backdrop image rendered with thumbnail variant URL and content fallback
                .andExpect(content().string(containsString("screen-watch-stage-backdrop-img")))
                .andExpect(content().string(containsString("src=\"/media/assets/" + thumbnailId + "/variants/w600\"")))
                .andExpect(content().string(containsString("data-fallback-src=\"/media/assets/" + thumbnailId + "/content\"")))
                .andExpect(content().string(containsString("onerror=\"if (!this.getAttribute('data-tried-fallback')")))
                // Compact unavailable notice rendered over the stage
                .andExpect(content().string(containsString("Video chưa sẵn sàng")))
                .andExpect(content().string(containsString("Tập phim này hiện chưa có video phát lại")))
                // Native video element and player error overlay NOT rendered
                .andExpect(content().string(not(containsString("<video controls"))))
                .andExpect(content().string(not(containsString("screen-watch-player-error"))))
                .andExpect(content().string(not(containsString("id=\"screenPlayerError\""))))
                .andExpect(content().string(not(containsString("id=\"screenPlayerControls\""))))
                .andExpect(content().string(not(containsString("id=\"screenPlayerResumeModal\""))));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: Unplayable watch stage falls back to title landscape backdrop when episode thumbnail is missing")
    void shouldRenderUnavailableStageWithTitleBackdropWhenThumbnailIsMissing() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();
        UUID backdropId = UUID.randomUUID();

        PublicScreenWatchDTO watchDTO = new PublicScreenWatchDTO(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                posterId, backdropId, entryId, "tap-1", ScreenEntryType.EPISODE, 1,
                "Tập 1: Xuất Thế", null, null, null,
                false, null, null,
                null, null, List.of()
        );

        when(getPublicScreenWatchUseCase.execute("kiem-lai-1", "tap-1")).thenReturn(watchDTO);

        mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-1"))
                .andExpect(status().isOk())
                // MS-08G3-UX02-QA02-P3-IMG01: Visual stage backdrop image rendered with canonical content URL and fallback
                .andExpect(content().string(containsString("screen-watch-stage-backdrop-img")))
                .andExpect(content().string(containsString("src=\"/media/assets/" + backdropId + "/content\"")))
                .andExpect(content().string(containsString("data-fallback-src=\"/media/assets/" + backdropId + "/content\"")))
                .andExpect(content().string(containsString("screen-watch-stage-foreground-img--landscape")))
                // Ensure small portrait poster is NOT rendered over the landscape backdrop
                .andExpect(content().string(not(containsString("/media/assets/" + posterId))))
                .andExpect(content().string(containsString("onerror=\"if (!this.getAttribute('data-tried-fallback')")))
                .andExpect(content().string(containsString("Video chưa sẵn sàng")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: Unplayable watch stage falls back to title poster image when episode thumbnail and backdrop are both missing")
    void shouldRenderUnavailableStageWithTitlePosterWhenThumbnailIsMissing() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();

        PublicScreenWatchDTO watchDTO = new PublicScreenWatchDTO(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                posterId, entryId, "tap-1", ScreenEntryType.EPISODE, 1,
                "Tập 1: Xuất Thế", null, null, null,
                false, null, null,
                null, null, List.of()
        );

        when(getPublicScreenWatchUseCase.execute("kiem-lai-1", "tap-1")).thenReturn(watchDTO);

        mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-1"))
                .andExpect(status().isOk())
                // MS-08G3-UX02-QA02-P3-IMG01: Visual stage backdrop image rendered with canonical poster content URL
                .andExpect(content().string(containsString("screen-watch-stage-backdrop-img")))
                .andExpect(content().string(containsString("src=\"/media/assets/" + posterId + "/content\"")))
                .andExpect(content().string(containsString("data-fallback-src=\"/media/assets/" + posterId + "/content\"")))
                .andExpect(content().string(containsString("screen-watch-stage-foreground-img--portrait")))
                .andExpect(content().string(containsString("onerror=\"if (!this.getAttribute('data-tried-fallback')")))
                .andExpect(content().string(containsString("Video chưa sẵn sàng")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: Playable watch stage renders canonical backdrop content URL for both img and native video poster when thumbnail is missing")
    void shouldRenderPlayableWatchStageWithBackdropContentUrlWhenThumbnailIsMissing() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();
        UUID backdropId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();

        PublicScreenWatchDTO watchDTO = new PublicScreenWatchDTO(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                posterId, backdropId, entryId, "tap-1", ScreenEntryType.EPISODE, 1,
                "Tập 1: Xuất Thế", null, 1440L, null,
                true, "/media/assets/" + videoAssetId + "/content", "video/mp4",
                null, null, List.of()
        );

        when(getPublicScreenWatchUseCase.execute("kiem-lai-1", "tap-1")).thenReturn(watchDTO);

        mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-1"))
                .andExpect(status().isOk())
                // MS-08G3-UX02-QA02-P3-IMG01: Pre-playback poster image points directly to canonical content URL
                .andExpect(content().string(containsString("id=\"screenPlayerPoster\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerPosterImg\"")))
                .andExpect(content().string(containsString("src=\"/media/assets/" + backdropId + "/content\"")))
                .andExpect(content().string(containsString("data-fallback-src=\"/media/assets/" + backdropId + "/content\"")))
                .andExpect(content().string(containsString("data-secondary-fallback-src=\"/media/assets/" + posterId + "/content\"")))
                // Native video poster points to the exact same canonical content URL
                .andExpect(content().string(containsString("poster=\"/media/assets/" + backdropId + "/content\"")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: Renders unavailable card when content is not playable")
    void shouldRenderUnavailableCardWhenNotPlayable() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();

        PublicScreenWatchDTO watchDTO = new PublicScreenWatchDTO(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, entryId, "tap-1", ScreenEntryType.EPISODE, 1,
                "Tập 1: Xuất Thế", null, null, null,
                false, null, null,
                null, null, List.of()
        );

        when(getPublicScreenWatchUseCase.execute("kiem-lai-1", "tap-1")).thenReturn(watchDTO);

        mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-1"))
                .andExpect(status().isOk())
                // Video unavailable card rendered with episode-specific wording
                .andExpect(content().string(containsString("Video chưa sẵn sàng")))
                .andExpect(content().string(containsString("Tập phim này hiện chưa có video phát lại")))
                // Native video element NOT rendered
                .andExpect(content().string(not(containsString("<video controls"))));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: FEATURE watch page renders generic non-episodic terminology and truthful video/webm MIME")
    void shouldRenderFeatureWatchPageWithGenericTerminology() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();

        PublicScreenEntryDTO feat = new PublicScreenEntryDTO(
                entryId, "ban-chieu-chinh", ScreenEntryType.FEATURE, null,
                "Bản Chiếu Rạp", "Tóm tắt phim điện ảnh chiếu rạp.", 7200L, null, true
        );
        PublicScreenEntryDTO tr = new PublicScreenEntryDTO(
                UUID.randomUUID(), "trailer-1", ScreenEntryType.TRAILER, 1,
                "Trailer 1", null, 120L, null, true
        );

        PublicScreenWatchDTO watchDTO = new PublicScreenWatchDTO(
                titleId, "kiem-lai-movie", "Kiếm Lai Điện Ảnh",
                ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D,
                null, entryId, "ban-chieu-chinh", ScreenEntryType.FEATURE, null,
                "Bản Chiếu Rạp", "Tóm tắt phim điện ảnh chiếu rạp.", 7200L, null,
                true, "/media/assets/" + videoAssetId + "/content", "video/mp4",
                null, null, List.of(feat, tr)
        );

        when(getPublicScreenWatchUseCase.execute("kiem-lai-movie", "ban-chieu-chinh")).thenReturn(watchDTO);

        mockMvc.perform(get("/screen/kiem-lai-movie/watch/ban-chieu-chinh"))
                .andExpect(status().isOk())
                // Compact now-playing heading above the stage
                .andExpect(content().string(containsString("class=\"screen-watch-now-playing-title\"")))
                .andExpect(content().string(containsString("Kiếm Lai Điện Ảnh · Bản chiếu chính")))
                // Direct MP4 <source type="video/mp4"> retired in canonical HLS-only player
                .andExpect(content().string(containsString("<video controls")))
                .andExpect(content().string(not(containsString("type=\"video/mp4\""))))
                // Generic non-episodic labels
                .andExpect(content().string(containsString("Bản chiếu chính")))
                .andExpect(content().string(containsString("Tóm tắt</h2>")))
                .andExpect(content().string(not(containsString("Tóm tắt tập</h2>"))))
                // Generic playlist section label & flexible grid
                .andExpect(content().string(containsString("Bản phát hành &amp; Video")))
                .andExpect(content().string(containsString("screen-watch-grid--flexible")))
                // No episode previous/next navigation
                .andExpect(content().string(not(containsString("screen-watch-episode-nav"))))
                .andExpect(content().string(not(containsString("id=\"screenPlayerNextEpBtn\""))))
                .andExpect(content().string(not(containsString("id=\"screenPlayerNextUpPrompt\""))));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: Unplayable FEATURE watch page renders generic non-episodic unavailable message")
    void shouldRenderUnplayableFeatureWithGenericUnavailableMessage() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();

        PublicScreenWatchDTO watchDTO = new PublicScreenWatchDTO(
                titleId, "kiem-lai-movie", "Kiếm Lai Điện Ảnh",
                ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D,
                null, entryId, "ban-chieu-chinh", ScreenEntryType.FEATURE, null,
                "Bản Chiếu Rạp", null, 7200L, null,
                false, null, null,
                null, null, List.of()
        );

        when(getPublicScreenWatchUseCase.execute("kiem-lai-movie", "ban-chieu-chinh")).thenReturn(watchDTO);

        mockMvc.perform(get("/screen/kiem-lai-movie/watch/ban-chieu-chinh"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Video chưa sẵn sàng")))
                .andExpect(content().string(containsString("Nội dung này hiện chưa có video phát lại")))
                .andExpect(content().string(not(containsString("Tập phim này hiện chưa có video phát lại"))));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("VER-04 SSR: Watch page renders multiple published public WebVTT <track> elements with escaping, default attribute, and empty-track safety across entry types")
    void shouldRenderWebVttTrackElementsProperlyAcrossEntryTypes() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID viSubId = UUID.randomUUID();
        UUID enSubId = UUID.randomUUID();

        PublicScreenSubtitleDTO viSub = new PublicScreenSubtitleDTO(
                viSubId, "vi", "Tiếng Việt <Chính thức> & \"HD\"", true, "/media/assets/" + viSubId + "/content"
        );
        PublicScreenSubtitleDTO enSub = new PublicScreenSubtitleDTO(
                enSubId, "en", "English", false, "/media/assets/" + enSubId + "/content"
        );

        PublicScreenEntryDTO ep = new PublicScreenEntryDTO(
                entryId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1", null, 1500L, null, true
        );
        PublicScreenWatchDTO seriesWatch = new PublicScreenWatchDTO(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, entryId, "tap-1", ScreenEntryType.EPISODE, 1,
                "Tập 1", null, 1500L, null,
                true, "/media/assets/" + videoAssetId + "/content", "video/mp4",
                null, null, List.of(ep),
                null, null, false, null, null, false,
                null, List.of(viSub, enSub), "hls:" + videoAssetId + ":v1",
                "/screen/playback/entries/" + entryId + "/master.m3u8"
        );
        when(getPublicScreenWatchUseCase.execute("kiem-lai-1", "tap-1")).thenReturn(seriesWatch);

        mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("kind=\"subtitles\"")))
                .andExpect(content().string(containsString("srclang=\"vi\"")))
                .andExpect(content().string(containsString("label=\"Tiếng Việt &lt;Chính thức&gt; &amp; &quot;HD&quot;\"")))
                .andExpect(content().string(containsString("src=\"/media/assets/" + viSubId + "/content\"")))
                .andExpect(content().string(containsString("default=\"default\"")))
                .andExpect(content().string(containsString("srclang=\"en\"")))
                .andExpect(content().string(containsString("label=\"English\"")))
                .andExpect(content().string(containsString("src=\"/media/assets/" + enSubId + "/content\"")))
                .andExpect(content().string(containsString("/css/screen/screen-subtitle-fonts.css")))
                .andExpect(content().string(containsString("/css/screen/screen-subtitle-layers.css")))
                .andExpect(content().string(containsString("id=\"screenWatchSubtitleLayerStage\"")))
                .andExpect(content().string(containsString("/js/screen/screen-webvtt-formatter-core.js")))
                .andExpect(content().string(containsString("/js/screen/screen-subtitle-layer-renderer.js")))
                .andExpect(content().string(containsString("/js/screen/screen-public-subtitles.js")))
                .andExpect(content().string(not(containsString("<Chính thức>"))));

        // FEATURE with 0 subtitles emits zero <track> tags cleanly and avoids loading subtitle fonts CSS
        PublicScreenWatchDTO featureNoSubs = new PublicScreenWatchDTO(
                titleId, "kiem-lai-movie", "Kiếm Lai Điện Ảnh",
                ScreenStructure.FEATURE, ScreenPresentation.ANIMATION_3D,
                null, null, entryId, "ban-chieu-chinh", ScreenEntryType.FEATURE, null,
                "Bản Chiếu Rạp", null, 7200L, null,
                true, "/media/assets/" + videoAssetId + "/content", "video/mp4",
                null, null, List.of(),
                null, null, false, null, null, false,
                null, List.of(), null, null
        );
        when(getPublicScreenWatchUseCase.execute("kiem-lai-movie", "ban-chieu-chinh")).thenReturn(featureNoSubs);

        mockMvc.perform(get("/screen/kiem-lai-movie/watch/ban-chieu-chinh"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("<track"))))
                .andExpect(content().string(not(containsString("/css/screen/screen-subtitle-fonts.css"))))
                .andExpect(content().string(not(containsString("/css/screen/screen-subtitle-layers.css"))))
                .andExpect(content().string(not(containsString("id=\"screenWatchSubtitleLayerStage\""))))
                .andExpect(content().string(not(containsString("/js/screen/screen-webvtt-formatter-core.js"))))
                .andExpect(content().string(not(containsString("/js/screen/screen-subtitle-layer-renderer.js"))))
                .andExpect(content().string(not(containsString("/js/screen/screen-public-subtitles.js"))));

        // SPECIAL & TRAILER also render their published public subtitle <track> cleanly
        for (ScreenEntryType type : List.of(ScreenEntryType.SPECIAL, ScreenEntryType.TRAILER)) {
            String slug = type == ScreenEntryType.SPECIAL ? "special-1" : "trailer-1";
            PublicScreenWatchDTO typedWatch = new PublicScreenWatchDTO(
                    titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                    ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                    null, null, entryId, slug, type, 1,
                    type.name(), null, 180L, null,
                    true, "/media/assets/" + videoAssetId + "/content", "video/mp4",
                    null, null, List.of(),
                    null, null, false, null, null, false,
                    null, List.of(enSub), null, null
            );
            when(getPublicScreenWatchUseCase.execute("kiem-lai-1", slug)).thenReturn(typedWatch);

            mockMvc.perform(get("/screen/kiem-lai-1/watch/" + slug))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("kind=\"subtitles\"")))
                    .andExpect(content().string(containsString("srclang=\"en\"")))
                    .andExpect(content().string(containsString("id=\"screenPlayerSubtitleStyleSettings\"")))
                    .andExpect(content().string(containsString("id=\"screenPlayerSubtitleStyleResetBtn\"")))
                    .andExpect(content().string(containsString("/js/screen/screen-subtitle-preferences.js")));
        }
    }

    @Test
    @WithAnonymousUser
    @DisplayName("K3 SSR: Watch page renders ordered current-entry characters, canonical Wiki links, portraits with focal point, and entry-type headings across EPISODE, FEATURE, SPECIAL, TRAILER")
    void shouldRenderWatchPageCharactersAcrossAllEntryTypesAndDistinguishUnavailableFromEmpty() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID char1Id = UUID.randomUUID();
        UUID char2Id = UUID.randomUUID();
        UUID coverAssetId = UUID.randomUUID();

        ScreenPublicWikiCharacterSummaryDTO char1 = new ScreenPublicWikiCharacterSummaryDTO(
                char1Id,
                "Trần Bình An <Kiếm Tu>",
                "/wiki/character/tran-binh-an",
                coverAssetId,
                "https://cdn.example.com/tran-binh-an.webp",
                "/media/assets/" + coverAssetId + "/content",
                35,
                25
        );
        ScreenPublicWikiCharacterSummaryDTO char2 = new ScreenPublicWikiCharacterSummaryDTO(
                char2Id,
                "Ninh Diêu",
                "/wiki/character/ninh-dieu",
                null,
                null,
                null,
                50,
                50
        );

        // 1. EPISODE with eligible characters
        PublicScreenWatchDTO epWatch = new PublicScreenWatchDTO(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                null, null, entryId, "tap-1", ScreenEntryType.EPISODE, 1,
                "Tập 1", null, 1440L, null,
                true, "/media/assets/" + videoAssetId + "/content", "video/mp4",
                null, null, List.of()
        );
        when(getPublicScreenWatchUseCase.execute("kiem-lai-1", "tap-1")).thenReturn(epWatch);
        when(getPublicScreenEntryCharactersUseCase.loadForWatchSafely(titleId, entryId))
                .thenReturn(PublicScreenCharacterListDTO.available(List.of(char1, char2)));

        mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"screenWatchCharacters\"")))
                .andExpect(content().string(containsString("Nhân vật trong tập này")))
                .andExpect(content().string(containsString("href=\"/wiki/character/tran-binh-an\"")))
                .andExpect(content().string(containsString("Trần Bình An &lt;Kiếm Tu&gt;")))
                .andExpect(content().string(not(containsString("Trần Bình An <Kiếm Tu>"))))
                .andExpect(content().string(containsString("src=\"https://cdn.example.com/tran-binh-an.webp\"")))
                .andExpect(content().string(containsString("data-fallback-src=\"/media/assets/" + coverAssetId + "/content\"")))
                .andExpect(content().string(containsString("object-position: 35% 25%;")))
                .andExpect(content().string(containsString("href=\"/wiki/character/ninh-dieu\"")))
                .andExpect(content().string(containsString("Ninh Diêu")))
                .andExpect(content().string(containsString("<video controls")));

        // 2. Watch character dependency unavailable: Watch player stays 200 OK & playable; unavailable message shown (not empty)
        when(getPublicScreenEntryCharactersUseCase.loadForWatchSafely(titleId, entryId))
                .thenReturn(PublicScreenCharacterListDTO.unavailableList());

        mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<video controls")))
                .andExpect(content().string(containsString("Thông tin nhân vật hiện tạm thời không khả dụng.")))
                .andExpect(content().string(not(containsString("Chưa có nhân vật nào được liên kết"))));

        // 3. FEATURE, SPECIAL, TRAILER with confirmed empty characters use type-appropriate wording without episode fabrication
        for (ScreenEntryType type : List.of(ScreenEntryType.FEATURE, ScreenEntryType.SPECIAL, ScreenEntryType.TRAILER)) {
            UUID typedEntryId = UUID.randomUUID();
            String slug = type.name().toLowerCase();
            String expectedHeading = switch (type) {
                case FEATURE -> "Nhân vật trong phim này";
                case SPECIAL -> "Nhân vật trong tập đặc biệt này";
                case TRAILER -> "Nhân vật trong trailer này";
                default -> "Nhân vật trong tập này";
            };
            PublicScreenWatchDTO typedWatch = new PublicScreenWatchDTO(
                    titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                    type == ScreenEntryType.FEATURE ? ScreenStructure.FEATURE : ScreenStructure.SERIES,
                    ScreenPresentation.ANIMATION_3D,
                    null, null, typedEntryId, slug, type,
                    type == ScreenEntryType.FEATURE ? null : 1,
                    type.name(), null, 600L, null,
                    true, "/media/assets/" + videoAssetId + "/content", "video/mp4",
                    null, null, List.of()
            );
            when(getPublicScreenWatchUseCase.execute("kiem-lai-1", slug)).thenReturn(typedWatch);
            when(getPublicScreenEntryCharactersUseCase.loadForWatchSafely(titleId, typedEntryId))
                    .thenReturn(PublicScreenCharacterListDTO.empty());

            mockMvc.perform(get("/screen/kiem-lai-1/watch/" + slug))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString(expectedHeading)))
                    .andExpect(content().string(not(containsString("Nhân vật trong tập này"))))
                    .andExpect(content().string(not(containsString("tạm thời không khả dụng"))));
        }
    }

    @Test
    @WithAnonymousUser
    @DisplayName("UIUX-STAGE04.4-OWNER-UAT-CORRECTIVE01 SSR: Renders complete Watch movie overview, mobile peer disclosures, and 5-row hierarchical Player Settings Hub")
    void shouldRenderCompleteWatchMovieInfoMobileDisclosuresAndHierarchicalPlayerSettings() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID posterId = UUID.randomUUID();
        UUID viSubId = UUID.randomUUID();

        PublicScreenSubtitleDTO viSub = new PublicScreenSubtitleDTO(
                viSubId, "vi", "Tiếng Việt", true, "/media/assets/" + viSubId + "/content"
        );
        PublicScreenEntryDTO ep1 = new PublicScreenEntryDTO(
                entryId, "tap-1", ScreenEntryType.EPISODE, 1, "Tập 1: Khởi Hành", "Tóm tắt tập 1 riêng biệt.", 1500L, null, true
        );
        PublicScreenWatchDTO watchDTO = new PublicScreenWatchDTO(
                titleId, "kiem-lai-1", "Kiếm Lai Phần 1",
                ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D,
                posterId, null, entryId, "tap-1", ScreenEntryType.EPISODE, 1,
                "Tập 1: Khởi Hành", "Tóm tắt tập 1 riêng biệt.", 1500L, null,
                true, "/media/assets/" + videoAssetId + "/content", "video/mp4",
                null, null, List.of(ep1),
                null, null, false, null, null, false,
                null, List.of(viSub), "hls:" + videoAssetId + ":v1",
                "/screen/playback/entries/" + entryId + "/master.m3u8",
                "Đại thiên thế giới, không gì không có. Trần Bình An bước ra từ Ly Châu Động Thiên.",
                2024,
                ScreenAiringStatus.ONGOING
        );
        when(getPublicScreenWatchUseCase.execute("kiem-lai-1", "tap-1")).thenReturn(watchDTO);
        when(getPublicScreenEntryCharactersUseCase.loadForWatchSafely(titleId, entryId))
                .thenReturn(PublicScreenCharacterListDTO.available(List.of(
                        new ScreenPublicWikiCharacterSummaryDTO(
                                UUID.randomUUID(), "Trần Bình An", "/wiki/character/tran-binh-an",
                                null, null, null, 50, 50
                        )
                )));

        String html = mockMvc.perform(get("/screen/kiem-lai-1/watch/tap-1"))
                .andExpect(status().isOk())
                // Complete Watch movie overview metadata distinct from episode synopsis
                .andExpect(content().string(containsString("id=\"screenWatchTitleOverview\"")))
                .andExpect(content().string(containsString("href=\"/screen/kiem-lai-1\"")))
                .andExpect(content().string(containsString("Đang chiếu")))
                .andExpect(content().string(containsString("Phim bộ")))
                .andExpect(content().string(containsString("Hoạt hình 3D")))
                .andExpect(content().string(containsString(">2024<")))
                .andExpect(content().string(containsString("Đại thiên thế giới, không gì không có. Trần Bình An bước ra từ Ly Châu Động Thiên.")))
                .andExpect(content().string(containsString("Tóm tắt tập 1 riêng biệt.")))
                // Mobile lightweight peer underline disclosures (collapsed default, zero franchise selector)
                .andExpect(content().string(containsString("data-mobile-watch-panel=\"none\"")))
                .andExpect(content().string(containsString("id=\"screenWatchMobileDisclosures\"")))
                .andExpect(content().string(containsString("id=\"screenWatchMobileInfoTab\"")))
                .andExpect(content().string(containsString("Thông tin phim")))
                .andExpect(content().string(containsString("id=\"screenWatchMobileCharactersTab\"")))
                .andExpect(content().string(containsString("Nhân vật")))
                // Hierarchical two-level Player Settings Hub & submenus
                .andExpect(content().string(containsString("data-active-view=\"hub\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsHub\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsCloseBtn\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsRowQuality\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsRowAudio\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsRowSubtitles\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsRowSpeed\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSettingsRowSubtitleStyle\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerSpeedSubmenu\"")))
                .andExpect(content().string(containsString("id=\"screenPlayerQualitySingleNote\"")))
                .andReturn()
                .getResponse()
                .getContentAsString();

        // Exact 5-row hub order: Chất lượng -> Âm thanh -> Phụ đề -> Tốc độ phát -> Kiểu phụ đề
        int qPos = html.indexOf("id=\"screenPlayerSettingsRowQuality\"");
        int aPos = html.indexOf("id=\"screenPlayerSettingsRowAudio\"");
        int sPos = html.indexOf("id=\"screenPlayerSettingsRowSubtitles\"");
        int spPos = html.indexOf("id=\"screenPlayerSettingsRowSpeed\"");
        int stPos = html.indexOf("id=\"screenPlayerSettingsRowSubtitleStyle\"");
        org.assertj.core.api.Assertions.assertThat(qPos).isGreaterThan(0);
        org.assertj.core.api.Assertions.assertThat(aPos).isGreaterThan(qPos);
        org.assertj.core.api.Assertions.assertThat(sPos).isGreaterThan(aPos);
        org.assertj.core.api.Assertions.assertThat(spPos).isGreaterThan(sPos);
        org.assertj.core.api.Assertions.assertThat(stPos).isGreaterThan(spPos);
    }
}
