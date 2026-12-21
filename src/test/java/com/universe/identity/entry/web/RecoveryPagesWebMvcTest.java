package com.universe.identity.entry.web;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import com.universe.identity.application.password.ForgotPasswordService;
import com.universe.identity.application.password.ResetPasswordService;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.domain.exceptions.InvalidEmailException;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.shared.security.AuthenticatedEmailResolver;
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
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        IdentityPageController.class,
        ForgotPasswordPageController.class,
        ResetPasswordPageController.class
})
@Import({
        SecurityBeanConfig.class,
        CustomAuthenticationFailureHandler.class
})
@TestPropertySource(properties = {
        "security.remember-me.key=test-remember-me-key-for-recovery-webmvc-12345",
        "security.remember-me.secure-cookie=false"
})
class RecoveryPagesWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private WebApplicationContext webApplicationContext;

    @MockBean
    private ForgotPasswordService forgotPasswordService;

    @MockBean
    private ResetPasswordService resetPasswordService;

    @MockBean
    private UserDetailsService userDetailsService;

    @MockBean
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;

    @MockBean
    private AccountStatusFilter accountStatusFilter;

    @MockBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @MockBean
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
    @DisplayName("GET /forgot-password renders unified Auth shell in forgot mode with Referrer-Policy: no-referrer, CSRF, safe backUrl, and zero external CDNs")
    void forgotPasswordGetRendersUnifiedAuthShell() throws Exception {
        mockMvc.perform(get("/forgot-password").param("returnTo", "/wiki"))
                .andExpect(status().isOk())
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(content().string(containsString("data-initial-mode=\"forgot\"")))
                .andExpect(content().string(containsString("id=\"stillLifeStage\"")))
                .andExpect(content().string(containsString("id=\"authCardUnified\"")))
                .andExpect(content().string(containsString("id=\"forgotForm\"")))
                .andExpect(content().string(containsString("name=\"email\"")))
                .andExpect(content().string(containsString("name=\"_csrf\"")))
                .andExpect(content().string(containsString("href=\"/wiki\"")))
                .andExpect(content().string(not(containsString("bootstrap@5.3.2"))))
                .andExpect(content().string(not(containsString("font-awesome"))))
                .andExpect(content().string(not(containsString("images.unsplash.com"))));

        // Unsafe returnTo falls back safely to /home on #headerBackBtn and /login on #forgotBackToLoginLink
        MvcResult unsafeResult = mockMvc.perform(get("/forgot-password").param("returnTo", "https://evil.example/phish"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("href=\"/home\"")))
                .andReturn();
        String unsafeHtml = unsafeResult.getResponse().getContentAsString();
        int forgotBackIdx = unsafeHtml.indexOf("id=\"forgotBackToLoginLink\"");
        assertThat(forgotBackIdx).isGreaterThan(0);
        String forgotBackWindow = unsafeHtml.substring(Math.max(0, forgotBackIdx - 160), forgotBackIdx + 40);
        assertThat(forgotBackWindow)
                .contains("href=\"/login\"")
                .doesNotContain("evil.example");
    }

    @Test
    @DisplayName("GET /reset-password with missing, blank, or invalid token renders graceful unified reset-invalid view (never HTTP 400 Whitelabel)")
    void resetPasswordMissingOrInvalidTokenRendersGracefulInvalidView() throws Exception {
        when(resetPasswordService.isTokenValid("expired-or-used-token")).thenReturn(false);

        for (String url : List.of("/reset-password", "/reset-password?token=", "/reset-password?token=expired-or-used-token")) {
            mockMvc.perform(get(url))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Referrer-Policy", "no-referrer"))
                    .andExpect(content().string(containsString("name=\"viewport\"")))
                    .andExpect(content().string(containsString("data-initial-mode=\"reset-invalid\"")))
                    .andExpect(content().string(containsString("id=\"stillLifeStage\"")))
                    .andExpect(content().string(containsString("id=\"resetInvalidPanel\"")))
                    .andExpect(content().string(containsString("Yêu cầu liên kết mới")))
                    .andExpect(content().string(containsString("Quay lại đăng nhập")))
                    .andExpect(content().string(not(containsString("Whitelabel Error Page"))))
                    .andExpect(content().string(not(containsString("bootstrap@5.3.2"))));
        }

        verify(resetPasswordService, never()).resetPassword(any(), any(), any());
    }

    @Test
    @DisplayName("GET /reset-password with valid token renders unified reset-valid form, Referrer-Policy: no-referrer, and NEVER consumes token")
    void resetPasswordValidTokenRendersUnifiedResetFormWithoutConsumingToken() throws Exception {
        String syntheticToken = "synthetic-valid-token-abc123";
        when(resetPasswordService.isTokenValid(syntheticToken)).thenReturn(true);

        mockMvc.perform(get("/reset-password").param("token", syntheticToken))
                .andExpect(status().isOk())
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(content().string(containsString("data-initial-mode=\"reset-valid\"")))
                .andExpect(content().string(containsString("id=\"stillLifeStage\"")))
                .andExpect(content().string(containsString("id=\"resetPasswordForm\"")))
                .andExpect(content().string(containsString("name=\"token\"")))
                .andExpect(content().string(containsString("name=\"newPassword\"")))
                .andExpect(content().string(containsString("name=\"confirmPassword\"")))
                .andExpect(content().string(containsString("name=\"_csrf\"")))
                .andExpect(content().string(not(containsString("bootstrap@5.3.2"))))
                .andExpect(content().string(not(containsString("font-awesome"))))
                .andExpect(content().string(not(containsString("images.unsplash.com"))));

        verify(resetPasswordService).isTokenValid(syntheticToken);
        verify(resetPasswordService, never()).resetPassword(any(), any(), any());
    }

    @Test
    @DisplayName("Anonymous Recovery GET routes materialize CSRF eagerly before Tomcat 8KB response buffer commits")
    void anonymousRecoveryRoutesMaterializeCsrfBeforeEightKilobyteCommit() throws Exception {
        when(resetPasswordService.isTokenValid("synthetic-8kb-valid")).thenReturn(true);
        when(resetPasswordService.isTokenValid("synthetic-8kb-invalid")).thenReturn(false);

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

        for (String route : List.of(
                "/forgot-password",
                "/reset-password",
                "/reset-password?token=synthetic-8kb-invalid",
                "/reset-password?token=synthetic-8kb-valid"
        )) {
            tomcatSimulatedMvc.perform(get(route))
                    .andExpect(status().isOk())
                    .andExpect(content().string(containsString("name=\"_csrf\"")))
                    .andExpect(content().string(containsString("</html>")));
        }
    }

    @Test
    @DisplayName("POST /forgot-password enforces CSRF, handles blank/invalid email, and returns generic non-enumerating success flash")
    void forgotPasswordPostPreservesRealContract() throws Exception {
        // Without CSRF -> rejected (403 -> redirected to /access-denied by SecurityBeanConfig)
        mockMvc.perform(post("/forgot-password").param("email", "user@example.com"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        // Blank email -> error flash
        mockMvc.perform(post("/forgot-password").with(csrf()).param("email", "   "))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/forgot-password"))
                .andExpect(flash().attribute("errorMessage", "Vui lòng nhập địa chỉ email."));

        // Invalid email -> error flash
        doThrow(new InvalidEmailException("Email không đúng định dạng."))
                .when(forgotPasswordService).requestPasswordReset(eq("bad-email"), any(), any());
        mockMvc.perform(post("/forgot-password").with(csrf()).param("email", "BAD-EMAIL"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/forgot-password"))
                .andExpect(flash().attribute("errorMessage", "Email không đúng định dạng."));

        // Valid email -> generic non-enumerating flash
        mockMvc.perform(post("/forgot-password").with(csrf()).param("email", "  User@Example.COM  "))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/forgot-password"))
                .andExpect(flash().attributeExists("successMessage"))
                .andExpect(flash().attribute("forgotSubmitted", true));

        verify(forgotPasswordService).requestPasswordReset(eq("user@example.com"), any(), any());
    }

    @Test
    @DisplayName("POST /reset-password safely URL-encodes token on validation errors, catches optimistic locking races, and redirects to /login?resetSuccess on success")
    void resetPasswordPostHandlesEncodingRaceAndSuccess() throws Exception {
        // Validation error with special characters in token -> safely encoded via RedirectAttributes
        String craftedToken = "abc&injected=1#frag";
        when(resetPasswordService.resetPassword(craftedToken, "weak", "weak"))
                .thenReturn("Mật khẩu phải từ 8 đến 64 ký tự.");

        MvcResult errResult = mockMvc.perform(post("/reset-password")
                        .with(csrf())
                        .param("token", craftedToken)
                        .param("newPassword", "weak")
                        .param("confirmPassword", "weak"))
                .andExpect(status().is3xxRedirection())
                .andExpect(flash().attribute("errorMessage", "Mật khẩu phải từ 8 đến 64 ký tự."))
                .andReturn();

        String location = errResult.getResponse().getRedirectedUrl();
        assertThat(location).startsWith("/reset-password?token=");
        assertThat(location).doesNotContain("&injected=1");
        assertThat(location).doesNotContain("#frag");

        // Concurrent replay optimistic locking exception -> graceful redirect instead of HTTP 500
        when(resetPasswordService.resetPassword("race-token", "StrongPass1", "StrongPass1"))
                .thenThrow(new ObjectOptimisticLockingFailureException("PasswordResetToken", "id"));

        mockMvc.perform(post("/reset-password")
                        .with(csrf())
                        .param("token", "race-token")
                        .param("newPassword", "StrongPass1")
                        .param("confirmPassword", "StrongPass1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/reset-password?token=race-token"))
                .andExpect(flash().attribute("errorMessage", "Liên kết đặt lại mật khẩu không hợp lệ hoặc đã hết hạn."));

        // Success -> /login?resetSuccess
        when(resetPasswordService.resetPassword("good-token", "StrongPass1", "StrongPass1"))
                .thenReturn(null);

        mockMvc.perform(post("/reset-password")
                        .with(csrf())
                        .param("token", "good-token")
                        .param("newPassword", "StrongPass1")
                        .param("confirmPassword", "StrongPass1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?resetSuccess"));
    }

    @Test
    @WithMockUser(username = "reader@example.com", roles = "USER")
    @DisplayName("POST /reset-password invalidates active local authenticated session on success")
    void resetPasswordSuccessInvalidatesLocalAuthenticatedSession() throws Exception {
        when(resetPasswordService.resetPassword("auth-session-token", "StrongPass1", "StrongPass1"))
                .thenReturn(null);

        MockHttpSession session = new MockHttpSession();
        mockMvc.perform(post("/reset-password")
                        .session(session)
                        .with(csrf())
                        .param("token", "auth-session-token")
                        .param("newPassword", "StrongPass1")
                        .param("confirmPassword", "StrongPass1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?resetSuccess"));

        assertThat(session.isInvalid()).isTrue();
    }
}
