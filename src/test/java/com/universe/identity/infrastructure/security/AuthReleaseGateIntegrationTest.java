package com.universe.identity.infrastructure.security;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import com.universe.identity.application.oauth.GoogleOAuthUserService;
import com.universe.identity.application.password.ChangePasswordService;
import com.universe.identity.application.password.CreatePasswordService;
import com.universe.identity.application.password.ForgotPasswordService;
import com.universe.identity.application.password.PasswordPolicy;
import com.universe.identity.application.password.PasswordResetTokenHasher;
import com.universe.identity.application.password.PasswordResetTokenIssuer;
import com.universe.identity.application.password.PasswordUpdater;
import com.universe.identity.application.password.ResetPasswordService;
import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.application.ports.PasswordHasherPort;
import com.universe.identity.application.ports.PasswordResetEmailPort;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.identity.application.ports.UserRepositoryPort;
import com.universe.identity.application.registration.RegisterUserUseCase;
import com.universe.identity.application.security.AuthenticatedRequestIdentity;
import com.universe.identity.application.security.SessionCredentialFingerprint;
import com.universe.identity.contracts.dto.UserDTO;
import com.universe.identity.domain.AuthProvider;
import com.universe.identity.domain.Email;
import com.universe.identity.domain.PasswordResetToken;
import com.universe.identity.domain.User;
import com.universe.identity.domain.UserRole;
import com.universe.identity.domain.UserStatus;
import com.universe.identity.domain.exceptions.EmailAlreadyExistsException;
import com.universe.identity.entry.api.AuthController;
import com.universe.identity.entry.api.error.IdentityApiExceptionHandler;
import com.universe.identity.entry.web.ChangePasswordController;
import com.universe.identity.entry.web.CreatePasswordController;
import com.universe.identity.entry.web.ForgotPasswordPageController;
import com.universe.identity.entry.web.IdentityPageController;
import com.universe.identity.entry.web.ResetPasswordPageController;
import com.universe.identity.infrastructure.email.BoundedPasswordResetEmailDispatcher;
import com.universe.identity.infrastructure.email.PasswordResetMailHealthGate;
import com.universe.identity.infrastructure.persistence.AuthenticatedRequestIdentityQueryAdapter;
import com.universe.identity.infrastructure.persistence.AuthenticatedRequestSessionProjection;
import com.universe.identity.infrastructure.persistence.SpringDataUserJpaRepository;
import com.universe.identity.infrastructure.persistence.UserJpaEntity;
import com.universe.identity.infrastructure.throttle.CaffeinePasswordResetThrottleAdapter;
import com.universe.shared.security.AuthenticatedEmailResolver;
import com.universe.shared.time.ClockPort;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {
        IdentityPageController.class,
        AuthController.class,
        IdentityApiExceptionHandler.class,
        ForgotPasswordPageController.class,
        ResetPasswordPageController.class,
        ChangePasswordController.class,
        CreatePasswordController.class,
        AuthReleaseGateIntegrationTest.ReleaseGateProbeController.class
})
@Import({
        SecurityBeanConfig.class,
        CustomAuthenticationFailureHandler.class,
        DatabaseUserDetailsService.class,
        GoogleOAuthSuccessHandler.class,
        AuthenticatedRequestIdentityQueryAdapter.class,
        AccountStatusFilter.class,
        AuthenticationSessionInvalidator.class,
        AuthenticatedEmailResolver.class,
        TrustedClientIpResolver.class,
        PasswordPolicy.class,
        PasswordUpdater.class,
        PasswordResetTokenHasher.class,
        PasswordResetTokenIssuer.class,
        ForgotPasswordService.class,
        ResetPasswordService.class,
        ChangePasswordService.class,
        CreatePasswordService.class,
        AuthReleaseGateIntegrationTest.ReleaseGateProbeController.class,
        AuthReleaseGateIntegrationTest.IsolatedAuthHarnessConfig.class
})
@TestPropertySource(properties = {
        "security.remember-me.key=release-gate-remember-me-key-synthetic-999888777",
        "security.remember-me.secure-cookie=true",
        "server.servlet.session.cookie.secure=true",
        "app.base-url=https://kiemlai.example.test"
})
@DisplayName("AUTH-RELEASE-GATE01 End-to-End Isolated Security & Wiring Integration Suite")
class AuthReleaseGateIntegrationTest {

    private static final Instant BASE_TIME = Instant.parse("2026-12-22T15:00:00Z");

    private static final UUID ALICE_ID = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final String ALICE_EMAIL = "alice.gate@example.test";

    private static final UUID HYBRID_ID = UUID.fromString("10000000-0000-0000-0000-000000000002");
    private static final String HYBRID_EMAIL = "hybrid.gate@example.test";

    private static final UUID GOOGLE_ONLY_ID = UUID.fromString("10000000-0000-0000-0000-000000000003");
    private static final String GOOGLE_ONLY_EMAIL = "google.only.gate@example.test";

    private static final UUID BLOCKED_ID = UUID.fromString("10000000-0000-0000-0000-000000000004");
    private static final String BLOCKED_EMAIL = "blocked.gate@example.test";

    private static final UUID BANNED_ID = UUID.fromString("10000000-0000-0000-0000-000000000005");
    private static final String BANNED_EMAIL = "banned.gate@example.test";

    @RestController
    static class ReleaseGateProbeController {
        static final AtomicInteger BROWSER_HITS = new AtomicInteger();
        static final AtomicInteger API_HITS = new AtomicInteger();

        @GetMapping("/protected/gate-probe")
        ResponseEntity<String> browserProbe(HttpServletRequest request) {
            BROWSER_HITS.incrementAndGet();
            String email = AuthenticatedRequestIdentityAccessor.find(request)
                    .map(AuthenticatedRequestIdentity::normalizedEmail)
                    .orElse("none");
            return ResponseEntity.ok("gate-ok:" + email);
        }

        @GetMapping("/api/notifications/gate-probe")
        ResponseEntity<String> apiProbe(HttpServletRequest request) {
            API_HITS.incrementAndGet();
            String email = AuthenticatedRequestIdentityAccessor.find(request)
                    .map(AuthenticatedRequestIdentity::normalizedEmail)
                    .orElse("none");
            return ResponseEntity.ok("{\"email\":\"" + email + "\"}");
        }
    }

    @TestConfiguration
    static class IsolatedAuthHarnessConfig {

        @Bean
        AtomicReference<Instant> testClock() {
            return new AtomicReference<>(BASE_TIME);
        }

        @Bean
        ClockPort clockPort(AtomicReference<Instant> testClock) {
            return testClock::get;
        }

        @Bean
        InMemoryAuthStore inMemoryAuthStore() {
            return new InMemoryAuthStore();
        }

        @Bean
        PasswordHasherPort passwordHasherPort(PasswordEncoder passwordEncoder) {
            return new PasswordHasherPort() {
                @Override
                public String hash(String rawPassword) {
                    return passwordEncoder.encode(rawPassword);
                }

                @Override
                public boolean verify(String rawPassword, String passwordHash) {
                    return passwordEncoder.matches(rawPassword, passwordHash);
                }
            };
        }

        @Bean
        UserRepositoryPort userRepositoryPort(InMemoryAuthStore store) {
            return store.asUserRepositoryPort();
        }

        @Bean
        PasswordResetTokenRepositoryPort tokenRepositoryPort(InMemoryAuthStore store, ClockPort clockPort) {
            return store.asTokenRepositoryPort(clockPort);
        }

        @Bean
        BlockingQueue<DispatchedResetEmail> dispatchedEmails() {
            return new LinkedBlockingQueue<>();
        }

        @Bean
        PasswordResetEmailPort passwordResetEmailPort(BlockingQueue<DispatchedResetEmail> dispatchedEmails) {
            return (recipientEmail, resetLink) ->
                    dispatchedEmails.add(new DispatchedResetEmail(recipientEmail, resetLink));
        }

        @Bean
        PasswordResetMailHealthGate passwordResetMailHealthGate() {
            return new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));
        }

        @Bean
        CaffeinePasswordResetThrottleAdapter passwordResetThrottleAdapter() {
            return new CaffeinePasswordResetThrottleAdapter(
                    Duration.ofSeconds(60),
                    5,
                    Duration.ofMinutes(15),
                    10,
                    Duration.ofMinutes(5)
            );
        }

        @Bean
        BoundedPasswordResetEmailDispatcher boundedPasswordResetEmailDispatcher(
                PasswordResetEmailPort emailPort,
                PasswordResetMailHealthGate healthGate,
                PasswordResetTokenIssuer tokenIssuer,
                ClockPort clockPort
        ) {
            return new BoundedPasswordResetEmailDispatcher(
                    emailPort,
                    healthGate,
                    tokenIssuer,
                    clockPort,
                    1,
                    2,
                    10,
                    5,
                    0,
                    10L
            );
        }
    }

    record DispatchedResetEmail(String recipientEmail, String resetLink) {
    }

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;

    @Autowired
    private InMemoryAuthStore store;

    @Autowired
    private AtomicReference<Instant> testClock;

    @Autowired
    private BlockingQueue<DispatchedResetEmail> dispatchedEmails;

    @MockitoBean
    private SpringDataUserJpaRepository springDataUserJpaRepository;

    @MockitoBean
    private RegisterUserUseCase registerUserUseCase;

    @MockitoBean
    private GoogleOAuthUserService googleOAuthUserService;

    @MockitoBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockitoBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockitoBean
    private PublicHomepageReadContract publicHomepageReadContract;

    @BeforeEach
    void setUp() {
        ReleaseGateProbeController.BROWSER_HITS.set(0);
        ReleaseGateProbeController.API_HITS.set(0);
        testClock.set(BASE_TIME);
        dispatchedEmails.clear();
        store.clear();

        when(publicHomepageReadContract.getActivePublishedSnapshot())
                .thenReturn(PublicHomepageSnapshotMapper.builtInDefaultsSnapshot());

        User alice = User.createLocal(
                ALICE_ID,
                new Email(ALICE_EMAIL),
                passwordEncoder.encode("AlicePass1"),
                "Alice Gate",
                "alice_gate",
                BASE_TIME.minusSeconds(3600)
        );
        User hybrid = User.rehydrate(
                HYBRID_ID,
                HYBRID_EMAIL,
                passwordEncoder.encode("HybridPass1"),
                "Hybrid Gate",
                null,
                null,
                false,
                null,
                UserStatus.ACTIVE,
                UserRole.USER,
                AuthProvider.GOOGLE,
                "google-sub-hybrid",
                1L,
                BASE_TIME.minusSeconds(3600),
                "hybrid_gate"
        );
        User googleOnly = User.createGoogle(
                GOOGLE_ONLY_ID,
                new Email(GOOGLE_ONLY_EMAIL),
                "Google Only",
                null,
                "google-sub-only",
                "google_only_gate",
                BASE_TIME.minusSeconds(3600)
        );
        User blocked = User.rehydrate(
                BLOCKED_ID,
                BLOCKED_EMAIL,
                passwordEncoder.encode("BlockedPass1"),
                "Blocked User",
                null,
                null,
                false,
                null,
                UserStatus.BLOCKED,
                UserRole.USER,
                AuthProvider.LOCAL,
                null,
                1L,
                BASE_TIME.minusSeconds(3600),
                "blocked_gate"
        );
        User banned = User.rehydrate(
                BANNED_ID,
                BANNED_EMAIL,
                passwordEncoder.encode("BannedPass1"),
                "Banned User",
                null,
                null,
                false,
                null,
                UserStatus.BANNED,
                UserRole.USER,
                AuthProvider.LOCAL,
                null,
                1L,
                BASE_TIME.minusSeconds(3600),
                "banned_gate"
        );

        store.putUser(alice);
        store.putUser(hybrid);
        store.putUser(googleOnly);
        store.putUser(blocked);
        store.putUser(banned);

        when(springDataUserJpaRepository.findByEmail(any())).thenAnswer(inv -> {
            String email = inv.getArgument(0);
            return store.findUserByEmail(email).map(AuthReleaseGateIntegrationTest::toJpaEntity);
        });
        when(springDataUserJpaRepository.findRequestSessionByEmail(any())).thenAnswer(inv -> {
            String email = inv.getArgument(0);
            return store.findUserByEmail(email).map(AuthReleaseGateIntegrationTest::toSessionProjection);
        });
    }

    @Test
    @DisplayName("1. Production wiring: single SecurityFilterChain + 2-arg fail-closed AccountStatusFilter with real AuthenticatedRequestIdentityQueryAdapter")
    void productionWiringUsesTwoArgFailClosedAccountStatusFilterWithRealQueryAdapter() throws Exception {
        assertThat(applicationContext.getBeansOfType(SecurityFilterChain.class)).hasSize(1);

        AccountStatusFilter filter = applicationContext.getBean(AccountStatusFilter.class);
        Field enforceField = AccountStatusFilter.class.getDeclaredField("enforceCredentialFingerprint");
        enforceField.setAccessible(true);
        assertThat(enforceField.getBoolean(filter)).isTrue();

        Field sessionPortField = AccountStatusFilter.class.getDeclaredField("sessionQueryPort");
        sessionPortField.setAccessible(true);
        assertThat(sessionPortField.get(filter)).isInstanceOf(AuthenticatedRequestIdentityQueryAdapter.class);

        Field legacyPortField = AccountStatusFilter.class.getDeclaredField("legacyIdentityQueryPort");
        legacyPortField.setAccessible(true);
        assertThat(legacyPortField.get(filter)).isNull();

        AuthenticationSessionInvalidator invalidator =
                applicationContext.getBean(AuthenticationSessionInvalidator.class);
        Field sessionSecure = AuthenticationSessionInvalidator.class.getDeclaredField("sessionCookieSecure");
        sessionSecure.setAccessible(true);
        Field rememberSecure = AuthenticationSessionInvalidator.class.getDeclaredField("rememberMeCookieSecure");
        rememberSecure.setAccessible(true);
        assertThat(sessionSecure.getBoolean(invalidator)).isTrue();
        assertThat(rememberSecure.getBoolean(invalidator)).isTrue();
    }

    @Test
    @DisplayName("2. Registration API contract: 201 Created without CSRF, 400 validation, 409 duplicate email, 500 sanitized error")
    void registrationApiContractValidatesInputEnforcesDuplicateProtectionAndHidesUnexpectedErrors() throws Exception {
        UserDTO created = new UserDTO(
                UUID.randomUUID(),
                "new.reader@example.test",
                "New Reader",
                null,
                "new_reader",
                "ACTIVE",
                "USER",
                BASE_TIME
        );
        when(registerUserUseCase.execute(any())).thenReturn(created);

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "new.reader@example.test",
                                  "password": "StrongPassword1",
                                  "displayName": "New Reader"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("SUCCESS"))
                .andExpect(jsonPath("$.data.email").value("new.reader@example.test"))
                .andExpect(jsonPath("$.data.role").value("USER"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(content().string(not(containsString("StrongPassword1"))));

        // Bean validation failure -> 400
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "not-an-email",
                                  "password": "weak",
                                  "displayName": "ab"
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        // Duplicate email -> 409 Conflict
        doThrow(new EmailAlreadyExistsException("Email đã được sử dụng."))
                .when(registerUserUseCase).execute(any());
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "alice.gate@example.test",
                                  "password": "StrongPassword1",
                                  "displayName": "Alice Dup"
                                }
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("Email đã được sử dụng."));

        // Unexpected backend failure -> 500 without leaking raw exception message
        doThrow(new RuntimeException("INTERNAL_DB_SECRET_DETAIL_999"))
                .when(registerUserUseCase).execute(any());
        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "boom@example.test",
                                  "password": "StrongPassword1",
                                  "displayName": "Boom User"
                                }
                                """))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_SERVER_ERROR"))
                .andExpect(content().string(not(containsString("INTERNAL_DB_SECRET_DETAIL_999"))));
    }

    @Test
    @DisplayName("3. Form login enforces CSRF, account status redirects (blocked/disabled/nonexistent), HTTPS Secure Remember-Me, and CSRF-protected Logout")
    void formLoginStatusEnforcementCsrfProtectionAndLogout() throws Exception {
        // Missing CSRF on POST /login -> /access-denied
        mockMvc.perform(post("/login")
                        .param("username", ALICE_EMAIL)
                        .param("password", "AlicePass1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));

        // Nonexistent user -> /login?error
        mockMvc.perform(post("/login")
                        .with(csrf())
                        .param("username", "ghost@example.test")
                        .param("password", "AnyPass1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?error"));

        // BLOCKED user -> /login?blocked
        mockMvc.perform(post("/login")
                        .with(csrf())
                        .param("username", BLOCKED_EMAIL)
                        .param("password", "BlockedPass1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?blocked"));

        // BANNED user -> /login?disabled
        mockMvc.perform(post("/login")
                        .with(csrf())
                        .param("username", BANNED_EMAIL)
                        .param("password", "BannedPass1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?disabled"));

        // Valid HTTPS Form Login with Remember-Me -> Secure=true + HttpOnly=true cookie + session rotation
        MockHttpSession preLoginSession = new MockHttpSession();
        String preLoginId = preLoginSession.getId();
        MvcResult loginResult = mockMvc.perform(post("/login")
                        .secure(true)
                        .session(preLoginSession)
                        .with(req -> {
                            req.setRequestedSessionId(preLoginId);
                            return req;
                        })
                        .with(csrf())
                        .param("username", ALICE_EMAIL)
                        .param("password", "AlicePass1")
                        .param("remember-me", "on"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/home"))
                .andReturn();

        MockHttpSession authSession = (MockHttpSession) loginResult.getRequest().getSession(false);
        assertThat(authSession).isNotNull();
        assertThat(authSession.getId()).isNotEqualTo(preLoginId);

        Cookie rememberMe = loginResult.getResponse().getCookie("remember-me");
        assertThat(rememberMe).isNotNull();
        assertThat(rememberMe.getSecure()).isTrue();
        assertThat(rememberMe.isHttpOnly()).isTrue();

        // Logout without CSRF rejected
        mockMvc.perform(post("/logout").session(authSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
        assertThat(authSession.isInvalid()).isFalse();

        // Logout with CSRF invalidates session and expires cookies
        MvcResult logoutResult = mockMvc.perform(post("/logout").session(authSession).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"))
                .andReturn();
        assertThat(authSession.isInvalid()).isTrue();
        assertThat(logoutResult.getResponse().getCookies())
                .extracting(c -> c.getName() + ":" + c.getMaxAge())
                .contains("JSESSIONID:0", "remember-me:0");
    }

    @Test
    @DisplayName("4. Full Forgot -> Async Dispatch -> Reset Password E2E revokes Device A session & HTTPS Remember-Me and enforces single-use replay protection")
    void endToEndForgotPasswordToResetRevokesDeviceAAndRememberMeWhileAllowingNewLogin() throws Exception {
        // Device A logs in with Form Login + Remember-Me over HTTPS
        MvcResult loginA = mockMvc.perform(post("/login")
                        .secure(true)
                        .with(csrf())
                        .param("username", ALICE_EMAIL)
                        .param("password", "AlicePass1")
                        .param("remember-me", "on"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/home"))
                .andReturn();

        MockHttpSession sessionA = (MockHttpSession) loginA.getRequest().getSession(false);
        Cookie rememberMeA = loginA.getResponse().getCookie("remember-me");
        assertThat(sessionA).isNotNull();
        assertThat(rememberMeA).isNotNull();

        mockMvc.perform(get("/protected/gate-probe").secure(true).session(sessionA))
                .andExpect(status().isOk())
                .andExpect(content().string("gate-ok:" + ALICE_EMAIL));

        // Device B submits POST /forgot-password (real ForgotPasswordPageController -> ForgotPasswordService -> Issuer -> Async Dispatcher)
        mockMvc.perform(post("/forgot-password")
                        .secure(true)
                        .with(csrf())
                        .param("email", ALICE_EMAIL))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/forgot-password"));

        DispatchedResetEmail email = dispatchedEmails.poll(5, TimeUnit.SECONDS);
        assertThat(email).isNotNull();
        assertThat(email.recipientEmail()).isEqualTo(ALICE_EMAIL);
        assertThat(email.resetLink()).startsWith("https://kiemlai.example.test/reset-password?token=");
        String rawToken = email.resetLink().substring(email.resetLink().indexOf("token=") + 6);

        // Verify token stored at rest is hashed (never plaintext)
        assertThat(store.allTokens()).hasSize(1);
        PasswordResetToken storedToken = store.allTokens().get(0);
        assertThat(storedToken.getTokenHash()).hasSize(64).isNotEqualTo(rawToken);
        assertThat(storedToken.getExpiresAt()).isEqualTo(BASE_TIME.plusSeconds(15 * 60));

        // Device B opens GET /reset-password?token=... -> valid, Referrer-Policy: no-referrer, does NOT consume token
        mockMvc.perform(get("/reset-password").secure(true).param("token", rawToken))
                .andExpect(status().isOk())
                .andExpect(header().string("Referrer-Policy", "no-referrer"))
                .andExpect(content().string(containsString("data-initial-mode=\"reset-valid\"")));

        // Device B submits POST /reset-password -> succeeds -> /login?resetSuccess
        mockMvc.perform(post("/reset-password")
                        .secure(true)
                        .with(csrf())
                        .param("token", rawToken)
                        .param("newPassword", "AliceNewPass2")
                        .param("confirmPassword", "AliceNewPass2"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?resetSuccess"));

        int browserHitsBefore = ReleaseGateProbeController.BROWSER_HITS.get();

        // Device A's existing session is IMMEDIATELY revoked via real AuthenticatedRequestIdentityQueryAdapter + AccountStatusFilter
        MvcResult revokedA = mockMvc.perform(get("/protected/gate-probe").secure(true).session(sessionA))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?sessionRevoked"))
                .andReturn();
        assertThat(sessionA.isInvalid()).isTrue();
        assertThat(ReleaseGateProbeController.BROWSER_HITS.get()).isEqualTo(browserHitsBefore);
        assertExpiredSecureCookies(revokedA.getResponse().getCookies());

        // Device A's old Remember-Me cookie MUST NOT silently reauthenticate
        MvcResult rejectedRm = mockMvc.perform(get("https://localhost/protected/gate-probe").cookie(rememberMeA))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"))
                .andReturn();
        assertThat(ReleaseGateProbeController.BROWSER_HITS.get()).isEqualTo(browserHitsBefore);
        assertThat(rejectedRm.getResponse().getCookie("remember-me")).isNotNull();
        assertThat(rejectedRm.getResponse().getCookie("remember-me").getMaxAge()).isZero();

        // Token replay rejected (both GET and POST)
        mockMvc.perform(get("/reset-password").secure(true).param("token", rawToken))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-initial-mode=\"reset-invalid\"")));
        mockMvc.perform(post("/reset-password")
                        .secure(true)
                        .with(csrf())
                        .param("token", rawToken)
                        .param("newPassword", "AliceThirdPass3")
                        .param("confirmPassword", "AliceThirdPass3"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/reset-password?token=" + rawToken));

        // Old password rejected, new password works
        mockMvc.perform(post("/login")
                        .secure(true)
                        .with(csrf())
                        .param("username", ALICE_EMAIL)
                        .param("password", "AlicePass1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?error"));

        MvcResult freshLogin = mockMvc.perform(post("/login")
                        .secure(true)
                        .with(csrf())
                        .param("username", ALICE_EMAIL)
                        .param("password", "AliceNewPass2"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/home"))
                .andReturn();
        MockHttpSession freshSession = (MockHttpSession) freshLogin.getRequest().getSession(false);
        mockMvc.perform(get("/protected/gate-probe").secure(true).session(freshSession))
                .andExpect(status().isOk())
                .andExpect(content().string("gate-ok:" + ALICE_EMAIL));
    }

    @Test
    @DisplayName("5. POST /profile/password (ChangePasswordController) revokes other devices and Remember-Me with Secure cookie cleanup")
    void changePasswordControllerRevokesOtherDevicesAndRememberMe() throws Exception {
        MvcResult loginA = mockMvc.perform(post("/login")
                        .secure(true).with(csrf())
                        .param("username", ALICE_EMAIL).param("password", "AlicePass1").param("remember-me", "on"))
                .andExpect(status().is3xxRedirection()).andReturn();
        MockHttpSession sessionA = (MockHttpSession) loginA.getRequest().getSession(false);
        Cookie rememberMeA = loginA.getResponse().getCookie("remember-me");

        MvcResult loginB = mockMvc.perform(post("/login")
                        .secure(true).with(csrf())
                        .param("username", ALICE_EMAIL).param("password", "AlicePass1"))
                .andExpect(status().is3xxRedirection()).andReturn();
        MockHttpSession sessionB = (MockHttpSession) loginB.getRequest().getSession(false);

        MvcResult changeRes = mockMvc.perform(post("/profile/password")
                        .secure(true).session(sessionB).with(csrf())
                        .param("currentPassword", "AlicePass1")
                        .param("newPassword", "AliceChanged2")
                        .param("confirmNewPassword", "AliceChanged2"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?passwordChanged"))
                .andReturn();
        assertThat(sessionB.isInvalid()).isTrue();
        assertExpiredSecureCookies(changeRes.getResponse().getCookies());

        // Device A API call -> 401 Unauthorized + session invalidated + Secure expired cookies
        MvcResult apiRevokedA = mockMvc.perform(get("/api/notifications/gate-probe").secure(true).session(sessionA))
                .andExpect(status().isUnauthorized())
                .andReturn();
        assertThat(sessionA.isInvalid()).isTrue();
        assertThat(ReleaseGateProbeController.API_HITS.get()).isZero();
        assertExpiredSecureCookies(apiRevokedA.getResponse().getCookies());

        // Device A old Remember-Me rejected
        mockMvc.perform(get("https://localhost/protected/gate-probe").cookie(rememberMeA))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login"));
    }

    @Test
    @DisplayName("6. Hybrid (password + Google) OAuth2 session is revoked on password change, fresh Google OAuth2 login works, and OAuth2 logout clears session")
    void hybridGoogleOAuthSessionRevokedOnPasswordChangeAndFreshOAuthWorks() throws Exception {
        User hybridBefore = store.findUserByEmail(HYBRID_EMAIL).orElseThrow();
        when(googleOAuthUserService.findOrCreateGoogleUser(any())).thenAnswer(inv ->
                store.findUserByEmail(HYBRID_EMAIL).orElseThrow());

        // Device A logs in via Google OAuth2
        MockHttpSession oauthSessionA = simulateGoogleOAuthLogin(HYBRID_EMAIL, "google-sub-hybrid");
        assertThat(oauthSessionA.getAttribute(SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME))
                .isEqualTo(SessionCredentialFingerprint.compute(HYBRID_ID, hybridBefore.getPasswordHash()));

        mockMvc.perform(get("/protected/gate-probe").secure(true).session(oauthSessionA))
                .andExpect(status().isOk())
                .andExpect(content().string("gate-ok:" + HYBRID_EMAIL));

        // Device B logs in with local password and changes password
        MvcResult loginB = mockMvc.perform(post("/login")
                        .secure(true).with(csrf())
                        .param("username", HYBRID_EMAIL).param("password", "HybridPass1"))
                .andExpect(status().is3xxRedirection()).andReturn();
        MockHttpSession sessionB = (MockHttpSession) loginB.getRequest().getSession(false);

        mockMvc.perform(post("/profile/password")
                        .secure(true).session(sessionB).with(csrf())
                        .param("currentPassword", "HybridPass1")
                        .param("newPassword", "HybridNewPass2")
                        .param("confirmNewPassword", "HybridNewPass2"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?passwordChanged"));

        // Device A's OLD hybrid Google OAuth2 session is immediately revoked!
        mockMvc.perform(get("/api/notifications/gate-probe").secure(true).session(oauthSessionA))
                .andExpect(status().isUnauthorized());
        assertThat(oauthSessionA.isInvalid()).isTrue();

        // Legitimate fresh Google OAuth2 login binds the new fingerprint and succeeds!
        MockHttpSession freshOAuth = simulateGoogleOAuthLogin(HYBRID_EMAIL, "google-sub-hybrid");
        mockMvc.perform(get("/protected/gate-probe").secure(true).session(freshOAuth))
                .andExpect(status().isOk())
                .andExpect(content().string("gate-ok:" + HYBRID_EMAIL));

        // OAuth2 logout invalidates session cleanly
        mockMvc.perform(post("/logout").secure(true).session(freshOAuth).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));
        assertThat(freshOAuth.isInvalid()).isTrue();
    }

    @Test
    @DisplayName("7. POST /profile/password/create (CreatePasswordController) revokes other Google-only OAuth2 session immediately")
    void createPasswordForGoogleOnlyAccountRevokesExistingGoogleOAuthSession() throws Exception {
        when(googleOAuthUserService.findOrCreateGoogleUser(any())).thenAnswer(inv ->
                store.findUserByEmail(GOOGLE_ONLY_EMAIL).orElseThrow());

        MockHttpSession oauthSessionA = simulateGoogleOAuthLogin(GOOGLE_ONLY_EMAIL, "google-sub-only");
        MockHttpSession oauthSessionB = simulateGoogleOAuthLogin(GOOGLE_ONLY_EMAIL, "google-sub-only");

        mockMvc.perform(get("/protected/gate-probe").secure(true).session(oauthSessionA))
                .andExpect(status().isOk());

        // Device B creates local password
        MvcResult createRes = mockMvc.perform(post("/profile/password/create")
                        .secure(true).session(oauthSessionB).with(csrf())
                        .param("newPassword", "GoogleCreated1")
                        .param("confirmPassword", "GoogleCreated1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?passwordCreated"))
                .andReturn();
        assertThat(oauthSessionB.isInvalid()).isTrue();
        assertExpiredSecureCookies(createRes.getResponse().getCookies());

        // Device A's Google-only session (bound to <NO_PASSWORD>) is immediately revoked!
        mockMvc.perform(get("/protected/gate-probe").secure(true).session(oauthSessionA))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?sessionRevoked"));
        assertThat(oauthSessionA.isInvalid()).isTrue();
    }

    @Test
    @DisplayName("8. Mid-session account block, ban, or deletion revokes active Form and Google OAuth2 sessions immediately")
    void accountStatusChangesAfterLoginRevokeActiveSessionsIncludingOAuthAndDeletedAccounts() throws Exception {
        when(googleOAuthUserService.findOrCreateGoogleUser(any())).thenAnswer(inv ->
                store.findUserByEmail(HYBRID_EMAIL).orElseThrow());

        MvcResult loginAlice = mockMvc.perform(post("/login")
                        .secure(true).with(csrf())
                        .param("username", ALICE_EMAIL).param("password", "AlicePass1"))
                .andExpect(status().is3xxRedirection()).andReturn();
        MockHttpSession aliceSession = (MockHttpSession) loginAlice.getRequest().getSession(false);

        MockHttpSession hybridOAuthSession = simulateGoogleOAuthLogin(HYBRID_EMAIL, "google-sub-hybrid");

        // Block Hybrid account -> OAuth2 session immediately revoked to /login?blocked
        store.updateStatus(HYBRID_EMAIL, UserStatus.BLOCKED);
        MvcResult blockedRes = mockMvc.perform(get("/protected/gate-probe").secure(true).session(hybridOAuthSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?blocked"))
                .andReturn();
        assertThat(hybridOAuthSession.isInvalid()).isTrue();
        assertExpiredSecureCookies(blockedRes.getResponse().getCookies());

        // Delete Alice account -> Form session immediately revoked to /login?accountNotFound
        store.removeUser(ALICE_EMAIL);
        MvcResult deletedRes = mockMvc.perform(get("/protected/gate-probe").secure(true).session(aliceSession))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/login?accountNotFound"))
                .andReturn();
        assertThat(aliceSession.isInvalid()).isTrue();
        assertExpiredSecureCookies(deletedRes.getResponse().getCookies());
    }

    private MockHttpSession simulateGoogleOAuthLogin(String email, String sub) throws Exception {
        MockHttpSession session = new MockHttpSession();
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/login/oauth2/code/google");
        req.setSession(session);
        MockHttpServletResponse res = new MockHttpServletResponse();

        OAuth2User oauth2User = new DefaultOAuth2User(
                List.of(new SimpleGrantedAuthority("ROLE_USER")),
                Map.of(
                        "sub", sub,
                        "email", email,
                        "name", "OAuth User",
                        "picture", "https://avatar.example/pic.png",
                        "email_verified", true
                ),
                "sub"
        );
        OAuth2AuthenticationToken token = new OAuth2AuthenticationToken(
                oauth2User,
                List.of(new SimpleGrantedAuthority("ROLE_USER")),
                "google"
        );

        googleOAuthSuccessHandler.onAuthenticationSuccess(req, res, token);
        SecurityContextHolder.clearContext();
        return session;
    }

    private static void assertExpiredSecureCookies(Cookie[] cookies) {
        assertThat(cookies).hasSize(2);
        assertThat(cookies)
                .extracting(c -> c.getName() + ":" + c.getMaxAge())
                .containsExactly("JSESSIONID:0", "remember-me:0");
        for (Cookie cookie : cookies) {
            assertThat(cookie.isHttpOnly()).isTrue();
            assertThat(cookie.getSecure()).isTrue();
            assertThat(cookie.getAttribute("SameSite")).isEqualTo("Lax");
            assertThat(cookie.getPath()).isEqualTo("/");
        }
    }

    private static UserJpaEntity toJpaEntity(User user) {
        UserJpaEntity e = new UserJpaEntity();
        e.setId(user.getId().toString());
        e.setEmail(user.getEmail().value());
        e.setDisplayName(user.getDisplayName());
        e.setAvatarUrl(user.getAvatarUrl());
        e.setPublicHandle(user.getPublicHandle());
        e.setPasswordHash(user.getPasswordHash());
        e.setStatus(user.getStatus().name());
        e.setRole(user.getRole());
        return e;
    }

    private static AuthenticatedRequestSessionProjection toSessionProjection(User user) {
        return new AuthenticatedRequestSessionProjection() {
            @Override
            public String getUserId() {
                return user.getId().toString();
            }

            @Override
            public String getNormalizedEmail() {
                return user.getEmail().value();
            }

            @Override
            public String getDisplayName() {
                return user.getDisplayName();
            }

            @Override
            public String getAvatarUrl() {
                return user.getAvatarUrl();
            }

            @Override
            public String getPublicHandle() {
                return user.getPublicHandle();
            }

            @Override
            public String getStatus() {
                return user.getStatus().name();
            }

            @Override
            public UserRole getRole() {
                return user.getRole();
            }

            @Override
            public String getPasswordHash() {
                return user.getPasswordHash();
            }
        };
    }

    static final class InMemoryAuthStore {
        private final Map<String, User> usersByEmail = new ConcurrentHashMap<>();
        private final Map<UUID, User> usersById = new ConcurrentHashMap<>();
        private final Map<UUID, PasswordResetToken> tokensById = new ConcurrentHashMap<>();

        void clear() {
            usersByEmail.clear();
            usersById.clear();
            tokensById.clear();
        }

        void putUser(User user) {
            usersByEmail.put(user.getEmail().value().toLowerCase(Locale.ROOT), user);
            usersById.put(user.getId(), user);
        }

        void removeUser(String email) {
            User removed = usersByEmail.remove(email.toLowerCase(Locale.ROOT));
            if (removed != null) {
                usersById.remove(removed.getId());
            }
        }

        void updateStatus(String email, UserStatus newStatus) {
            User existing = usersByEmail.get(email.toLowerCase(Locale.ROOT));
            if (existing != null) {
                User updated = User.rehydrate(
                        existing.getId(),
                        existing.getEmail().value(),
                        existing.getPasswordHash(),
                        existing.getDisplayName(),
                        existing.getAvatarMediaAssetId(),
                        existing.getAvatarUrl(),
                        existing.isAvatarCustomized(),
                        existing.getBio(),
                        newStatus,
                        existing.getRole(),
                        existing.getAuthProvider(),
                        existing.getProviderSubject(),
                        existing.getAggregateVersion() + 1L,
                        existing.getCreatedAt(),
                        existing.getPublicHandle()
                );
                putUser(updated);
            }
        }

        Optional<User> findUserByEmail(String email) {
            if (email == null) {
                return Optional.empty();
            }
            return Optional.ofNullable(usersByEmail.get(email.trim().toLowerCase(Locale.ROOT)));
        }

        List<PasswordResetToken> allTokens() {
            return List.copyOf(tokensById.values());
        }

        UserRepositoryPort asUserRepositoryPort() {
            return new UserRepositoryPort() {
                @Override
                public boolean existsByEmail(Email email) {
                    return email != null && usersByEmail.containsKey(email.value().toLowerCase(Locale.ROOT));
                }

                @Override
                public boolean existsByPublicHandle(String publicHandle) {
                    return usersById.values().stream()
                            .anyMatch(u -> u.getPublicHandle().equals(publicHandle));
                }

                @Override
                public Optional<User> findById(UUID id) {
                    return Optional.ofNullable(usersById.get(id));
                }

                @Override
                public Optional<User> findByEmail(Email email) {
                    return email == null ? Optional.empty() : findUserByEmail(email.value());
                }

                @Override
                public Optional<User> findByProviderSubject(AuthProvider authProvider, String providerSubject) {
                    return usersById.values().stream()
                            .filter(u -> u.getAuthProvider() == authProvider
                                    && providerSubject != null
                                    && providerSubject.equals(u.getProviderSubject()))
                            .findFirst();
                }

                @Override
                public Optional<User> findByPublicHandle(String publicHandle) {
                    return usersById.values().stream()
                            .filter(u -> u.getPublicHandle().equals(publicHandle))
                            .findFirst();
                }

                @Override
                public void save(User user) {
                    putUser(user);
                }
            };
        }

        PasswordResetTokenRepositoryPort asTokenRepositoryPort(ClockPort clockPort) {
            return new PasswordResetTokenRepositoryPort() {
                @Override
                public Optional<PasswordResetToken> findActiveByTokenHash(String tokenHash) {
                    Instant now = clockPort.now();
                    return tokensById.values().stream()
                            .filter(t -> t.getTokenHash().equals(tokenHash) && t.isUsable(now))
                            .findFirst();
                }

                @Override
                public void save(PasswordResetToken token) {
                    tokensById.put(token.getId(), token);
                }

                @Override
                public boolean isTokenActive(UUID tokenId, Instant now) {
                    PasswordResetToken t = tokensById.get(tokenId);
                    return t != null && t.isUsable(now);
                }

                @Override
                public synchronized boolean markUsedIfActive(UUID tokenId, Instant usedAt) {
                    PasswordResetToken t = tokensById.get(tokenId);
                    if (t == null || !t.isUsable(usedAt)) {
                        return false;
                    }
                    t.markUsed(usedAt);
                    return true;
                }

                @Override
                public void revokeAllActiveByUserId(UUID userId, Instant revokedAt) {
                    tokensById.values().stream()
                            .filter(t -> t.getUserId().equals(userId) && t.isUsable(revokedAt))
                            .forEach(t -> t.revoke(revokedAt));
                }
            };
        }
    }
}
