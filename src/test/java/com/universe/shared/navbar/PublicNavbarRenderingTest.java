package com.universe.shared.navbar;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.entry.web.IdentityPageController;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.novel.application.reader.GetReaderNovelLandingUseCase;
import com.universe.novel.contracts.dto.reader.ReaderNovelLandingDTO;
import com.universe.novel.contracts.dto.reader.ReaderNovelOverviewDTO;
import com.universe.novel.entry.reader.ReaderNovelPageController;
import com.universe.wiki.application.article.query.published.GetPublishedWikiArticleUseCase;
import com.universe.wiki.application.article.query.published.ListPublishedWikiArticlesQuery;
import com.universe.wiki.application.article.query.published.ListPublishedWikiArticlesUseCase;
import com.universe.wiki.application.article.render.WikiMarkdownRenderer;
import com.universe.wiki.contracts.dto.PublishedWikiArticlePageDTO;
import com.universe.wiki.entry.web.PublicWikiController;
import com.universe.wiki.contracts.path.ArticleTypePathMapper;
import com.universe.wiki.application.saved.IsWikiArticleSavedUseCase;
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
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.universe.identity.contracts.currentuser.CurrentUserView;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        IdentityPageController.class,
        PublicWikiController.class,
        ReaderNovelPageController.class
})
@Import({
        SecurityBeanConfig.class,
        AuthenticatedEmailResolver.class
})
@TestPropertySource(properties = {
        "security.remember-me.key=test-remember-me-key-for-navbar-unit-test-12345",
        "security.remember-me.secure-cookie=false"
})
class PublicNavbarRenderingTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private UserDetailsService userDetailsService;

    @MockitoBean
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;

    @MockitoBean
    private CustomAuthenticationFailureHandler customAuthenticationFailureHandler;

    @MockitoBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockitoBean
    private AccountStatusFilter accountStatusFilter;

    @MockitoBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockitoBean
    private ListPublishedWikiArticlesUseCase listPublishedArticlesUseCase;

    @MockitoBean
    private GetPublishedWikiArticleUseCase getPublishedArticleUseCase;

    @MockitoBean
    private ArticleTypePathMapper articleTypePathMapper;

    @MockitoBean
    private WikiMarkdownRenderer wikiMarkdownRenderer;

    @MockitoBean
    private IsWikiArticleSavedUseCase isWikiArticleSavedUseCase;

    @MockitoBean
    private GetReaderNovelLandingUseCase getReaderNovelLandingUseCase;

    @MockitoBean
    private com.universe.novel.application.reader.GetContinueReadingUseCase getContinueReadingUseCase;

    @MockitoBean
    private com.universe.identity.contracts.interfaces.UserIdentityContract userIdentityContract;

    @MockitoBean
    private com.universe.wiki.application.appreciation.GetWikiAppreciationDetailStateUseCase getWikiAppreciationDetailStateUseCase;

    @MockitoBean
    private com.universe.wiki.application.appreciation.GetWikiAppreciationSummariesUseCase getWikiAppreciationSummariesUseCase;

    @MockitoBean
    private com.universe.wiki.application.article.query.contributor.GetWikiArticlePublicContributorsUseCase getWikiArticlePublicContributorsUseCase;

    @MockitoBean
    private com.universe.wiki.application.ports.WikiPublicCoverImageDeliveryPort wikiPublicCoverImageDeliveryPort;

    @MockitoBean
    private com.universe.wiki.application.article.query.published.GetPublicWikiCatalogOverviewUseCase getPublicWikiCatalogOverviewUseCase;

    @MockitoBean
    private com.universe.wiki.application.article.query.published.GetPublicWikiArticleDetailUseCase getPublicWikiArticleDetailUseCase;

    @MockitoBean
    private PublicHomepageReadContract publicHomepageReadContract;

    @BeforeEach
    void setUp() throws Exception {
        when(publicHomepageReadContract.getActivePublishedSnapshot())
                .thenReturn(PublicHomepageSnapshotMapper.builtInDefaultsSnapshot());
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
    @DisplayName("Trang chủ /home render navbar với Home active, liên kết Novel, Wiki")
    void homePageRendersNavbarWithNovelAndWikiLinks() throws Exception {
        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/home\"")))
                .andExpect(content().string(containsString("navbar-home-link")))
                .andExpect(content().string(containsString("active")))
                .andExpect(content().string(containsString("aria-current=\"page\"")))
                .andExpect(content().string(containsString("href=\"/novel\"")))
                .andExpect(content().string(containsString("href=\"/wiki\"")))
                .andExpect(content().string(containsString("href=\"/community\"")))
                .andExpect(content().string(containsString("navbar-novel-link")))
                .andExpect(content().string(containsString("navbar-wiki-link")))
                .andExpect(content().string(containsString("navbar-community-link")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Trang Wiki /wiki render navbar với Wiki active")
    void wikiPageRendersNavbarWithActiveWikiLink() throws Exception {
        when(getPublicWikiCatalogOverviewUseCase.execute(any(com.universe.wiki.application.article.query.published.GetPublicWikiCatalogOverviewQuery.class)))
                .thenReturn(new com.universe.wiki.application.article.query.published.PublicWikiCatalogOverviewResult(
                        new PublishedWikiArticlePageDTO(
                                List.of(),
                                0,
                                20,
                                0L,
                                0,
                                true,
                                true
                        ),
                        Map.of(),
                        Map.of(),
                        com.universe.wiki.application.article.query.published.PublicWikiCatalogOverviewTimings.empty()
                ));

        mockMvc.perform(get("/wiki"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/novel\"")))
                .andExpect(content().string(containsString("href=\"/wiki\"")))
                .andExpect(content().string(containsString("navbar-wiki-link")))
                .andExpect(content().string(containsString("active")))
                .andExpect(content().string(containsString("aria-current=\"page\"")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Trang Novel /novel render navbar với Novel active")
    void novelLandingPageRendersNavbarWithActiveNovelLink() throws Exception {
        when(getReaderNovelLandingUseCase.execute())
                .thenReturn(new ReaderNovelLandingDTO(
                        new ReaderNovelOverviewDTO(
                                "Kiếm Lai",
                                "kiem-lai",
                                "Phong Hỏa Hí Chư Hầu",
                                "Giới thiệu truyện Kiếm Lai",
                                null,
                                "ONGOING"
                        ),
                        List.of()
                ));

        mockMvc.perform(get("/novel"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/novel\"")))
                .andExpect(content().string(containsString("href=\"/wiki\"")))
                .andExpect(content().string(containsString("navbar-novel-link")))
                .andExpect(content().string(containsString("active")))
                .andExpect(content().string(containsString("aria-current=\"page\"")))
                .andExpect(content().string(containsString("class=\"novel-reader\"")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Navbar anonymous menu renders single deduplicated login auth link with js-navbar-auth-link and includes navbar-auth.js")
    void navbarRendersAuthLinksAndScript() throws Exception {
        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("js-navbar-auth-link")))
                .andExpect(content().string(containsString("data-auth-type=\"login\"")))
                .andExpect(content().string(not(containsString("data-auth-type=\"register\""))))
                .andExpect(content().string(containsString("navbar-auth.js")));
    }

    @Test
    @WithMockUser(username = "reader@universe.local", roles = "USER")
    @DisplayName("Navbar renders authenticated personal navigation dropdown with context entry points")
    void navbarRendersAuthenticatedPersonalNavigationDropdown() throws Exception {
        when(currentUserQueryPort.findByEmail("reader@universe.local"))
                .thenReturn(Optional.of(new CurrentUserView(
                        UUID.randomUUID().toString(),
                        "reader@universe.local",
                        "Reader User",
                        "https://example.com/avatar.jpg",
                        "reader_one",
                        "Reader Bio",
                        "ACTIVE",
                        "USER",
                        null,
                        null,
                        false
                )));

        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/profile\"")))
                .andExpect(content().string(containsString("Xem hồ sơ")))
                .andExpect(content().string(containsString("href=\"/community/@reader_one\"")))
                .andExpect(content().string(containsString("Trang cá nhân công khai")))
                .andExpect(content().string(containsString("@reader_one")))
                .andExpect(content().string(containsString("href=\"/novel/history\"")))
                .andExpect(content().string(containsString("Novel của tôi")))
                .andExpect(content().string(containsString("href=\"/wiki/saved\"")))
                .andExpect(content().string(containsString("Wiki của tôi")))
                .andExpect(content().string(containsString("href=\"/comments/my\"")))
                .andExpect(content().string(containsString("Bình luận của tôi")))
                .andExpect(content().string(containsString("themeToggleCheckbox")))
                .andExpect(content().string(containsString("action=\"/logout\"")))
                .andExpect(content().string(not(containsString("href=\"/novel/bookmarks\""))))
                .andExpect(content().string(not(containsString("Bài viết Wiki đã lưu"))));
    }

    @Test
    @WithMockUser(username = "reader@universe.local", roles = "USER")
    @DisplayName("Navbar renders notification bell button, panel, and script for authenticated user")
    void navbarRendersNotificationBellForAuthenticatedUser() throws Exception {
        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"navbarNotifications\"")))
                .andExpect(content().string(containsString("id=\"navbarBellButton\"")))
                .andExpect(content().string(containsString("id=\"navbarNotificationsPanel\"")))
                .andExpect(content().string(containsString("navbar-notifications.js")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Navbar omits notification bell button and panel for anonymous user while exposing guest theme toggle and mobile drawer")
    void navbarOmitsNotificationBellForAnonymousUser() throws Exception {
        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"navbarThemeToggle\"")))
                .andExpect(content().string(containsString("data-theme-toggle")))
                .andExpect(content().string(containsString("id=\"klMobileNavToggle\"")))
                .andExpect(content().string(containsString("id=\"klMobileNavDrawer\"")))
                .andExpect(content().string(containsString("navbar-shell.js")))
                .andExpect(content().string(not(containsString("id=\"navbarNotifications\""))))
                .andExpect(content().string(not(containsString("id=\"navbarBellButton\""))))
                .andExpect(content().string(not(containsString("id=\"navbarNotificationsPanel\""))))
                .andExpect(content().string(not(containsString("href=\"/admin/dashboard\""))));
    }

    @Test
    @WithMockUser(username = "reader@universe.local", roles = "USER")
    @DisplayName("Navbar hides Admin dashboard link from standard USER role")
    void navbarHidesAdminLinkForStandardUser() throws Exception {
        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("href=\"/admin/dashboard\""))))
                .andExpect(content().string(not(containsString("Quản trị hệ thống"))));
    }

    @Test
    @WithMockUser(username = "admin@universe.local", roles = "ADMIN")
    @DisplayName("Navbar exposes server-rendered Admin dashboard link for authorized ADMIN role")
    void navbarExposesAdminLinkForAuthorizedAdmin() throws Exception {
        mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/admin/dashboard\"")))
                .andExpect(content().string(containsString("Quản trị hệ thống")));
    }
}
