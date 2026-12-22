package com.universe.identity.infrastructure.security;

import com.universe.identity.application.ports.AuthenticatedRequestIdentityQueryPort;
import com.universe.identity.application.ports.AuthenticatedRequestSessionQueryPort;
import com.universe.identity.application.security.AuthenticatedRequestIdentity;
import com.universe.identity.application.security.AuthenticatedRequestSessionSnapshot;
import com.universe.identity.application.security.SessionCredentialFingerprint;
import com.universe.identity.domain.UserRole;
import com.universe.identity.domain.UserStatus;

import jakarta.servlet.FilterChain;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.RememberMeAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AccountStatusFilterTest {

    private static final String EMAIL = "reader@universe.local";

    private final AuthenticatedRequestIdentityQueryPort queryPort =
            mock(AuthenticatedRequestIdentityQueryPort.class);

    private final AccountStatusFilter filter = new AccountStatusFilter(queryPort);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void activeAccountWithMatchingRoleAttachesSnapshotAndContinues() throws Exception {
        AuthenticatedRequestIdentity identity = identity(UserStatus.ACTIVE, UserRole.USER);
        when(queryPort.findByEmail(EMAIL)).thenReturn(Optional.of(identity));
        authenticate("ROLE_USER");
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        filter.doFilter(request, response, recordingChain(continued));

        assertThat(continued).isTrue();
        assertThat(AuthenticatedRequestIdentityAccessor.find(request)).contains(identity);
        verify(queryPort).findByEmail(EMAIL);
    }

    @Test
    void missingAccountPreservesInvalidationAndRedirectWithoutSnapshot() throws Exception {
        when(queryPort.findByEmail(EMAIL)).thenReturn(Optional.empty());
        authenticate("ROLE_USER");
        MockHttpServletRequest request = requestWithSession();
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        filter.doFilter(request, response, recordingChain(continued));

        assertRejected(request, response, continued, "/login?accountNotFound");
    }

    @Test
    void blockedAccountPreservesBlockedRedirectWithoutSnapshot() throws Exception {
        when(queryPort.findByEmail(EMAIL))
                .thenReturn(Optional.of(identity(UserStatus.BLOCKED, UserRole.USER)));
        authenticate("ROLE_USER");
        MockHttpServletRequest request = requestWithSession();
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        filter.doFilter(request, response, recordingChain(continued));

        assertRejected(request, response, continued, "/login?blocked");
    }

    @ParameterizedTest
    @EnumSource(value = UserStatus.class, names = {"UNVERIFIED", "BANNED"})
    void otherNonActiveAccountPreservesDisabledRedirectWithoutSnapshot(
            UserStatus status
    ) throws Exception {
        when(queryPort.findByEmail(EMAIL))
                .thenReturn(Optional.of(identity(status, UserRole.USER)));
        authenticate("ROLE_USER");
        MockHttpServletRequest request = requestWithSession();
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        filter.doFilter(request, response, recordingChain(continued));

        assertRejected(request, response, continued, "/login?disabled");
    }

    @Test
    void roleMismatchPreservesPermissionsChangedRedirectWithoutSnapshot() throws Exception {
        when(queryPort.findByEmail(EMAIL))
                .thenReturn(Optional.of(identity(UserStatus.ACTIVE, UserRole.ADMIN)));
        authenticate("ROLE_USER");
        MockHttpServletRequest request = requestWithSession();
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        filter.doFilter(request, response, recordingChain(continued));

        assertRejected(request, response, continued, "/login?permissionsChanged");
    }

    @Test
    void anonymousRequestDoesNotQueryOrAttachIdentity() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new AnonymousAuthenticationToken(
                        "key",
                        "anonymous",
                        List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))
                )
        );
        MockHttpServletRequest request = new MockHttpServletRequest();
        AtomicBoolean continued = new AtomicBoolean();

        filter.doFilter(
                request,
                new MockHttpServletResponse(),
                recordingChain(continued)
        );

        assertThat(continued).isTrue();
        assertThat(AuthenticatedRequestIdentityAccessor.find(request)).isEmpty();
        verifyNoInteractions(queryPort);
    }

    @Test
    void mismatchedSessionCredentialFingerprintRejectsBrowserWithSessionRevokedRedirect() throws Exception {
        AuthenticatedRequestSessionQueryPort sessionPort = mock(AuthenticatedRequestSessionQueryPort.class);
        AuthenticatedRequestIdentity identity = identity(UserStatus.ACTIVE, UserRole.USER);
        String oldFp = SessionCredentialFingerprint.compute(identity.userId(), "$2a$10$oldHash");
        String newFp = SessionCredentialFingerprint.compute(identity.userId(), "$2a$10$newHash");
        when(sessionPort.findSessionSnapshotByEmail(EMAIL))
                .thenReturn(Optional.of(new AuthenticatedRequestSessionSnapshot(identity, newFp)));

        AccountStatusFilter sessionFilter = new AccountStatusFilter(
                sessionPort,
                new AuthenticationSessionInvalidator()
        );
        authenticate("ROLE_USER");
        MockHttpServletRequest request = requestWithSession();
        request.setRequestURI("/profile");
        request.getSession(false).setAttribute(SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME, oldFp);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        sessionFilter.doFilter(request, response, recordingChain(continued));

        assertThat(continued).isFalse();
        assertThat(response.getRedirectedUrl()).isEqualTo("/login?sessionRevoked");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(AuthenticatedRequestIdentityAccessor.find(request)).isEmpty();
        assertThat(request.getSession(false)).isNull();
        assertExpiredAuthenticationCookies(response);
    }

    @Test
    void mismatchedSessionCredentialFingerprintRejectsApiRequestWithHttp401() throws Exception {
        AuthenticatedRequestSessionQueryPort sessionPort = mock(AuthenticatedRequestSessionQueryPort.class);
        AuthenticatedRequestIdentity identity = identity(UserStatus.ACTIVE, UserRole.USER);
        String oldFp = SessionCredentialFingerprint.compute(identity.userId(), "$2a$10$oldHash");
        String newFp = SessionCredentialFingerprint.compute(identity.userId(), "$2a$10$newHash");
        when(sessionPort.findSessionSnapshotByEmail(EMAIL))
                .thenReturn(Optional.of(new AuthenticatedRequestSessionSnapshot(identity, newFp)));

        AccountStatusFilter sessionFilter = new AccountStatusFilter(
                sessionPort,
                new AuthenticationSessionInvalidator()
        );
        authenticate("ROLE_USER");
        MockHttpServletRequest request = requestWithSession();
        request.setRequestURI("/api/notifications");
        request.getSession(false).setAttribute(SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME, oldFp);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        sessionFilter.doFilter(request, response, recordingChain(continued));

        assertThat(continued).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getRedirectedUrl()).isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(request.getSession(false)).isNull();
        assertExpiredAuthenticationCookies(response);
    }

    @Test
    void rememberMeVerifiedPrincipalBindsFingerprintOntoSessionAndSucceeds() throws Exception {
        AuthenticatedRequestSessionQueryPort sessionPort = mock(AuthenticatedRequestSessionQueryPort.class);
        AuthenticatedRequestIdentity identity = identity(UserStatus.ACTIVE, UserRole.USER);
        String currentFp = SessionCredentialFingerprint.compute(identity.userId(), "$2a$10$currentHash");
        when(sessionPort.findSessionSnapshotByEmail(EMAIL))
                .thenReturn(Optional.of(new AuthenticatedRequestSessionSnapshot(identity, currentFp)));

        IdentityUserDetails principal = new IdentityUserDetails(
                identity.userId(),
                EMAIL,
                "$2a$10$currentHash",
                true, true, true, true,
                List.of(new SimpleGrantedAuthority("ROLE_USER")),
                currentFp
        );
        SecurityContextHolder.getContext().setAuthentication(
                new RememberMeAuthenticationToken("key", principal, principal.getAuthorities())
        );

        AccountStatusFilter sessionFilter = new AccountStatusFilter(
                sessionPort,
                new AuthenticationSessionInvalidator()
        );
        MockHttpServletRequest request = requestWithSession();
        request.setRequestURI("/profile");
        request.getSession(false).setAttribute(
                HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                SecurityContextHolder.getContext()
        );
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        sessionFilter.doFilter(request, response, recordingChain(continued));

        assertThat(continued).isTrue();
        assertThat(request.getSession(false).getAttribute(SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME))
                .isEqualTo(currentFp);
        assertThat(AuthenticatedRequestIdentityAccessor.find(request)).contains(identity);
    }

    @Test
    void sessionSnapshotRejectsNullOrBlankCredentialFingerprint() {
        AuthenticatedRequestIdentity identity = identity(UserStatus.ACTIVE, UserRole.USER);

        assertThatThrownBy(() -> new AuthenticatedRequestSessionSnapshot(identity, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AuthenticatedRequestSessionSnapshot(identity, "   "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void productionFilterFailsClosedWhenSessionAndPrincipalBothLackFingerprintEvenWithoutHttpSession() throws Exception {
        AuthenticatedRequestSessionQueryPort sessionPort = mock(AuthenticatedRequestSessionQueryPort.class);
        AuthenticatedRequestIdentity identity = identity(UserStatus.ACTIVE, UserRole.USER);
        String expectedFp = SessionCredentialFingerprint.compute(identity.userId(), "$2a$10$currentHash");
        when(sessionPort.findSessionSnapshotByEmail(EMAIL))
                .thenReturn(Optional.of(new AuthenticatedRequestSessionSnapshot(identity, expectedFp)));

        AccountStatusFilter sessionFilter = new AccountStatusFilter(
                sessionPort,
                new AuthenticationSessionInvalidator()
        );

        // 1. Browser request with NO HttpSession at all and unfingerprinted UsernamePasswordAuthenticationToken
        authenticate("ROLE_USER");
        MockHttpServletRequest browserReq = new MockHttpServletRequest();
        browserReq.setRequestURI("/profile");
        MockHttpServletResponse browserRes = new MockHttpServletResponse();
        AtomicBoolean browserContinued = new AtomicBoolean();

        sessionFilter.doFilter(browserReq, browserRes, recordingChain(browserContinued));

        assertThat(browserContinued).isFalse();
        assertThat(browserRes.getRedirectedUrl()).isEqualTo("/login?sessionRevoked");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(AuthenticatedRequestIdentityAccessor.find(browserReq)).isEmpty();
        assertExpiredAuthenticationCookies(browserRes);

        // 2. API request with an HttpSession lacking SPRING_SECURITY_CONTEXT and lacking fingerprint
        authenticate("ROLE_USER");
        MockHttpServletRequest apiReq = requestWithSession();
        apiReq.setRequestURI("/api/notifications");
        MockHttpServletResponse apiRes = new MockHttpServletResponse();
        AtomicBoolean apiContinued = new AtomicBoolean();

        sessionFilter.doFilter(apiReq, apiRes, recordingChain(apiContinued));

        assertThat(apiContinued).isFalse();
        assertThat(apiRes.getStatus()).isEqualTo(401);
        assertThat(apiReq.getSession(false)).isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertExpiredAuthenticationCookies(apiRes);
    }

    @Test
    void productionFilterFailsClosedForOAuth2AuthenticationWithoutSessionFingerprint() throws Exception {
        AuthenticatedRequestSessionQueryPort sessionPort = mock(AuthenticatedRequestSessionQueryPort.class);
        AuthenticatedRequestIdentity identity = identity(UserStatus.ACTIVE, UserRole.USER);
        String expectedFp = SessionCredentialFingerprint.compute(identity.userId(), null);
        when(sessionPort.findSessionSnapshotByEmail(EMAIL))
                .thenReturn(Optional.of(new AuthenticatedRequestSessionSnapshot(identity, expectedFp)));

        DefaultOAuth2User oauth2User = new DefaultOAuth2User(
                List.of(new SimpleGrantedAuthority("ROLE_USER")),
                Map.of("sub", "sub-1", "email", EMAIL),
                "sub"
        );
        SecurityContextHolder.getContext().setAuthentication(
                new OAuth2AuthenticationToken(oauth2User, List.of(new SimpleGrantedAuthority("ROLE_USER")), "google")
        );

        AccountStatusFilter sessionFilter = new AccountStatusFilter(
                sessionPort,
                new AuthenticationSessionInvalidator()
        );
        MockHttpServletRequest request = requestWithSession();
        request.setRequestURI("/profile");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        sessionFilter.doFilter(request, response, recordingChain(continued));

        assertThat(continued).isFalse();
        assertThat(response.getRedirectedUrl()).isEqualTo("/login?sessionRevoked");
        assertThat(request.getSession(false)).isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertExpiredAuthenticationCookies(response);
    }

    @Test
    void productionFilterFailsClosedWhenPrincipalFingerprintMismatchesEvenIfSessionFingerprintMatches() throws Exception {
        AuthenticatedRequestSessionQueryPort sessionPort = mock(AuthenticatedRequestSessionQueryPort.class);
        AuthenticatedRequestIdentity identity = identity(UserStatus.ACTIVE, UserRole.USER);
        String staleFp = SessionCredentialFingerprint.compute(identity.userId(), "$2a$10$staleHash");
        String currentFp = SessionCredentialFingerprint.compute(identity.userId(), "$2a$10$currentHash");
        when(sessionPort.findSessionSnapshotByEmail(EMAIL))
                .thenReturn(Optional.of(new AuthenticatedRequestSessionSnapshot(identity, currentFp)));

        IdentityUserDetails stalePrincipal = new IdentityUserDetails(
                identity.userId(),
                EMAIL,
                "$2a$10$staleHash",
                true, true, true, true,
                List.of(new SimpleGrantedAuthority("ROLE_USER")),
                staleFp
        );
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(stalePrincipal, null, stalePrincipal.getAuthorities())
        );

        AccountStatusFilter sessionFilter = new AccountStatusFilter(
                sessionPort,
                new AuthenticationSessionInvalidator()
        );
        MockHttpServletRequest request = requestWithSession();
        request.setRequestURI("/profile");
        request.getSession(false).setAttribute(SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME, currentFp);
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        sessionFilter.doFilter(request, response, recordingChain(continued));

        assertThat(continued).isFalse();
        assertThat(response.getRedirectedUrl()).isEqualTo("/login?sessionRevoked");
        assertThat(request.getSession(false)).isNull();
        assertExpiredAuthenticationCookies(response);
    }

    @Test
    void statelessRememberMeWithMatchingPrincipalFingerprintSucceedsWhileStaleFailsClosed() throws Exception {
        AuthenticatedRequestSessionQueryPort sessionPort = mock(AuthenticatedRequestSessionQueryPort.class);
        AuthenticatedRequestIdentity identity = identity(UserStatus.ACTIVE, UserRole.USER);
        String currentFp = SessionCredentialFingerprint.compute(identity.userId(), "$2a$10$currentHash");
        String staleFp = SessionCredentialFingerprint.compute(identity.userId(), "$2a$10$staleHash");
        when(sessionPort.findSessionSnapshotByEmail(EMAIL))
                .thenReturn(Optional.of(new AuthenticatedRequestSessionSnapshot(identity, currentFp)));

        AccountStatusFilter sessionFilter = new AccountStatusFilter(
                sessionPort,
                new AuthenticationSessionInvalidator()
        );

        // Matching stateless Remember-Me (no HttpSession yet) -> succeeds
        IdentityUserDetails matchingPrincipal = new IdentityUserDetails(
                identity.userId(), EMAIL, "$2a$10$currentHash",
                true, true, true, true,
                List.of(new SimpleGrantedAuthority("ROLE_USER")),
                currentFp
        );
        SecurityContextHolder.getContext().setAuthentication(
                new RememberMeAuthenticationToken("key", matchingPrincipal, matchingPrincipal.getAuthorities())
        );
        MockHttpServletRequest okReq = new MockHttpServletRequest();
        okReq.setRequestURI("/profile");
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        AtomicBoolean okContinued = new AtomicBoolean();

        sessionFilter.doFilter(okReq, okRes, recordingChain(okContinued));
        assertThat(okContinued).isTrue();
        assertThat(AuthenticatedRequestIdentityAccessor.find(okReq)).contains(identity);

        // Stale stateless Remember-Me -> fails closed
        IdentityUserDetails stalePrincipal = new IdentityUserDetails(
                identity.userId(), EMAIL, "$2a$10$staleHash",
                true, true, true, true,
                List.of(new SimpleGrantedAuthority("ROLE_USER")),
                staleFp
        );
        SecurityContextHolder.getContext().setAuthentication(
                new RememberMeAuthenticationToken("key", stalePrincipal, stalePrincipal.getAuthorities())
        );
        MockHttpServletRequest staleReq = new MockHttpServletRequest();
        staleReq.setRequestURI("/api/notifications");
        MockHttpServletResponse staleRes = new MockHttpServletResponse();
        AtomicBoolean staleContinued = new AtomicBoolean();

        sessionFilter.doFilter(staleReq, staleRes, recordingChain(staleContinued));
        assertThat(staleContinued).isFalse();
        assertThat(staleRes.getStatus()).isEqualTo(401);
        assertExpiredAuthenticationCookies(staleRes);
    }

    @Test
    void productionFilterFailsClosedWhenAuthenticatedPrincipalHasBlankEmail() throws Exception {
        AuthenticatedRequestSessionQueryPort sessionPort = mock(AuthenticatedRequestSessionQueryPort.class);
        AccountStatusFilter sessionFilter = new AccountStatusFilter(
                sessionPort,
                new AuthenticationSessionInvalidator()
        );
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "   ",
                        null,
                        List.of(new SimpleGrantedAuthority("ROLE_USER"))
                )
        );
        MockHttpServletRequest request = requestWithSession();
        request.setRequestURI("/profile");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicBoolean continued = new AtomicBoolean();

        sessionFilter.doFilter(request, response, recordingChain(continued));

        assertThat(continued).isFalse();
        assertThat(response.getRedirectedUrl()).isEqualTo("/login?sessionRevoked");
        assertThat(request.getSession(false)).isNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertExpiredAuthenticationCookies(response);
        verifyNoInteractions(sessionPort);
    }

    private void authenticate(String authority) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        EMAIL,
                        "ignored",
                        List.of(new SimpleGrantedAuthority(authority))
                )
        );
    }

    private MockHttpServletRequest requestWithSession() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(new MockHttpSession());
        return request;
    }

    private FilterChain recordingChain(AtomicBoolean continued) {
        return (request, response) -> continued.set(true);
    }

    private AuthenticatedRequestIdentity identity(
            UserStatus status,
            UserRole role
    ) {
        return new AuthenticatedRequestIdentity(
                UUID.fromString("11111111-1111-1111-1111-111111111111"),
                EMAIL,
                "Reader",
                null,
                "reader_one",
                status,
                role
        );
    }

    private void assertRejected(
            MockHttpServletRequest request,
            MockHttpServletResponse response,
            AtomicBoolean continued,
            String redirect
    ) {
        assertThat(continued).isFalse();
        assertThat(response.getRedirectedUrl()).isEqualTo(redirect);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(AuthenticatedRequestIdentityAccessor.find(request)).isEmpty();
        assertThat(request.getSession(false)).isNull();
        assertExpiredAuthenticationCookies(response);
        verify(queryPort).findByEmail(EMAIL);
    }

    private void assertExpiredAuthenticationCookies(
            MockHttpServletResponse response
    ) {
        assertThat(response.getCookies())
                .extracting(cookie -> cookie.getName() + ":" + cookie.getMaxAge())
                .containsExactly("JSESSIONID:0", "remember-me:0");
    }
}
