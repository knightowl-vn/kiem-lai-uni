package com.universe.identity.infrastructure.security;

import com.universe.identity.application.security.AuthenticatedRequestIdentity;
import com.universe.identity.application.security.SessionCredentialFingerprint;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.Arrays;
import java.util.List;
import java.util.UUID;

public final class AuthenticatedRequestIdentityTestSupport {

    private AuthenticatedRequestIdentityTestSupport() {
    }

    public static void attach(
            HttpServletRequest request,
            AuthenticatedRequestIdentity identity
    ) {
        AuthenticatedRequestIdentityAccessor.attach(request, identity);
    }

    public static RequestPostProcessor fingerprintedUser(
            UUID userId,
            String email,
            String passwordHash,
            String... roles
    ) {
        String fingerprint = SessionCredentialFingerprint.compute(userId, passwordHash);
        List<SimpleGrantedAuthority> authorities = Arrays.stream(roles)
                .map(role -> role.startsWith("ROLE_") ? role : "ROLE_" + role)
                .map(SimpleGrantedAuthority::new)
                .toList();
        IdentityUserDetails principal = new IdentityUserDetails(
                userId, email, "", true, true, true, true, authorities, fingerprint
        );
        return SecurityMockMvcRequestPostProcessors.user(principal);
    }
}
