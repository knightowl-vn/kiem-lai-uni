package com.universe.screen.application.ports;

/**
 * Screen-local application authorization boundary for Admin-only Screen character workflows.
 *
 * <p>Keeps Screen application services decoupled from Spring Security types while enforcing
 * fail-closed {@code ADMIN} / {@code SUPER_ADMIN} access at the application boundary.
 */
public interface ScreenAdminAuthorizationPort {

    /**
     * Verifies that the current caller is authenticated with {@code ROLE_ADMIN} or
     * {@code ROLE_SUPER_ADMIN}. Throws a runtime access-denied exception otherwise.
     */
    void requireAdminAccess();
}
