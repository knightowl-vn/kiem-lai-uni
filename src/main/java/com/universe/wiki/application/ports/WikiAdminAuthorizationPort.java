package com.universe.wiki.application.ports;

/**
 * Application-layer authorization port for Wiki Admin-only contract capabilities.
 *
 * <p>Keeps Wiki application services decoupled from Spring Security and servlet internals
 * while enforcing fail-closed {@code ADMIN} / {@code SUPER_ADMIN} access checks.
 */
public interface WikiAdminAuthorizationPort {

    /**
     * Verifies that the current caller holds an authenticated, active {@code ADMIN} or
     * {@code SUPER_ADMIN} authority, throwing an access-denied exception otherwise.
     */
    void requireAdminAccess();
}
