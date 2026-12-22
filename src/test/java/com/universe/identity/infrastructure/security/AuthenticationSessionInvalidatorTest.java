package com.universe.identity.infrastructure.security;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("AuthenticationSessionInvalidator (AUTH-SEC02)")
class AuthenticationSessionInvalidatorTest {

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("invalidates session, clears SecurityContext, and expires JSESSIONID and remember-me cookies with configured Secure, HttpOnly, and SameSite=Lax attributes")
    void invalidatesSessionAndExpiresSecureCookies() {
        AuthenticationSessionInvalidator invalidator = new AuthenticationSessionInvalidator(true, true);
        SecurityContextHolder.getContext().setAuthentication(
                new TestingAuthenticationToken("alice@example.test", "n/a", "ROLE_USER")
        );

        MockHttpSession session = new MockHttpSession();
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setContextPath("/app");
        request.setSession(session);
        MockHttpServletResponse response = new MockHttpServletResponse();

        invalidator.invalidateCurrentSessionAndCookies(request, response);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        assertThat(session.isInvalid()).isTrue();

        Cookie[] cookies = response.getCookies();
        assertThat(cookies).hasSize(2);
        for (Cookie cookie : cookies) {
            assertThat(cookie.getMaxAge()).isZero();
            assertThat(cookie.isHttpOnly()).isTrue();
            assertThat(cookie.getSecure()).isTrue();
            assertThat(cookie.getPath()).isEqualTo("/app");
            assertThat(cookie.getAttribute("SameSite")).isEqualTo("Lax");
        }
        assertThat(cookies)
                .extracting(Cookie::getName)
                .containsExactly("JSESSIONID", "remember-me");
    }

    @Test
    @DisplayName("expireRememberMeCookieIfPresent clears stale remember-me cookie on anonymous reset without creating a session")
    void expiresStaleRememberMeCookieOnlyWhenPresent() {
        AuthenticationSessionInvalidator invalidator = new AuthenticationSessionInvalidator(false, true);

        MockHttpServletRequest withoutCookie = new MockHttpServletRequest();
        MockHttpServletResponse resWithout = new MockHttpServletResponse();
        invalidator.expireRememberMeCookieIfPresent(withoutCookie, resWithout);
        assertThat(resWithout.getCookies()).isEmpty();
        assertThat(withoutCookie.getSession(false)).isNull();

        MockHttpServletRequest withCookie = new MockHttpServletRequest();
        withCookie.setCookies(new Cookie("remember-me", "stale-synthetic-cookie"));
        MockHttpServletResponse resWith = new MockHttpServletResponse();
        invalidator.expireRememberMeCookieIfPresent(withCookie, resWith);

        assertThat(withCookie.getSession(false)).isNull();
        assertThat(resWith.getCookies()).hasSize(1);
        Cookie expired = resWith.getCookies()[0];
        assertThat(expired.getName()).isEqualTo("remember-me");
        assertThat(expired.getMaxAge()).isZero();
        assertThat(expired.isHttpOnly()).isTrue();
        assertThat(expired.getSecure()).isTrue();
        assertThat(expired.getPath()).isEqualTo("/");
    }
}
