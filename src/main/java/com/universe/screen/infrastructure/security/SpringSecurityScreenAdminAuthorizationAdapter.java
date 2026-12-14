package com.universe.screen.infrastructure.security;

import com.universe.screen.application.ports.ScreenAdminAuthorizationPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Collection;

/**
 * Spring Security implementation of {@link ScreenAdminAuthorizationPort}.
 *
 * <p>Enforces fail-closed {@code ROLE_ADMIN} or {@code ROLE_SUPER_ADMIN} verification
 * against the active {@link SecurityContextHolder}, consistent with {@code /admin/**}
 * security configuration and {@code AccountStatusFilter}, with zero database queries.
 */
@Component
public class SpringSecurityScreenAdminAuthorizationAdapter implements ScreenAdminAuthorizationPort {

    private static final String ROLE_ADMIN = "ROLE_ADMIN";
    private static final String ROLE_SUPER_ADMIN = "ROLE_SUPER_ADMIN";

    @Override
    public void requireAdminAccess() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            throw new AccessDeniedException(
                    "Yêu cầu xác thực Quản trị viên (ADMIN hoặc SUPER_ADMIN) để quản lý nhân vật của Screen."
            );
        }

        Collection<? extends GrantedAuthority> authorities = authentication.getAuthorities();
        boolean isAdmin = authorities != null && authorities.stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(authority -> ROLE_ADMIN.equals(authority) || ROLE_SUPER_ADMIN.equals(authority));

        if (!isAdmin) {
            throw new AccessDeniedException(
                    "Người dùng không có quyền Quản trị viên (ADMIN hoặc SUPER_ADMIN) để quản lý nhân vật của Screen."
            );
        }
    }
}
