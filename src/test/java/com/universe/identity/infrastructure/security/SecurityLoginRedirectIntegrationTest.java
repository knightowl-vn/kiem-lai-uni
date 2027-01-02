package com.universe.identity.infrastructure.security;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import com.universe.identity.entry.web.IdentityPageController;
import com.universe.novel.application.reader.GetReaderChapterDetailUseCase;
import com.universe.novel.application.reader.IsChapterBookmarkedUseCase;
import com.universe.novel.application.volume.GetVolumeDetailUseCase;
import com.universe.novel.application.volume.GetVolumeListUseCase;
import com.universe.novel.contracts.dto.reader.ReaderChapterDetailDTO;
import com.universe.novel.contracts.dto.reader.ReaderVolumeSummaryDTO;
import com.universe.novel.entry.admin.AdminNovelVolumePageController;
import com.universe.novel.entry.reader.PublicNovelExceptionHandler;
import com.universe.novel.entry.reader.ReaderChapterPageController;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(controllers = {
        IdentityPageController.class,
        ReaderChapterPageController.class,
        AdminNovelVolumePageController.class
})
@Import({
        SecurityBeanConfig.class,
        CustomAuthenticationFailureHandler.class,
        PublicNovelExceptionHandler.class
})
@TestPropertySource(properties = {
        "security.remember-me.key=test-remember-me-key-for-unit-test-12345",
        "security.remember-me.secure-cookie=false"
})
class SecurityLoginRedirectIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private org.springframework.context.ApplicationContext applicationContext;

    @MockitoBean
    private UserDetailsService userDetailsService;

    @MockitoBean
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;

    @MockitoBean
    private AccountStatusFilter accountStatusFilter;

    @MockitoBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockitoBean
    private GetReaderChapterDetailUseCase getReaderChapterDetailUseCase;

    @MockitoBean
    private IsChapterBookmarkedUseCase isChapterBookmarkedUseCase;

    @MockitoBean
    private GetVolumeListUseCase getVolumeListUseCase;

    @MockitoBean
    private GetVolumeDetailUseCase getVolumeDetailUseCase;

    @MockitoBean
    private com.universe.identity.application.ports.CurrentUserQueryPort currentUserQueryPort;

    @MockitoBean
    private com.universe.shared.security.AuthenticatedEmailResolver authenticatedEmailResolver;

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

        when(userDetailsService.loadUserByUsername("user@example.com")).thenReturn(
                User.withUsername("user@example.com")
                        .password(passwordEncoder.encode("correct-password"))
                        .roles("USER")
                        .build()
        );
    }

    @Test
    @DisplayName("anonymous chapter page renders discussion login link with canonical returnTo")
    void anonymousChapterPageRendersLoginLinkWithReturnTo() throws Exception {
        ReaderVolumeSummaryDTO volume = new ReaderVolumeSummaryDTO(UUID.randomUUID(), "Quyển 1", "quyen-1", 1);
        ReaderChapterDetailDTO chapter = new ReaderChapterDetailDTO(
                UUID.randomUUID(),
                1,
                "Khởi đầu",
                "quyen-1-chuong-1",
                "<p>Nội dung</p>",
                1L,
                volume,
                null,
                null,
                List.of()
        );
        when(getReaderChapterDetailUseCase.execute("quyen-1-chuong-1")).thenReturn(chapter);

        mockMvc.perform(get("/novel/chapters/quyen-1-chuong-1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/login?returnTo=/novel/chapters/quyen-1-chuong-1\"")));
    }

    @Test
    @DisplayName("GET /login with returnTo renders hidden returnTo input in form")
    void loginPagePreservesReturnToInForm() throws Exception {
        mockMvc.perform(get("/login").param("returnTo", "/novel/chapters/quyen-1-chuong-1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<input type=\"hidden\" name=\"returnTo\" value=\"/novel/chapters/quyen-1-chuong-1\">")));
    }

    @Test
    @DisplayName("successful form login with valid returnTo redirects to the chapter")
    void successfulLoginWithReturnToRedirectsToChapter() throws Exception {
        mockMvc.perform(post("/login")
                        .param("username", "user@example.com")
                        .param("password", "correct-password")
                        .param("returnTo", "/novel/chapters/quyen-1-chuong-1")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/novel/chapters/quyen-1-chuong-1"));
    }

    @Test
    @DisplayName("failed form login preserves valid returnTo in error redirect")
    void failedLoginPreservesReturnTo() throws Exception {
        mockMvc.perform(post("/login")
                        .param("username", "user@example.com")
                        .param("password", "wrong-password")
                        .param("returnTo", "/novel/chapters/quyen-1-chuong-1")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?error&returnTo=%2Fnovel%2Fchapters%2Fquyen-1-chuong-1"));
    }

    @Test
    @DisplayName("direct form login without returnTo redirects to /home")
    void directLoginWithoutReturnToRedirectsToHome() throws Exception {
        mockMvc.perform(post("/login")
                        .param("username", "user@example.com")
                        .param("password", "correct-password")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/home"));
    }

    @Test
    @DisplayName("unauthenticated .well-known probe does not become SavedRequest and cannot hijack next login")
    void wellKnownProbeCannotHijackNextLogin() throws Exception {
        MockHttpSession session = new MockHttpSession();

        // 1. Chrome DevTools background request occurs in session
        mockMvc.perform(get("/.well-known/appspecific/com.chrome.devtools.json").session(session))
                .andExpect(status().is3xxRedirection()); // Redirected to login by exception translation

        // 2. User logs in with form login without returnTo
        mockMvc.perform(post("/login")
                        .session(session)
                        .param("username", "user@example.com")
                        .param("password", "correct-password")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/home")); // Does NOT redirect to .well-known!
    }

    @Test
    @DisplayName("legitimate protected route SavedRequest is preserved when no returnTo is present")
    void legitimateProtectedSavedRequestIsPreserved() throws Exception {
        MockHttpSession session = new MockHttpSession();

        // 1. Unauthenticated user navigates to protected admin route
        mockMvc.perform(get("/admin/novel/volumes").session(session).header("Accept", "text/html"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));

        // 2. User logs in
        mockMvc.perform(post("/login")
                        .session(session)
                        .param("username", "user@example.com")
                        .param("password", "correct-password")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("http://localhost/admin/novel/volumes*"));
    }

    @Test
    @DisplayName("SafeReturnToValidator and FormLoginAuthenticationSuccessHandler have single bean definitions")
    void verifySingleBeanOwnership() {
        assertThat(applicationContext.getBeansOfType(SafeReturnToValidator.class)).hasSize(1);
        assertThat(applicationContext.getBeansOfType(FormLoginAuthenticationSuccessHandler.class)).hasSize(1);
        assertThat(applicationContext.getBeansOfType(OAuth2ReturnToStore.class)).hasSize(1);
        assertThat(applicationContext.getBeansOfType(StateCorrelationOAuth2AuthorizationRequestRepository.class)).hasSize(1);
        assertThat(applicationContext.getBeansOfType(OAuth2AuthenticationFailureHandler.class)).hasSize(1);
    }

    @Test
    @DisplayName("successful form login with valid wiki returnTo redirects to the wiki article")
    void successfulLoginWithWikiReturnToRedirectsToWiki() throws Exception {
        mockMvc.perform(post("/login")
                        .param("username", "user@example.com")
                        .param("password", "correct-password")
                        .param("returnTo", "/wiki/character/tran-binh-an")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/wiki/character/tran-binh-an"));
    }

    @Test
    @DisplayName("failed form login preserves valid wiki returnTo in error redirect")
    void failedLoginPreservesWikiReturnTo() throws Exception {
        mockMvc.perform(post("/login")
                        .param("username", "user@example.com")
                        .param("password", "wrong-password")
                        .param("returnTo", "/wiki/character/tran-binh-an")
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?error&returnTo=%2Fwiki%2Fcharacter%2Ftran-binh-an"));
    }

    @Test
    @DisplayName("GET /login with complex returnTo renders register link preserving exact return target")
    void loginPagePreservesComplexReturnToInRegisterLink() throws Exception {
        String complexTarget = "/novel/chapters/quyen-1-chuong-10?discussionBlock=blk-1&intent=reply";
        mockMvc.perform(get("/login").param("returnTo", complexTarget))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/register?returnTo=/novel/chapters/quyen-1-chuong-10?discussionBlock%3Dblk-1%26intent%3Dreply\"")));

        mockMvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/register\"")));
    }

    @Test
    @DisplayName("GET /register with complex returnTo renders login link preserving exact return target")
    void registerPagePreservesComplexReturnToInLoginLink() throws Exception {
        String complexTarget = "/novel/chapters/quyen-1-chuong-10?discussionBlock=blk-1&intent=reply";
        mockMvc.perform(get("/register").param("returnTo", complexTarget))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/login?returnTo=/novel/chapters/quyen-1-chuong-10?discussionBlock%3Dblk-1%26intent%3Dreply\"")));

        mockMvc.perform(get("/register"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/login\"")));
    }

    @Test
    @DisplayName("successful form login with complex nested returnTo preserves all parameters in redirect")
    void successfulLoginWithComplexNestedReturnToRedirectsExactly() throws Exception {
        String complexTarget = "/novel/chapters/quyen-1-chuong-10"
                + "?discussionBlock=blk-a1b2c3d4e5f67890-3"
                + "&threadId=11111111-1111-1111-1111-111111111111"
                + "&replyTo=22222222-2222-2222-2222-222222222222"
                + "&intent=reply";

        mockMvc.perform(post("/login")
                        .param("username", "user@example.com")
                        .param("password", "correct-password")
                        .param("returnTo", complexTarget)
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(complexTarget));
    }

    @Test
    @DisplayName("failed form login preserves complex nested returnTo properly encoded in error redirect")
    void failedLoginPreservesComplexNestedReturnTo() throws Exception {
        String complexTarget = "/novel/chapters/quyen-1-chuong-10?discussionBlock=blk-1&intent=reply";

        mockMvc.perform(post("/login")
                        .param("username", "user@example.com")
                        .param("password", "wrong-password")
                        .param("returnTo", complexTarget)
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?error&returnTo=%2Fnovel%2Fchapters%2Fquyen-1-chuong-10%3FdiscussionBlock%3Dblk-1%26intent%3Dreply"));
    }

    @Test
    @DisplayName("GET /login with returnTo renders Google OAuth link preserving returnTo")
    void loginPagePreservesReturnToInGoogleOAuthLink() throws Exception {
        String target = "/novel/chapters/quyen-1-chuong-10?discussionBlock=blk-1";
        mockMvc.perform(get("/login").param("returnTo", target))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/oauth2/authorization/google?returnTo=/novel/chapters/quyen-1-chuong-10?discussionBlock%3Dblk-1\"")));

        mockMvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/oauth2/authorization/google\"")));
    }

    @Test
    @DisplayName("GET /register with returnTo renders Google OAuth link preserving returnTo")
    void registerPagePreservesReturnToInGoogleOAuthLink() throws Exception {
        String target = "/novel/chapters/quyen-1-chuong-10?discussionBlock=blk-1";
        mockMvc.perform(get("/register").param("returnTo", target))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/oauth2/authorization/google?returnTo=/novel/chapters/quyen-1-chuong-10?discussionBlock%3Dblk-1\"")));

        mockMvc.perform(get("/register"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/oauth2/authorization/google\"")));
    }

    @Test
    @DisplayName("GET /login and /register resolve server-validated Contextual Back URL and reject unsafe destinations")
    void authPagesResolveSafeContextualBackUrl() throws Exception {
        mockMvc.perform(get("/login").param("returnTo", "/novel/chapters/quyen-1-chuong-1"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"headerBackBtn\"")))
                .andExpect(content().string(containsString("href=\"/novel/chapters/quyen-1-chuong-1\"")));

        mockMvc.perform(get("/login").param("returnTo", "https://evil.example/phishing"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/home\"")));

        mockMvc.perform(get("/register").param("returnTo", "javascript:alert(1)"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/home\"")));

        mockMvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/home\"")))
                .andExpect(content().string(containsString("data-dark-src=\"/images/auth/dark/light01r1-lamp-s1-awakening.png\"")))
                .andExpect(content().string(containsString("data-light-src=\"/images/auth/light/daylight-lamp-relight-b-ambient.png\"")));
    }

    @Test
    @DisplayName("GET /login preserves all 11 server alert query states in the unified Auth Card")
    void loginPageRendersAllElevenServerAlerts() throws Exception {
        String[][] cases = {
                {"error", "Email hoặc mật khẩu không đúng."},
                {"passwordChanged", "Đổi mật khẩu thành công."},
                {"logout", "Bạn đã đăng xuất thành công."},
                {"registered", "Đăng ký thành công."},
                {"resetSuccess", "Đặt lại mật khẩu thành công."},
                {"passwordCreated", "Tạo mật khẩu thành công."},
                {"blocked", "Tài khoản của bạn đã bị khóa."},
                {"disabled", "Tài khoản chưa được kích hoạt"},
                {"permissionsChanged", "Quyền tài khoản đã thay đổi."},
                {"accountNotFound", "Tài khoản không còn tồn tại."},
                {"oauthError", "Đăng nhập Google không thành công."}
        };
        for (String[] c : cases) {
            mockMvc.perform(get("/login?" + c[0]))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString(c[1])));
        }
    }

    @Test
    @DisplayName("GET /register renders unified Auth Card with Register tab active and canonical form fields")
    void registerPageRendersUnifiedCardWithRegisterActive() throws Exception {
        mockMvc.perform(get("/register"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-active-tab=\"register\"")))
                .andExpect(content().string(containsString("id=\"registerForm\"")))
                .andExpect(content().string(containsString("name=\"displayName\"")))
                .andExpect(content().string(containsString("name=\"username\"")))
                .andExpect(content().string(containsString("name=\"remember-me\"")))
                .andExpect(content().string(containsString("href=\"/forgot-password\"")));
    }

    @Test
    @DisplayName("Anonymous GET /login and /register materialize CSRF before Tomcat 8KB response buffer commits")
    void anonymousAuthRoutesMaterializeCsrfBeforeEightKilobyteResponseCommit() throws Exception {
        final int tomcatDefaultBufferBytes = 8192;
        Filter tomcat8KbCommitGuard = (ServletRequest req, ServletResponse res, FilterChain chain) -> {
            AtomicBoolean committed = new AtomicBoolean(false);
            AtomicInteger writtenChars = new AtomicInteger(0);
            HttpServletResponseWrapper committingResponse = new HttpServletResponseWrapper((HttpServletResponse) res) {
                private PrintWriter guardedWriter;

                @Override
                public boolean isCommitted() {
                    return committed.get() || super.isCommitted();
                }

                @Override
                public PrintWriter getWriter() throws IOException {
                    if (guardedWriter == null) {
                        PrintWriter delegate = super.getWriter();
                        guardedWriter = new PrintWriter(new Writer() {
                            @Override
                            public void write(char[] cbuf, int off, int len) throws IOException {
                                delegate.write(cbuf, off, len);
                                if (writtenChars.addAndGet(len) >= tomcatDefaultBufferBytes) {
                                    committed.set(true);
                                }
                            }

                            @Override
                            public void flush() throws IOException {
                                delegate.flush();
                                committed.set(true);
                            }

                            @Override
                            public void close() throws IOException {
                                delegate.close();
                            }
                        });
                    }
                    return guardedWriter;
                }
            };
            HttpServletRequestWrapper guardedRequest = new HttpServletRequestWrapper((HttpServletRequest) req) {
                @Override
                public HttpSession getSession(boolean create) {
                    if (create && super.getSession(false) == null && committingResponse.isCommitted()) {
                        throw new IllegalStateException("Cannot create a session after the response has been committed");
                    }
                    return super.getSession(create);
                }

                @Override
                public HttpSession getSession() {
                    return getSession(true);
                }
            };
            chain.doFilter(guardedRequest, committingResponse);
        };

        MockMvc tomcatSimulatedMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .addFilters(tomcat8KbCommitGuard)
                .apply(org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity())
                .build();

        for (String route : List.of("/login", "/login?returnTo=%2F", "/login?error", "/register", "/register?returnTo=%2F")) {
            tomcatSimulatedMvc.perform(get(route))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("name=\"_csrf\"")))
                    .andExpect(content().string(containsString("</html>")));
        }
    }
}
