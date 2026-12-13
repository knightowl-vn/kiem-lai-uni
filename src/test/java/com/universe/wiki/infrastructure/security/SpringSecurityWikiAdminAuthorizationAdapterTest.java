package com.universe.wiki.infrastructure.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("SpringSecurityWikiAdminAuthorizationAdapter Tests")
class SpringSecurityWikiAdminAuthorizationAdapterTest {

    private final SpringSecurityWikiAdminAuthorizationAdapter adapter =
            new SpringSecurityWikiAdminAuthorizationAdapter();

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("Denies access when SecurityContext has no authentication")
    void shouldDenyWhenUnauthenticated() {
        SecurityContextHolder.clearContext();

        assertThatThrownBy(adapter::requireAdminAccess)
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("Denies access for AnonymousAuthenticationToken")
    void shouldDenyAnonymousAuthentication() {
        SecurityContextHolder.getContext().setAuthentication(
                new AnonymousAuthenticationToken(
                        "anon-key",
                        "anonymousUser",
                        AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")
                )
        );

        assertThatThrownBy(adapter::requireAdminAccess)
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("Denies access for authenticated regular ROLE_USER")
    void shouldDenyRegularUser() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "user@example.com",
                        "N/A",
                        AuthorityUtils.createAuthorityList("ROLE_USER")
                )
        );

        assertThatThrownBy(adapter::requireAdminAccess)
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("Denies access when authentication is marked not authenticated even with ROLE_ADMIN")
    void shouldDenyUnauthenticatedAdminToken() {
        TestingAuthenticationToken token = new TestingAuthenticationToken("admin@example.com", "N/A", "ROLE_ADMIN");
        token.setAuthenticated(false);
        SecurityContextHolder.getContext().setAuthentication(token);

        assertThatThrownBy(adapter::requireAdminAccess)
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("Allows authenticated ROLE_ADMIN and ROLE_SUPER_ADMIN")
    void shouldAllowAdminAndSuperAdmin() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "admin@example.com",
                        "N/A",
                        AuthorityUtils.createAuthorityList("ROLE_ADMIN")
                )
        );
        assertThatCode(adapter::requireAdminAccess).doesNotThrowAnyException();

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(
                        "superadmin@example.com",
                        "N/A",
                        AuthorityUtils.createAuthorityList("ROLE_SUPER_ADMIN")
                )
        );
        assertThatCode(adapter::requireAdminAccess).doesNotThrowAnyException();
    }
}
