package com.universe.identity.application.ports;

import com.universe.identity.application.security.AuthenticatedRequestSessionSnapshot;

import java.util.Optional;

/**
 * Identity-internal single-query port used by {@code AccountStatusFilter} to verify
 * account status, role, and active session credential fingerprint in one database read.
 */
public interface AuthenticatedRequestSessionQueryPort {

    Optional<AuthenticatedRequestSessionSnapshot> findSessionSnapshotByEmail(String email);
}
