package com.universe.search.entry.web;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.novel.contracts.dto.locator.NovelChapterLocatorResultDTO;
import com.universe.screen.contracts.dto.search.ScreenTitleSearchItemDTO;
import com.universe.screen.contracts.dto.search.ScreenTitleSearchResultDTO;
import com.universe.search.contracts.dto.CommunityProfileSearchResultDTO;
import com.universe.search.contracts.dto.SearchAggregationResultDTO;
import com.universe.search.contracts.dto.SearchScope;
import com.universe.search.contracts.interfaces.SearchAggregationContract;
import com.universe.shared.security.AuthenticatedEmailResolver;
import com.universe.wiki.contracts.dto.search.WikiNavigationalSearchResultDTO;
import com.universe.wiki.contracts.interfaces.WikiAppreciationContract;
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

import java.time.Instant;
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

@WebMvcTest(controllers = PublicSearchController.class)
@Import(SecurityBeanConfig.class)
@TestPropertySource(properties = {
        "security.remember-me.key=test-secret-key-public-search-rendering-12345",
        "security.remember-me.secure-cookie=false"
})
@DisplayName("PublicSearchViewRendering SSR Tests (VER-03 & AUD-37)")
class PublicSearchViewRenderingTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private SearchAggregationContract searchAggregationContract;

    @MockitoBean
    private WikiAppreciationContract wikiAppreciationContract;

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
            ServletRequest req = invocation.getArgument(0);
            ServletResponse res = invocation.getArgument(1);
            FilterChain chain = invocation.getArgument(2);
            chain.doFilter(req, res);
            return null;
        }).when(accountStatusFilter).doFilter(any(), any(), any());
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: Blank query renders concise prompt without redundant eyebrow and preserves Vietnamese scope labels")
    void blankQueryRendersUpdatedPromptCopy() throws Exception {
        SearchAggregationResultDTO empty = new SearchAggregationResultDTO(
                "",
                SearchScope.ALL,
                new WikiNavigationalSearchResultDTO("", List.of()),
                new NovelChapterLocatorResultDTO("", null, List.of()),
                new CommunityProfileSearchResultDTO("", List.of()),
                ScreenTitleSearchResultDTO.empty()
        );
        when(searchAggregationContract.aggregate(null, SearchScope.ALL, SearchAggregationContract.DEFAULT_PER_GROUP_LIMIT))
                .thenReturn(empty);

        mockMvc.perform(get("/search"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Nhập từ khóa để tìm kiếm")))
                .andExpect(content().string(containsString(">Tiểu thuyết</a>")))
                .andExpect(content().string(containsString("scope=novel")))
                .andExpect(content().string(containsString("phim")))
                .andExpect(content().string(containsString("thành viên")))
                .andExpect(content().string(containsString("scope=screen")))
                .andExpect(content().string(not(containsString("TÌM KIẾM ĐIỀU HƯỚNG"))))
                .andExpect(content().string(not(containsString("search-page-eyebrow"))))
                .andExpect(content().string(not(containsString("search-empty-eyebrow"))));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: scope=screen renders Screen cards with poster, fallback placeholder, Vietnamese labels, and /screen/{slug} links")
    void scopeScreenRendersScreenCardsWithPosterAndFallback() throws Exception {
        UUID posterId = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
        Instant publishedAt = Instant.parse("2026-12-10T01:00:00Z");
        ScreenTitleSearchItemDTO withPoster = new ScreenTitleSearchItemDTO(
                UUID.randomUUID(),
                "Kiếm Lai Phần 1",
                "剑来 第一季",
                "kiem-lai-phan-1",
                "/screen/kiem-lai-phan-1",
                "SERIES",
                "ANIMATION_3D",
                2026,
                posterId,
                publishedAt
        );
        ScreenTitleSearchItemDTO withoutPoster = new ScreenTitleSearchItemDTO(
                UUID.randomUUID(),
                "Kiếm Lai Điện Ảnh",
                null,
                "kiem-lai-dien-anh",
                "/screen/kiem-lai-dien-anh",
                "FEATURE",
                "LIVE_ACTION",
                2027,
                null,
                publishedAt
        );

        SearchAggregationResultDTO dto = new SearchAggregationResultDTO(
                "kiếm lai",
                SearchScope.SCREEN,
                new WikiNavigationalSearchResultDTO("", List.of()),
                new NovelChapterLocatorResultDTO("", null, List.of()),
                new CommunityProfileSearchResultDTO("", List.of()),
                new ScreenTitleSearchResultDTO("kiếm lai", List.of(withPoster, withoutPoster))
        );
        when(searchAggregationContract.aggregate("kiếm lai", SearchScope.SCREEN, SearchAggregationContract.DEFAULT_PER_GROUP_LIMIT))
                .thenReturn(dto);

        mockMvc.perform(get("/search").param("q", "kiếm lai").param("scope", "screen"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Kiếm Lai Phần 1")))
                .andExpect(content().string(containsString("剑来 第一季")))
                .andExpect(content().string(containsString("/screen/kiem-lai-phan-1")))
                .andExpect(content().string(containsString("/media/assets/" + posterId + "/content")))
                .andExpect(content().string(containsString("Kiếm Lai Điện Ảnh")))
                .andExpect(content().string(containsString("/screen/kiem-lai-dien-anh")))
                .andExpect(content().string(containsString("Phim bộ")))
                .andExpect(content().string(containsString("Hoạt hình 3D")))
                .andExpect(content().string(containsString("Phim lẻ")))
                .andExpect(content().string(containsString("Người đóng")))
                .andExpect(content().string(containsString("<h2 class=\"search-group-title\">Phim</h2>")))
                .andExpect(content().string(not(containsString("Tác phẩm Phim &amp; Hoạt hình"))))
                .andExpect(content().string(not(containsString("search-group-badge"))))
                .andExpect(content().string(not(containsString("TÌM KIẾM ĐIỀU HƯỚNG"))))
                .andExpect(content().string(containsString("aria-current=\"page\"")));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("SSR: scope=screen with zero matches renders dedicated Screen empty state")
    void scopeScreenEmptyStateRendersCleanly() throws Exception {
        SearchAggregationResultDTO dto = new SearchAggregationResultDTO(
                "khong-ton-tai",
                SearchScope.SCREEN,
                new WikiNavigationalSearchResultDTO("", List.of()),
                new NovelChapterLocatorResultDTO("", null, List.of()),
                new CommunityProfileSearchResultDTO("", List.of()),
                new ScreenTitleSearchResultDTO("khong-ton-tai", List.of())
        );
        when(searchAggregationContract.aggregate("khong-ton-tai", SearchScope.SCREEN, SearchAggregationContract.DEFAULT_PER_GROUP_LIMIT))
                .thenReturn(dto);

        mockMvc.perform(get("/search").param("q", "khong-ton-tai").param("scope", "screen"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("search-empty-state")))
                .andExpect(content().string(containsString("Không tìm thấy tác phẩm phim phù hợp")))
                .andExpect(content().string(containsString("khong-ton-tai")))
                .andExpect(content().string(not(containsString("KHÔNG CÓ KẾT QUẢ"))))
                .andExpect(content().string(not(containsString("wiki-public-index-card"))));
    }
}
