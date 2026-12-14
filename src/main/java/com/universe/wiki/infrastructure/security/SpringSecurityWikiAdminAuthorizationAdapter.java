package com.universe.wiki.infrastructure.security;

import com.universe.wiki.application.ports.WikiAdminAuthorizationPort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.util.Collection;

/**
 * Spring Security implementation of {@link WikiAdminAuthorizationPort}.
 *
 * <p>Enforces fail-closed {@code ROLE_ADMIN} or {@code ROLE_SUPER_ADMIN} verification
 * against the active {@link SecurityContextHolder}, consistent with {@code /admin/**}
 * security configuration and {@code AccountStatusFilter}.
 */
@Component
public class SpringSecurityWikiAdminAuthorizationAdapter implements WikiAdminAuthorizationPort {

    private static final String ROLE_ADMIN = "ROLE_ADMIN";
    private static final String ROLE_SUPER_ADMIN = "ROLE_SUPER_ADMIN";

    @Override
    public void requireAdminAccess() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            throw new AccessDeniedException(
                    "Yêu cầu xác thực Quản trị viên (ADMIN hoặc SUPER_ADMIN) để truy cập dữ liệu nhân vật Wiki."
            );
        }

        Collection<? extends GrantedAuthority> authorities = authentication.getAuthorities();
        boolean isAdmin = authorities != null && authorities.stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(authority -> ROLE_ADMIN.equals(authority) || ROLE_SUPER_ADMIN.equals(authority));

        if (!isAdmin) {
            throw new AccessDeniedException(
                    "Người dùng không có quyền Quản trị viên (ADMIN hoặc SUPER_ADMIN) để truy cập dữ liệu nhân vật Wiki."
            );
        }
    }
}
