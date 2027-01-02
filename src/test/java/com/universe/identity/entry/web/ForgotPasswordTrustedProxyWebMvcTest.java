package com.universe.identity.entry.web;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import com.universe.identity.application.password.ForgotPasswordRequestOutcome;
import com.universe.identity.application.password.ForgotPasswordService;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.identity.infrastructure.security.TrustedClientIpResolver;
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
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = ForgotPasswordPageController.class)
@Import({
        SecurityBeanConfig.class,
        CustomAuthenticationFailureHandler.class,
        TrustedClientIpResolver.class
})
@TestPropertySource(properties = {
        "security.remember-me.key=test-remember-me-key-for-trusted-proxy-webmvc-12345",
        "security.remember-me.secure-cookie=false",
        "identity.password-reset.proxy.trust-forwarded-headers=true",
        "identity.password-reset.proxy.trusted-proxies=10.0.0.0/8"
})
@DisplayName("ForgotPasswordPageController Trusted Reverse-Proxy IP Resolution WebMVC Tests (DEF-04)")
class ForgotPasswordTrustedProxyWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ForgotPasswordService forgotPasswordService;

    @MockitoBean
    private UserDetailsService userDetailsService;

    @MockitoBean
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;

    @MockitoBean
    private AccountStatusFilter accountStatusFilter;

    @MockitoBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockitoBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockitoBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @MockitoBean
    private PublicHomepageReadContract publicHomepageReadContract;

    @BeforeEach
    void setUp() throws Exception {
        when(publicHomepageReadContract.getActivePublishedSnapshot())
                .thenReturn(PublicHomepageSnapshotMapper.builtInDefaultsSnapshot());
        when(forgotPasswordService.requestPasswordReset(any(), any(), any()))
                .thenReturn(ForgotPasswordRequestOutcome.ACCEPTED_NO_ACCOUNT);
        doAnswer(invocation -> {
            ServletRequest req = invocation.getArgument(0);
            ServletResponse res = invocation.getArgument(1);
            FilterChain chain = invocation.getArgument(2);
            chain.doFilter(req, res);
            return null;
        }).when(accountStatusFilter).doFilter(any(), any(), any());
    }

    @Test
    @DisplayName("Resolves distinct real client IPs behind trusted proxy, defeats prepended spoofing, and ignores spoofed headers from untrusted peers")
    void resolvesTrustedProxyClientIpsAndRejectsUntrustedSpoofing() throws Exception {
        // Client A behind trusted proxy 10.1.2.3
        mockMvc.perform(post("/forgot-password")
                        .with(csrf())
                        .with(req -> { req.setRemoteAddr("10.1.2.3"); return req; })
                        .header("X-Forwarded-For", "198.51.100.11")
                        .param("email", "clienta@example.test"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/forgot-password"));
        verify(forgotPasswordService).requestPasswordReset(eq("clienta@example.test"), eq("198.51.100.11"), any());

        // Client B behind same trusted proxy 10.1.2.3 with spoofed prepended header -> right-to-left resolves 198.51.100.22
        mockMvc.perform(post("/forgot-password")
                        .with(csrf())
                        .with(req -> { req.setRemoteAddr("10.1.2.3"); return req; })
                        .header("X-Forwarded-For", "1.1.1.1, 198.51.100.22")
                        .param("email", "clientb@example.test"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/forgot-password"));
        verify(forgotPasswordService).requestPasswordReset(eq("clientb@example.test"), eq("198.51.100.22"), any());

        // Untrusted direct caller 203.0.113.9 sending spoofed X-Forwarded-For -> ignored, uses 203.0.113.9
        mockMvc.perform(post("/forgot-password")
                        .with(csrf())
                        .with(req -> { req.setRemoteAddr("203.0.113.9"); return req; })
                        .header("X-Forwarded-For", "198.51.100.99")
                        .param("email", "spoof@example.test"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/forgot-password"));
        verify(forgotPasswordService).requestPasswordReset(eq("spoof@example.test"), eq("203.0.113.9"), any());
    }
}
