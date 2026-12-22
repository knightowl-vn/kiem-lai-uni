package com.universe.identity.infrastructure.security;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Consistently clears {@link SecurityContextHolder}, invalidates the current {@link HttpSession},
 * and expires authentication cookies ({@code JSESSIONID} and {@code remember-me}) with aligned
 * {@code HttpOnly}, {@code Secure}, {@code SameSite=Lax}, and path attributes.
 */
@Component
public class AuthenticationSessionInvalidator {

    static final String JSESSIONID_COOKIE_NAME = "JSESSIONID";
    static final String REMEMBER_ME_COOKIE_NAME = "remember-me";
    private static final String SAME_SITE_LAX = "Lax";

    private final boolean sessionCookieSecure;
    private final boolean rememberMeCookieSecure;

    @Autowired
    public AuthenticationSessionInvalidator(
            @Value("${server.servlet.session.cookie.secure:false}") boolean sessionCookieSecure,
            @Value("${security.remember-me.secure-cookie:false}") boolean rememberMeCookieSecure
    ) {
        this.sessionCookieSecure = sessionCookieSecure;
        this.rememberMeCookieSecure = rememberMeCookieSecure;
    }

    public AuthenticationSessionInvalidator() {
        this(false, false);
    }

    public void invalidateCurrentSessionAndCookies(
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        SecurityContextHolder.clearContext();

        if (request != null) {
            HttpSession session = request.getSession(false);
            if (session != null) {
                session.invalidate();
            }
        }

        if (response != null) {
            String contextPath = request != null ? request.getContextPath() : null;
            expireCookie(response, JSESSIONID_COOKIE_NAME, contextPath, sessionCookieSecure);
            expireCookie(response, REMEMBER_ME_COOKIE_NAME, contextPath, rememberMeCookieSecure);
        }
    }

    public void expireRememberMeCookieIfPresent(
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        if (request == null || response == null) {
            return;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return;
        }
        for (Cookie cookie : cookies) {
            if (REMEMBER_ME_COOKIE_NAME.equals(cookie.getName())) {
                expireCookie(response, REMEMBER_ME_COOKIE_NAME, request.getContextPath(), rememberMeCookieSecure);
                return;
            }
        }
    }

    private void expireCookie(
            HttpServletResponse response,
            String cookieName,
            String contextPath,
            boolean secure
    ) {
        Cookie cookie = new Cookie(cookieName, "");
        cookie.setMaxAge(0);
        cookie.setHttpOnly(true);
        cookie.setSecure(secure);
        cookie.setAttribute("SameSite", SAME_SITE_LAX);
        cookie.setPath(contextPath == null || contextPath.isBlank() ? "/" : contextPath);
        response.addCookie(cookie);
    }
}
