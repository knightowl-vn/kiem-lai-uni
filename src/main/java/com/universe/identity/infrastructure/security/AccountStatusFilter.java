package com.universe.identity.infrastructure.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import com.universe.identity.application.ports.AuthenticatedRequestIdentityQueryPort;
import com.universe.identity.application.ports.AuthenticatedRequestSessionQueryPort;
import com.universe.identity.application.security.AuthenticatedRequestIdentity;
import com.universe.identity.application.security.AuthenticatedRequestSessionSnapshot;
import com.universe.identity.application.security.SessionCredentialFingerprint;
import com.universe.identity.domain.UserStatus;

import java.io.IOException;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

@Component
public class AccountStatusFilter
        extends OncePerRequestFilter {

    private final AuthenticatedRequestSessionQueryPort sessionQueryPort;
    private final AuthenticatedRequestIdentityQueryPort legacyIdentityQueryPort;
    private final AuthenticationSessionInvalidator sessionInvalidator;
    private final boolean enforceCredentialFingerprint;

    @Autowired
    public AccountStatusFilter(
            AuthenticatedRequestSessionQueryPort sessionQueryPort,
            AuthenticationSessionInvalidator sessionInvalidator
    ) {
        this.sessionQueryPort = Objects.requireNonNull(
                sessionQueryPort,
                "sessionQueryPort must not be null"
        );
        this.legacyIdentityQueryPort = null;
        this.sessionInvalidator = Objects.requireNonNull(
                sessionInvalidator,
                "sessionInvalidator must not be null"
        );
        this.enforceCredentialFingerprint = true;
    }

    /**
     * Backwards-compatible constructor retained exclusively for legacy unit tests and cross-module
     * {@code @WebMvcTest} slices that supply only {@link AuthenticatedRequestIdentityQueryPort}
     * (which does not read {@code passwordHash}) alongside synthetic {@code @WithMockUser} principals.
     *
     * <p>If the supplied port also implements {@link AuthenticatedRequestSessionQueryPort}, full
     * fail-closed credential-fingerprint enforcement is enabled automatically.
     */
    public AccountStatusFilter(
            AuthenticatedRequestIdentityQueryPort identityQueryPort
    ) {
        Objects.requireNonNull(identityQueryPort, "identityQueryPort must not be null");
        this.sessionInvalidator = new AuthenticationSessionInvalidator();
        if (identityQueryPort instanceof AuthenticatedRequestSessionQueryPort sessionPort) {
            this.sessionQueryPort = sessionPort;
            this.legacyIdentityQueryPort = null;
            this.enforceCredentialFingerprint = true;
        } else {
            this.sessionQueryPort = null;
            this.legacyIdentityQueryPort = identityQueryPort;
            this.enforceCredentialFingerprint = false;
        }
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {

        Authentication authentication =
                SecurityContextHolder
                        .getContext()
                        .getAuthentication();

        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication
                    instanceof AnonymousAuthenticationToken) {

            filterChain.doFilter(request, response);
            return;
        }

        String email =
                resolveEmail(authentication);

        if (email == null || email.isBlank()) {
            if (enforceCredentialFingerprint) {
                rejectRevokedSession(request, response);
                return;
            }
            filterChain.doFilter(request, response);
            return;
        }

        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        AuthenticatedRequestIdentity identity;
        String expectedFingerprint;

        if (enforceCredentialFingerprint) {
            Optional<AuthenticatedRequestSessionSnapshot> snapshotOptional =
                    sessionQueryPort.findSessionSnapshotByEmail(normalizedEmail);

            if (snapshotOptional.isEmpty()) {
                sessionInvalidator.invalidateCurrentSessionAndCookies(
                        request,
                        response
                );

                response.sendRedirect(
                        request.getContextPath()
                                + "/login?accountNotFound"
                );

                return;
            }

            AuthenticatedRequestSessionSnapshot snapshot = snapshotOptional.get();
            identity = snapshot.identity();
            expectedFingerprint = snapshot.credentialFingerprint();
        } else {
            Optional<AuthenticatedRequestIdentity> identityOptional =
                    legacyIdentityQueryPort.findByEmail(normalizedEmail);

            if (identityOptional.isEmpty()) {
                sessionInvalidator.invalidateCurrentSessionAndCookies(
                        request,
                        response
                );

                response.sendRedirect(
                        request.getContextPath()
                                + "/login?accountNotFound"
                );

                return;
            }

            identity = identityOptional.get();
            expectedFingerprint = null;
        }

        UserStatus status = identity.status();

        if (status != UserStatus.ACTIVE) {
            sessionInvalidator.invalidateCurrentSessionAndCookies(
                    request,
                    response
            );

            String loginParameter =
                    status == UserStatus.BLOCKED
                            ? "blocked"
                            : "disabled";

            response.sendRedirect(
                    request.getContextPath()
                            + "/login?"
                            + loginParameter
            );

            return;
        }

        String expectedAuthority =
                "ROLE_"
                        + identity.role().name();

        boolean authorityMatches =
                authentication
                        .getAuthorities()
                        .stream()
                        .anyMatch(authority ->
                                expectedAuthority.equals(
                                        authority.getAuthority()
                                )
                        );

        if (!authorityMatches) {
            sessionInvalidator.invalidateCurrentSessionAndCookies(
                    request,
                    response
            );

            response.sendRedirect(
                    request.getContextPath()
                            + "/login?permissionsChanged"
            );

            return;
        }

        if (enforceCredentialFingerprint
                && !verifySessionCredentialFingerprint(request, authentication, expectedFingerprint)) {
            rejectRevokedSession(request, response);
            return;
        }

        AuthenticatedRequestIdentityAccessor.attach(
                request,
                identity
        );

        filterChain.doFilter(request, response);
    }

    /**
     * Strict fail-closed credential-fingerprint verification for production authenticated requests.
     *
     * <p>Every legitimate KiemLai authentication path supplies at least one verified fingerprint source:
     * <ul>
     *   <li>Form Login: both {@link IdentityUserDetails#getCredentialFingerprint()} and the
     *       {@link HttpSession} attribute bound by {@link FormLoginAuthenticationSuccessHandler}.</li>
     *   <li>Remember-Me: {@link IdentityUserDetails#getCredentialFingerprint()} freshly verified
     *       against {@code passwordHash} by {@code TokenBasedRememberMeServices} (and bound to
     *       {@link HttpSession} if a session exists).</li>
     *   <li>Google OAuth2: {@link HttpSession} attribute bound by {@link GoogleOAuthSuccessHandler}.</li>
     * </ul>
     *
     * <p>If {@code expectedFingerprint} is missing/blank, or if neither session nor principal supplies
     * a fingerprint, or if any supplied fingerprint mismatches {@code expectedFingerprint}, this method
     * fails closed and returns {@code false}.
     */
    private boolean verifySessionCredentialFingerprint(
            HttpServletRequest request,
            Authentication authentication,
            String expectedFingerprint
    ) {
        if (expectedFingerprint == null || expectedFingerprint.isBlank()) {
            return false;
        }

        HttpSession session = request.getSession(false);
        String sessionFingerprint = extractSessionFingerprint(session);
        String principalFingerprint = extractPrincipalFingerprint(authentication);

        if (sessionFingerprint == null && principalFingerprint == null) {
            return false;
        }

        if (sessionFingerprint != null
                && !SessionCredentialFingerprint.matches(expectedFingerprint, sessionFingerprint)) {
            return false;
        }

        if (principalFingerprint != null
                && !SessionCredentialFingerprint.matches(expectedFingerprint, principalFingerprint)) {
            return false;
        }

        if (sessionFingerprint == null && session != null) {
            session.setAttribute(
                    SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME,
                    principalFingerprint
            );
        }

        return true;
    }

    private String extractSessionFingerprint(HttpSession session) {
        if (session == null) {
            return null;
        }
        Object attribute = session.getAttribute(SessionCredentialFingerprint.SESSION_ATTRIBUTE_NAME);
        return attribute instanceof String value && !value.isBlank() ? value : null;
    }

    private String extractPrincipalFingerprint(Authentication authentication) {
        if (authentication != null
                && authentication.getPrincipal() instanceof IdentityUserDetails userDetails) {
            return userDetails.getCredentialFingerprint();
        }
        return null;
    }

    private void rejectRevokedSession(
            HttpServletRequest request,
            HttpServletResponse response
    ) throws IOException {
        sessionInvalidator.invalidateCurrentSessionAndCookies(request, response);

        if (isApiRequest(request)) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }

        response.sendRedirect(
                request.getContextPath()
                        + "/login?sessionRevoked"
        );
    }

    private boolean isApiRequest(HttpServletRequest request) {
        String path = normalizeRelativePath(request);
        if (path.equals("/api") || path.startsWith("/api/")) {
            return true;
        }
        if ("XMLHttpRequest".equalsIgnoreCase(request.getHeader("X-Requested-With"))) {
            return true;
        }
        String accept = request.getHeader("Accept");
        return accept != null
                && accept.contains("application/json")
                && !accept.contains("text/html");
    }

    private String resolveEmail(
            Authentication authentication
    ) {
        Object principal =
                authentication.getPrincipal();

        if (principal instanceof OAuth2User oauth2User) {
            return oauth2User.getAttribute("email");
        }

        return authentication.getName();
    }

    private String normalizeRelativePath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return "";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            return uri.substring(contextPath.length());
        }
        return uri;
    }

    @Override
    protected boolean shouldNotFilter(
            HttpServletRequest request
    ) {
        String path = normalizeRelativePath(request);

        return path.equals("/login")
                || path.equals("/register")
                || path.equals("/forgot-password")
                || path.equals("/reset-password")
                || path.equals("/access-denied")
                || path.equals("/error")
                || path.startsWith("/css/")
                || path.startsWith("/js/")
                || path.startsWith("/images/")
                || path.startsWith("/oauth2/")
                || path.startsWith("/login/oauth2/");
    }
}
