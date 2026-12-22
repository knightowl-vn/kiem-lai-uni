package com.universe.identity.infrastructure.persistence;

/**
 * Identity-internal projection extending {@link AuthenticatedRequestIdentityProjection}
 * with {@code passwordHash} solely for computing {@code SessionCredentialFingerprint}
 * inside {@link AuthenticatedRequestIdentityQueryAdapter}.
 */
public interface AuthenticatedRequestSessionProjection
        extends AuthenticatedRequestIdentityProjection {

    String getPasswordHash();
}
