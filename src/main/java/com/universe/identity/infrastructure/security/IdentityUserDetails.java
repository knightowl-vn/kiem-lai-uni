package com.universe.identity.infrastructure.security;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.User;

import java.io.Serial;
import java.util.Collection;
import java.util.Objects;
import java.util.UUID;

/**
 * Serializable {@link org.springframework.security.core.userdetails.UserDetails} carrying
 * the user's opaque {@code credentialFingerprint} captured at authentication time.
 *
 * <p>{@link #eraseCredentials()} clears the BCrypt password hash as required by Spring Security
 * while retaining the non-reversible {@code credentialFingerprint} so {@link AccountStatusFilter}
 * can enforce cross-device session revocation across form logins, Remember-Me restorations,
 * and serialized sessions across restarts.
 */
public class IdentityUserDetails extends User {

    @Serial
    private static final long serialVersionUID = 1L;

    private final UUID userId;
    private final String credentialFingerprint;

    public IdentityUserDetails(
            UUID userId,
            String username,
            String password,
            boolean enabled,
            boolean accountNonExpired,
            boolean credentialsNonExpired,
            boolean accountNonLocked,
            Collection<? extends GrantedAuthority> authorities,
            String credentialFingerprint
    ) {
        super(username, password, enabled, accountNonExpired, credentialsNonExpired, accountNonLocked, authorities);
        this.userId = Objects.requireNonNull(userId, "userId must not be null");
        if (credentialFingerprint == null || credentialFingerprint.isBlank()) {
            throw new IllegalArgumentException("credentialFingerprint must not be blank");
        }
        this.credentialFingerprint = credentialFingerprint;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getCredentialFingerprint() {
        return credentialFingerprint;
    }

    @Override
    public String toString() {
        return "IdentityUserDetails{"
                + "userId=" + userId
                + ", enabled=" + isEnabled()
                + ", accountNonLocked=" + isAccountNonLocked()
                + ", authorities=" + getAuthorities()
                + '}';
    }
}
