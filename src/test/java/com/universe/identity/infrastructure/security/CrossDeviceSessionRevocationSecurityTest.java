package com.universe.identity.infrastructure.security;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import com.universe.identity.application.oauth.GoogleOAuthUserService;
import com.universe.identity.application.password.ResetPasswordService;
import com.universe.identity.application.ports.AuthenticatedRequestSessionQueryPort;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.application.security.AuthenticatedRequestIdentity;
import com.universe.identity.application.security.AuthenticatedRequestSessionSnapshot;
import com.universe.identity.application.security.SessionCredentialFingerprint;
import com.universe.identity.domain.Email;
import com.universe.identity.domain.User;
import com.universe.identity.domain.UserRole;
import com.universe.identity.domain.UserStatus;
import com.universe.identity.entry.web.IdentityPageController;
import com.universe.identity.entry.web.ResetPasswordPageController;
import com.universe.identity.infrastructure.persistence.SpringDataUserJpaRepository;
import com.universe.identity.infrastructure.persistence.UserJpaEntity;
import com.universe.shared.security.AuthenticatedEmailResolver;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        IdentityPageController.class,
        ResetPasswordPageController.class,
        CrossDeviceSessionRevocationSecurityTest.ProtectedProbeController.class
})
@Import({
        SecurityBeanConfig.class,
        CustomAuthenticationFailureHandler.class,
        DatabaseUserDetailsService.class,
        GoogleOAuthSuccessHandler.class,
        AccountStatusFilter.class,
        AuthenticationSessionInvalidator.class,
        CrossDeviceSessionRevocationSecurityTest.ProtectedProbeController.class,
        CrossDeviceSessionRevocationSecurityTest.InMemoryAccountStoreConfig.class
})
@TestPropertySource(properties = {
        "security.remember-me.key=test-sec02-remember-me-signing-key-987654321",
        "security.remember-me.secure-cookie=false",
        "server.servlet.session.cookie.secure=false"
})
@DisplayName("Cross-Device Session Revocation & Remember-Me / OAuth2 Security Contract (AUTH-SEC02 / SEC-06)")
class CrossDeviceSessionRevocationSecurityTest {

    private static final UUID USER_A_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final String USER_A_EMAIL = "alice@example.test";
    private static final UUID USER_B_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final String USER_B_EMAIL = "bob@example.test";
    private static final UUID GOOGLE_USER_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final String GOOGLE_USER_EMAIL = "google.reader@example.test";

    @RestController
    static class ProtectedProbeController {
        static final AtomicInteger PROTECTED_PAGE_HITS = new AtomicInteger();
        static final AtomicInteger PROTECTED_API_HITS = new AtomicInteger();

        @GetMapping("/protected/browser-probe")
        ResponseEntity<String> protectedBrowserProbe(HttpServletRequest request) {
            PROTECTED_PAGE_HITS.incrementAndGet();
            String email = AuthenticatedRequestIdentityAccessor.find(request)
                    .map(AuthenticatedRequestIdentity::normalizedEmail)
                    .orElse("none");
            return ResponseEntity.ok("browser-ok:" + email);
        }

        @GetMapping("/api/notifications/probe")
        ResponseEntity<String> protectedApiProbe(HttpServletRequest request) {
            PROTECTED_API_HITS.incrementAndGet();
            String email = AuthenticatedRequestIdentityAccessor.find(request)
                    .map(AuthenticatedRequestIdentity::normalizedEmail)
                    .orElse("none");
            return ResponseEntity.ok("{\"email\":\"" + email + "\"}");
        }
    }

    @TestConfiguration
    static class InMemoryAccountStoreConfig {
        @Bean
        Map<String, UserJpaEntity> accountStore() {
            return new ConcurrentHashMap<>();
        }

        @Bean
        AuthenticatedRequestSessionQueryPort authenticatedRequestSessionQueryPort(
                Map<String, UserJpaEntity> accountStore
        ) {
            return email -> {
                if (email == null || email.isBlank()) {
                    return Optional.empty();
                }
                UserJpaEntity entity = accountStore.get(email.trim().toLowerCase());
                if (entity == null) {
                    return Optional.empty();
                }
                UUID uid = UUID.fromString(entity.getId());
                AuthenticatedRequestIdentity identity = new AuthenticatedRequestIdentity(
                        uid,
                        entity.getEmail(),
                        entity.getDisplayName(),
                        entity.getAvatarUrl(),
                        entity.getPublicHandle(),
                        UserStatus.valueOf(entity.getStatus()),
                        entity.getRole()
                );
                String fingerprint = SessionCredentialFingerprint.compute(uid, entity.getPasswordHash());
                return Optional.of(new AuthenticatedRequestSessionSnapshot(identity, fingerprint));
            };
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;

    @Autowired
    private Map<String, UserJpaEntity> accountStore;

    @MockitoBean
    private SpringDataUserJpaRepository userJpaRepository;

    @MockitoBean
    private ResetPasswordService resetPasswordService;

    @MockitoBean
    private GoogleOAuthUserService googleOAuthUserService;

    @MockitoBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockitoBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockitoBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @MockitoBean
    private PublicHomepageReadContract publicHomepageReadContract;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        ProtectedProbeController.PROTECTED_PAGE_HITS.set(0);
        ProtectedProbeController.PROTECTED_API_HITS.set(0);
        accountStore.clear();

        when(publicHomepageReadContract.getActivePublishedSnapshot())
                .thenReturn(PublicHomepageSnapshotMapper.builtInDefaultsSnapshot());

        UserJpaEntity alice = entity(USER_A_ID, USER_A_EMAIL, "Alice", "alice_handle",
                passwordEncoder.encode("AliceOldPass1"), "ACTIVE", UserRole.USER);
        UserJpaEntity bob = entity(USER_B_ID, USER_B_EMAIL, "Bob", "bob_handle",
                passwordEncoder.encode("BobStrongPass1"), "ACTIVE", UserRole.USER);
        UserJpaEntity googleOnly = entity(GOOGLE_USER_ID, GOOGLE_USER_EMAIL, "Google User", "google_handle",
                null, "ACTIVE", UserRole.USER);

        accountStore.put(USER_A_EMAIL, alice);
        accountStore.put(USER_B_EMAIL, bob);
        accountStore.put(GOOGLE_USER_EMAIL, googleOnly);

        when(userJpaRepository.findByEmail(any())).thenAnswer(inv -> {
            String email = inv.getArgument(0);
            return Optional.ofNullable(email == null ? null : accountStore.get(email.trim().toLowerCase()));
        });
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Device A session and Remember-Me are immediately revoked after Device B resets password; Device C (other user) and public pages stay working")
    void crossDeviceSessionAndRememberMeRevokedOnPasswordResetWhileOtherUserUnaffected() throws Exception {
        // 1. Device A logs in with Form Login + Remember-Me (also proves session fixation protection rotates session ID)
        MockHttpSession preLoginSessionA = new MockHttpSession();
        String preLoginSessionIdA = preLoginSessionA.getId();

        MvcResult loginA = mockMvc.perform(post("/login")
                        .session(preLoginSessionA)
                        .with(req -> {
                            req.setRequestedSessionId(preLoginSessionIdA);
                            return req;
                        })
                        .with(csrf())
                        .param("username", USER_A_EMAIL)
                        .param("password", "AliceOldPass1")
                        .param("remember-me", "on"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/home"))
                .andReturn();

        MockHttpSession sessionA = (MockHttpSession) loginA.getRequest().getSession(false);
        assertThat(sessionA).isNotNull();
        assertThat(sessionA.getId()).isNotEqualTo(preLoginSessionIdA); // session fixation protection!
        assertThat(sessionA.getAttribute(SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME)).isNotNull();

        Cookie rememberMeCookieA = loginA.getResponse().getCookie("remember-me");
        assertThat(rememberMeCookieA).isNotNull();
        assertThat(rememberMeCookieA.getValue()).isNotBlank();

        // 2. Device C (Bob, different account) logs in
        MvcResult loginBob = mockMvc.perform(post("/login")
                        .with(csrf())
                        .param("username", USER_B_EMAIL)
                        .param("password", "BobStrongPass1"))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        MockHttpSession sessionBob = (MockHttpSession) loginBob.getRequest().getSession(false);

        // 3. Before reset: Device A session works, Device A Remember-Me auto-login works, Device C works
        mockMvc.perform(get("/protected/browser-probe").session(sessionA))
                .andExpect(status().isOk())
                .andExpect(content().string("browser-ok:" + USER_A_EMAIL));

        MvcResult rememberMeBeforeReset = mockMvc.perform(get("/protected/browser-probe").cookie(rememberMeCookieA))
                .andExpect(status().isOk())
                .andExpect(content().string("browser-ok:" + USER_A_EMAIL))
                .andReturn();
        MockHttpSession rememberMeSessionA = (MockHttpSession) rememberMeBeforeReset.getRequest().getSession(false);
        assertThat(rememberMeSessionA).isNotNull();

        mockMvc.perform(get("/protected/browser-probe").session(sessionBob))
                .andExpect(status().isOk())
                .andExpect(content().string("browser-ok:" + USER_B_EMAIL));

        // 4. Device B resets Alice's password (simulating DB password_hash update inside ResetPasswordService)
        when(resetPasswordService.resetPassword("valid-token-alice", "AliceNewPass2", "AliceNewPass2"))
                .thenAnswer(inv -> {
                    accountStore.get(USER_A_EMAIL).setPasswordHash(passwordEncoder.encode("AliceNewPass2"));
                    return null;
                });

        mockMvc.perform(post("/reset-password")
                        .with(csrf())
                        .param("token", "valid-token-alice")
                        .param("newPassword", "AliceNewPass2")
                        .param("confirmPassword", "AliceNewPass2"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?resetSuccess"));

        int hitsBeforeRevokedAttempts = ProtectedProbeController.PROTECTED_PAGE_HITS.get();

        // 5. Device A tries to refresh protected browser route -> REVOKED (302 /login?sessionRevoked, session invalidated, cookies expired)
        MvcResult revokedBrowser = mockMvc.perform(get("/protected/browser-probe").session(sessionA))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?sessionRevoked"))
                .andReturn();
        assertThat(sessionA.isInvalid()).isTrue();
        assertThat(ProtectedProbeController.PROTECTED_PAGE_HITS.get()).isEqualTo(hitsBeforeRevokedAttempts);
        assertThat(revokedBrowser.getResponse().getCookies())
                .extracting(c -> c.getName() + ":" + c.getMaxAge())
                .containsExactly("JSESSIONID:0", "remember-me:0");

        // 6. Device A's Remember-Me-created HttpSession -> REVOKED on API route with 401 Unauthorized (never HTML 200/302!)
        MvcResult revokedApi = mockMvc.perform(get("/api/notifications/probe").session(rememberMeSessionA))
                .andExpect(status().isUnauthorized())
                .andReturn();
        assertThat(rememberMeSessionA.isInvalid()).isTrue();
        assertThat(ProtectedProbeController.PROTECTED_API_HITS.get()).isZero();
        assertThat(revokedApi.getResponse().getCookies())
                .extracting(c -> c.getName() + ":" + c.getMaxAge())
                .containsExactly("JSESSIONID:0", "remember-me:0");

        // 7. Device A sends ONLY the old remember-me cookie -> MUST NOT silently reauthenticate!
        MvcResult rejectedRememberMe = mockMvc.perform(get("/protected/browser-probe").cookie(rememberMeCookieA))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"))
                .andReturn();
        assertThat(ProtectedProbeController.PROTECTED_PAGE_HITS.get()).isEqualTo(hitsBeforeRevokedAttempts);
        Cookie cancelledCookie = rejectedRememberMe.getResponse().getCookie("remember-me");
        assertThat(cancelledCookie).isNotNull();
        assertThat(cancelledCookie.getMaxAge()).isZero();

        // 8. Old password rejected; new password accepted and accesses protected route cleanly
        mockMvc.perform(post("/login")
                        .with(csrf())
                        .param("username", USER_A_EMAIL)
                        .param("password", "AliceOldPass1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?error"));

        MvcResult newLoginA = mockMvc.perform(post("/login")
                        .with(csrf())
                        .param("username", USER_A_EMAIL)
                        .param("password", "AliceNewPass2"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/home"))
                .andReturn();
        MockHttpSession newSessionA = (MockHttpSession) newLoginA.getRequest().getSession(false);
        mockMvc.perform(get("/protected/browser-probe").session(newSessionA))
                .andExpect(status().isOk())
                .andExpect(content().string("browser-ok:" + USER_A_EMAIL));

        // 9. Device C (Bob) completely unaffected!
        mockMvc.perform(get("/protected/browser-probe").session(sessionBob))
                .andExpect(status().isOk())
                .andExpect(content().string("browser-ok:" + USER_B_EMAIL));

        // 10. Public anonymous pages continue working!
        mockMvc.perform(get("/home")).andExpect(status().isOk());
        mockMvc.perform(get("/login")).andExpect(status().isOk());
    }

    @Test
    @DisplayName("Google OAuth2 session (Google-only transitioning from null passwordHash -> set password) is revoked after password reset and re-login works")
    void googleOAuthSessionRevokedAfterPasswordResetAndReloginWorks() throws Exception {
        User googleDomainBefore = User.createGoogle(
                GOOGLE_USER_ID,
                new Email(GOOGLE_USER_EMAIL),
                "Google User",
                null,
                "google-sub-333",
                "google_handle",
                Instant.parse("2026-12-01T00:00:00Z")
        );
        when(googleOAuthUserService.findOrCreateGoogleUser(any())).thenReturn(googleDomainBefore);

        // 1. Device A completes Google OAuth2 login
        MockHttpSession oauthSessionA = new MockHttpSession();
        MockHttpServletRequest oauthReq = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        oauthReq.setSession(oauthSessionA);
        MockHttpServletResponse oauthRes = new MockHttpServletResponse();

        OAuth2User oauth2User = new DefaultOAuth2User(
                List.of(new SimpleGrantedAuthority("ROLE_USER")),
                Map.of(
                        "sub", "google-sub-333",
                        "email", GOOGLE_USER_EMAIL,
                        "name", "Google User",
                        "picture", "https://avatar.example/pic.png",
                        "email_verified", true
                ),
                "sub"
        );
        OAuth2AuthenticationToken oauthToken = new OAuth2AuthenticationToken(
                oauth2User,
                List.of(new SimpleGrantedAuthority("ROLE_USER")),
                "google"
        );

        googleOAuthSuccessHandler.onAuthenticationSuccess(oauthReq, oauthRes, oauthToken);
        SecurityContextHolder.clearContext();

        assertThat(oauthSessionA.getAttribute(SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME))
                .isEqualTo(SessionCredentialFingerprint.compute(GOOGLE_USER_ID, null));

        // 2. Before password reset: Google OAuth2 session accesses protected route cleanly
        mockMvc.perform(get("/protected/browser-probe").session(oauthSessionA))
                .andExpect(status().isOk())
                .andExpect(content().string("browser-ok:" + GOOGLE_USER_EMAIL));

        // 3. Device B resets password (Google-only account transitions passwordHash: null -> BCrypt hash)
        String newHash = passwordEncoder.encode("GoogleNowHasPass1");
        accountStore.get(GOOGLE_USER_EMAIL).setPasswordHash(newHash);

        // 4. Device A's existing Google OAuth2 session is IMMEDIATELY revoked!
        mockMvc.perform(get("/protected/browser-probe").session(oauthSessionA))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?sessionRevoked"));
        assertThat(oauthSessionA.isInvalid()).isTrue();

        // 5. Re-logging in via Google OAuth2 binds the new credential fingerprint and succeeds!
        User googleDomainAfter = User.createGoogle(
                GOOGLE_USER_ID,
                new Email(GOOGLE_USER_EMAIL),
                "Google User",
                null,
                "google-sub-333",
                "google_handle",
                Instant.parse("2026-12-01T00:00:00Z")
        );
        googleDomainAfter.createPasswordHash(newHash);
        when(googleOAuthUserService.findOrCreateGoogleUser(any())).thenReturn(googleDomainAfter);

        MockHttpSession oauthSessionAfter = new MockHttpSession();
        MockHttpServletRequest oauthReqAfter = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        oauthReqAfter.setSession(oauthSessionAfter);
        googleOAuthSuccessHandler.onAuthenticationSuccess(oauthReqAfter, new MockHttpServletResponse(), oauthToken);
        SecurityContextHolder.clearContext();

        mockMvc.perform(get("/protected/browser-probe").session(oauthSessionAfter))
                .andExpect(status().isOk())
                .andExpect(content().string("browser-ok:" + GOOGLE_USER_EMAIL));
    }

    @Test
    @DisplayName("persisted HttpSession serialized across server restart is still revoked after password reset (durable, zero JVM-local registry)")
    void serializedSessionAcrossRestartStillRevokedAfterPasswordReset() throws Exception {
        MvcResult login = mockMvc.perform(post("/login")
                        .with(csrf())
                        .param("username", USER_A_EMAIL)
                        .param("password", "AliceOldPass1"))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        MockHttpSession originalSession = (MockHttpSession) login.getRequest().getSession(false);

        // Simulate Tomcat session serialization / restart into a brand new HttpSession
        Object serializedContext = roundTripSerialize(
                originalSession.getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY)
        );
        Object serializedFingerprint = roundTripSerialize(
                originalSession.getAttribute(SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME)
        );

        MockHttpSession restoredSessionAfterRestart = new MockHttpSession();
        restoredSessionAfterRestart.setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, serializedContext
        );
        restoredSessionAfterRestart.setAttribute(
                SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME, serializedFingerprint
        );

        // Works before reset
        mockMvc.perform(get("/protected/browser-probe").session(restoredSessionAfterRestart))
                .andExpect(status().isOk());

        // Password reset happens after restart
        accountStore.get(USER_A_EMAIL).setPasswordHash(passwordEncoder.encode("PostRestartPass2"));

        // Restored session is immediately revoked!
        mockMvc.perform(get("/protected/browser-probe").session(restoredSessionAfterRestart))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?sessionRevoked"));
        assertThat(restoredSessionAfterRestart.isInvalid()).isTrue();
    }

    @Test
    @DisplayName("persisted HttpSession without credential fingerprint (e.g., legacy pre-deploy session) fails closed")
    void legacyPersistedSessionWithoutFingerprintFailsClosed() throws Exception {
        SecurityContext legacyContext = SecurityContextHolder.createEmptyContext();
        legacyContext.setAuthentication(new UsernamePasswordAuthenticationToken(
                USER_A_EMAIL,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))
        ));
        MockHttpSession legacySession = new MockHttpSession();
        legacySession.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY, legacyContext);

        mockMvc.perform(get("/protected/browser-probe").session(legacySession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?sessionRevoked"));

        assertThat(legacySession.isInvalid()).isTrue();
        assertThat(ProtectedProbeController.PROTECTED_PAGE_HITS.get()).isZero();
    }

    @Test
    @DisplayName("unfingerprinted authentication without HttpSession fails closed on both browser and API routes")
    void unfingerprintedAuthenticationWithoutHttpSessionFailsClosed() throws Exception {
        UsernamePasswordAuthenticationToken unfingerprintedAuth = new UsernamePasswordAuthenticationToken(
                USER_A_EMAIL,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_USER"))
        );

        mockMvc.perform(get("/protected/browser-probe").with(authentication(unfingerprintedAuth)))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?sessionRevoked"));

        mockMvc.perform(get("/api/notifications/probe").with(authentication(unfingerprintedAuth)))
                .andExpect(status().isUnauthorized());

        assertThat(ProtectedProbeController.PROTECTED_PAGE_HITS.get()).isZero();
        assertThat(ProtectedProbeController.PROTECTED_API_HITS.get()).isZero();
    }

    @Test
    @DisplayName("concurrent login racing with password reset leaves zero valid old-password sessions once reset completes")
    void concurrentLoginRacingWithPasswordResetNeverLeavesUsableStaleSession() throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<MvcResult> loginFuture = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return mockMvc.perform(post("/login")
                                .with(csrf())
                                .param("username", USER_A_EMAIL)
                                .param("password", "AliceOldPass1"))
                        .andReturn();
            });
            Future<Void> resetFuture = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                accountStore.get(USER_A_EMAIL).setPasswordHash(passwordEncoder.encode("AliceRacedNewPass2"));
                return null;
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            MvcResult loginResult = loginFuture.get(5, TimeUnit.SECONDS);
            resetFuture.get(5, TimeUnit.SECONDS);

            // Regardless of thread scheduling: either login failed outright (/login?error),
            // OR login beat reset and bound FP_old, in which case the very next request MUST revoke the session!
            if ("/home".equals(loginResult.getResponse().getRedirectedUrl())) {
                MockHttpSession racedSession = (MockHttpSession) loginResult.getRequest().getSession(false);
                assertThat(racedSession).isNotNull();
                mockMvc.perform(get("/protected/browser-probe").session(racedSession))
                        .andExpect(status().is3xxRedirection())
                        .andExpect(redirectedUrl("/login?sessionRevoked"));
                assertThat(racedSession.isInvalid()).isTrue();
            } else {
                assertThat(loginResult.getResponse().getRedirectedUrl()).isEqualTo("/login?error");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private static UserJpaEntity entity(
            UUID id,
            String email,
            String displayName,
            String handle,
            String passwordHash,
            String status,
            UserRole role
    ) {
        UserJpaEntity e = new UserJpaEntity();
        e.setId(id.toString());
        e.setEmail(email);
        e.setDisplayName(displayName);
        e.setPublicHandle(handle);
        e.setPasswordHash(passwordHash);
        e.setStatus(status);
        e.setRole(role);
        return e;
    }

    private static Object roundTripSerialize(Object value) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ObjectOutputStream oos = new ObjectOutputStream(baos)) {
            oos.writeObject(value);
        }
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(baos.toByteArray()))) {
            return ois.readObject();
        }
    }
}
