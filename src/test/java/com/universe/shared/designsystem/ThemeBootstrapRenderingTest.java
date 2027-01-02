package com.universe.shared.designsystem;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import com.universe.identity.application.password.ForgotPasswordService;
import com.universe.identity.application.password.ResetPasswordService;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.contracts.interfaces.UserIdentityContract;
import com.universe.identity.entry.web.ForgotPasswordPageController;
import com.universe.identity.entry.web.IdentityPageController;
import com.universe.identity.entry.web.ResetPasswordPageController;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.identity.infrastructure.security.TrustedClientIpResolver;
import com.universe.novel.application.reader.GetContinueReadingUseCase;
import com.universe.novel.application.reader.GetReaderNovelLandingUseCase;
import com.universe.novel.contracts.dto.reader.ReaderNovelLandingDTO;
import com.universe.novel.contracts.dto.reader.ReaderNovelOverviewDTO;
import com.universe.novel.entry.reader.ReaderNovelPageController;
import com.universe.shared.security.AuthenticatedEmailResolver;
import com.universe.wiki.application.appreciation.GetWikiAppreciationDetailStateUseCase;
import com.universe.wiki.application.appreciation.GetWikiAppreciationSummariesUseCase;
import com.universe.wiki.application.article.query.contributor.GetWikiArticlePublicContributorsUseCase;
import com.universe.wiki.application.article.query.published.GetPublicWikiArticleDetailUseCase;
import com.universe.wiki.application.article.query.published.GetPublicWikiCatalogOverviewQuery;
import com.universe.wiki.application.article.query.published.GetPublicWikiCatalogOverviewUseCase;
import com.universe.wiki.application.article.query.published.GetPublishedWikiArticleUseCase;
import com.universe.wiki.application.article.query.published.ListPublishedWikiArticlesUseCase;
import com.universe.wiki.application.article.query.published.PublicWikiCatalogOverviewResult;
import com.universe.wiki.application.article.query.published.PublicWikiCatalogOverviewTimings;
import com.universe.wiki.application.article.render.WikiMarkdownRenderer;
import com.universe.wiki.application.ports.WikiPublicCoverImageDeliveryPort;
import com.universe.wiki.application.saved.IsWikiArticleSavedUseCase;
import com.universe.wiki.contracts.dto.PublishedWikiArticlePageDTO;
import com.universe.wiki.contracts.path.ArticleTypePathMapper;
import com.universe.wiki.entry.web.PublicWikiController;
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
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        IdentityPageController.class,
        ForgotPasswordPageController.class,
        ResetPasswordPageController.class,
        PublicWikiController.class,
        ReaderNovelPageController.class
})
@Import({
        SecurityBeanConfig.class,
        AuthenticatedEmailResolver.class,
        TrustedClientIpResolver.class
})
@TestPropertySource(properties = {
        "security.remember-me.key=test-remember-me-key-for-theme-bootstrap-12345",
        "security.remember-me.secure-cookie=false"
})
class ThemeBootstrapRenderingTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private UserDetailsService userDetailsService;

    @MockitoBean
    private ForgotPasswordService forgotPasswordService;

    @MockitoBean
    private ResetPasswordService resetPasswordService;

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
    private GetContinueReadingUseCase getContinueReadingUseCase;

    @MockitoBean
    private UserIdentityContract userIdentityContract;

    @MockitoBean
    private GetWikiAppreciationDetailStateUseCase getWikiAppreciationDetailStateUseCase;

    @MockitoBean
    private GetWikiAppreciationSummariesUseCase getWikiAppreciationSummariesUseCase;

    @MockitoBean
    private GetWikiArticlePublicContributorsUseCase getWikiArticlePublicContributorsUseCase;

    @MockitoBean
    private WikiPublicCoverImageDeliveryPort wikiPublicCoverImageDeliveryPort;

    @MockitoBean
    private GetPublicWikiCatalogOverviewUseCase getPublicWikiCatalogOverviewUseCase;

    @MockitoBean
    private GetPublicWikiArticleDetailUseCase getPublicWikiArticleDetailUseCase;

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
    @DisplayName("Rendered / root HTML places pre-paint theme bootstrap once in <head> before navbar/home stylesheets and renders 6 semantic scenes")
    void renderedRootPlacesBootstrapBeforeStylesheets() throws Exception {
        MvcResult result = mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andReturn();

        String html = result.getResponse().getContentAsString();
        assertRenderedThemeAwareDocument(html, "/", false);

        assertThat(html)
                .contains("id=\"sceneHero\"")
                .contains("id=\"sceneNovel\"")
                .contains("id=\"sceneScreen\"")
                .contains("id=\"sceneWiki\"")
                .contains("id=\"sceneCommunity\"")
                .contains("id=\"sceneFooter\"")
                .contains("class=\"kl-skip-link\" href=\"#mainContent\"")
                .contains("id=\"mainContent\" tabindex=\"-1\"");
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Rendered /home HTML places pre-paint theme bootstrap once in <head> before navbar/home stylesheets and renders 6 semantic scenes")
    void renderedHomePlacesBootstrapBeforeStylesheets() throws Exception {
        MvcResult result = mockMvc.perform(get("/home"))
                .andExpect(status().isOk())
                .andReturn();

        String html = result.getResponse().getContentAsString();
        assertRenderedThemeAwareDocument(html, "/home", false);

        assertThat(html)
                .contains("id=\"sceneHero\"")
                .contains("id=\"sceneNovel\"")
                .contains("id=\"sceneScreen\"")
                .contains("id=\"sceneWiki\"")
                .contains("id=\"sceneCommunity\"")
                .contains("id=\"sceneFooter\"")
                .contains("href=\"/wiki?type=character\"")
                .contains("href=\"/wiki?type=realm\"")
                .contains("href=\"/wiki?type=faction\"")
                .contains("href=\"/wiki?type=location\"")
                .contains("href=\"/wiki?type=timeline-event\"")
                .doesNotContain("bootstrap@5.3.2")
                .doesNotContain("/css/theme.css")
                .doesNotContain("/credits")
                .doesNotContain("/guidelines");
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Rendered /wiki HTML places pre-paint theme bootstrap once in <head> before stylesheets and keeps fonts inactive")
    void renderedWikiPlacesBootstrapBeforeStylesheets() throws Exception {
        when(getPublicWikiCatalogOverviewUseCase.execute(any(GetPublicWikiCatalogOverviewQuery.class)))
                .thenReturn(new PublicWikiCatalogOverviewResult(
                        new PublishedWikiArticlePageDTO(List.of(), 0, 20, 0L, 0, true, true),
                        Map.of(),
                        Map.of(),
                        PublicWikiCatalogOverviewTimings.empty()
                ));

        MvcResult result = mockMvc.perform(get("/wiki"))
                .andExpect(status().isOk())
                .andReturn();

        assertRenderedThemeAwareDocument(result.getResponse().getContentAsString(), "/wiki", true);
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Rendered /novel HTML places pre-paint theme bootstrap once in <head> before stylesheets and keeps fonts inactive")
    void renderedNovelPlacesBootstrapBeforeStylesheets() throws Exception {
        when(getReaderNovelLandingUseCase.execute())
                .thenReturn(new ReaderNovelLandingDTO(
                        new ReaderNovelOverviewDTO("Kiếm Lai", "kiem-lai", "Phong Hỏa Hí Chư Hầu", "Giới thiệu", null, "ONGOING"),
                        List.of()
                ));

        MvcResult result = mockMvc.perform(get("/novel"))
                .andExpect(status().isOk())
                .andReturn();

        assertRenderedThemeAwareDocument(result.getResponse().getContentAsString(), "/novel", true);
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Rendered /login, /register, /forgot-password, and /reset-password HTML place pre-paint theme bootstrap once in <head> before auth.css with zero CDN links")
    void renderedAuthRoutesPlaceBootstrapBeforeAuthStylesheet() throws Exception {
        when(resetPasswordService.isTokenValid("theme-test-valid")).thenReturn(true);
        when(resetPasswordService.isTokenValid("theme-test-invalid")).thenReturn(false);

        for (String route : List.of(
                "/login",
                "/register",
                "/forgot-password",
                "/reset-password",
                "/reset-password?token=theme-test-invalid",
                "/reset-password?token=theme-test-valid"
        )) {
            MvcResult result = mockMvc.perform(get(route))
                    .andExpect(status().isOk())
                    .andReturn();

            String html = result.getResponse().getContentAsString();
            String lower = html.toLowerCase();
            int headStart = lower.indexOf("<head");
            int headEnd = lower.indexOf("</head>");
            assertThat(headStart).as("%s must render <head>", route).isGreaterThan(-1);
            assertThat(headEnd).as("%s must render </head>", route).isGreaterThan(headStart);

            String head = html.substring(headStart, headEnd);
            int firstBootstrap = head.indexOf("kiemlai-theme");
            int lastBootstrap = head.lastIndexOf("kiemlai-theme");
            int fontsCssIdx = head.indexOf("/css/kl-ds-fonts.css");
            int tokensCssIdx = head.indexOf("/css/kl-ds-tokens.css");
            int foundationCssIdx = head.indexOf("/css/kl-ds-foundation.css");
            int componentsCssIdx = head.indexOf("/css/kl-ds-components.css");
            int authCssIdx = head.indexOf("/css/identity/auth.css");

            assertThat(firstBootstrap)
                    .as("%s <head> must render pre-paint theme bootstrap exactly once", route)
                    .isGreaterThan(-1)
                    .isEqualTo(lastBootstrap);
            assertThat(firstBootstrap).isLessThan(fontsCssIdx);
            assertThat(fontsCssIdx).isLessThan(tokensCssIdx);
            assertThat(tokensCssIdx).isLessThan(foundationCssIdx);
            assertThat(foundationCssIdx).isLessThan(componentsCssIdx);
            assertThat(componentsCssIdx).isLessThan(authCssIdx);

            assertThat(html)
                    .contains("dataset.theme")
                    .contains("dataset.bsTheme")
                    .contains("/js/theme.js")
                    .doesNotContain("bootstrap@5.3.2")
                    .doesNotContain("font-awesome")
                    .doesNotContain("images.unsplash.com")
                    .doesNotContain("gstatic.com")
                    .doesNotContain(".woff2");
        }
    }

    private static void assertRenderedThemeAwareDocument(String html, String route, boolean expectsLegacyBootstrapAndTheme) {
        String lower = html.toLowerCase();
        int headStart = lower.indexOf("<head");
        int headEnd = lower.indexOf("</head>");
        assertThat(headStart).as("%s must render <head>", route).isGreaterThan(-1);
        assertThat(headEnd).as("%s must render </head>", route).isGreaterThan(headStart);

        String head = html.substring(headStart, headEnd);

        // Exactly one pre-paint bootstrap script in <head>
        int firstBootstrap = head.indexOf("kiemlai-theme");
        int lastBootstrap = head.lastIndexOf("kiemlai-theme");
        assertThat(firstBootstrap)
                .as("%s <head> must render pre-paint theme bootstrap", route)
                .isGreaterThan(-1)
                .isEqualTo(lastBootstrap);

        assertThat(head)
                .contains("dataset.theme")
                .contains("dataset.bsTheme")
                .contains("/css/kl-ds-fonts.css")
                .contains("/css/kl-ds-tokens.css")
                .contains("/css/kl-ds-foundation.css")
                .contains("/css/kl-ds-components.css");

        int fontsCssIdx = head.indexOf("/css/kl-ds-fonts.css");
        int tokensCssIdx = head.indexOf("/css/kl-ds-tokens.css");
        int foundationCssIdx = head.indexOf("/css/kl-ds-foundation.css");
        int componentsCssIdx = head.indexOf("/css/kl-ds-components.css");

        assertThat(firstBootstrap)
                .as("%s bootstrap script must precede kl-ds-fonts/tokens/foundation/components", route)
                .isLessThan(fontsCssIdx)
                .isLessThan(tokensCssIdx)
                .isLessThan(foundationCssIdx)
                .isLessThan(componentsCssIdx);

        assertThat(fontsCssIdx).isLessThan(tokensCssIdx);
        assertThat(tokensCssIdx).isLessThan(foundationCssIdx);
        assertThat(foundationCssIdx).isLessThan(componentsCssIdx);

        if (expectsLegacyBootstrapAndTheme) {
            int bootstrapCssIdx = head.indexOf("bootstrap@5.3.2");
            int themeCssIdx = head.indexOf("/css/theme.css");

            assertThat(firstBootstrap)
                    .as("%s bootstrap script must precede Bootstrap CSS and theme.css", route)
                    .isLessThan(bootstrapCssIdx)
                    .isLessThan(themeCssIdx);
            assertThat(componentsCssIdx).isLessThan(themeCssIdx);
        } else {
            int navbarCssIdx = head.indexOf("/css/navbar.css");
            int homeCinemaCssIdx = head.indexOf("/css/home-cinema.css");

            assertThat(componentsCssIdx)
                    .as("%s Stage04 components must precede navbar.css and home-cinema.css", route)
                    .isLessThan(navbarCssIdx)
                    .isLessThan(homeCinemaCssIdx);
            assertThat(navbarCssIdx).isLessThan(homeCinemaCssIdx);
        }

        // No blanket font preload links in rendered HTML
        assertThat(html)
                .as("%s must not include blanket WOFF2 preloads", route)
                .doesNotContain(".woff2");
    }
}
