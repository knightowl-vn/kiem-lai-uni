package com.universe.identity.infrastructure.persistence;

import com.universe.identity.application.ports.AuthenticatedRequestIdentityQueryPort;
import com.universe.identity.application.ports.AuthenticatedRequestSessionQueryPort;
import com.universe.identity.application.security.AuthenticatedRequestIdentity;
import com.universe.identity.application.security.AuthenticatedRequestSessionSnapshot;
import com.universe.identity.application.security.SessionCredentialFingerprint;
import com.universe.identity.domain.UserStatus;

import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

@Component
public class AuthenticatedRequestIdentityQueryAdapter
        implements AuthenticatedRequestIdentityQueryPort, AuthenticatedRequestSessionQueryPort {

    private final SpringDataUserJpaRepository userRepository;

    public AuthenticatedRequestIdentityQueryAdapter(
            SpringDataUserJpaRepository userRepository
    ) {
        this.userRepository = userRepository;
    }

    @Override
    public Optional<AuthenticatedRequestIdentity> findByEmail(
            String email
    ) {
        if (email == null || email.isBlank()) {
            return Optional.empty();
        }

        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        return userRepository.findRequestIdentityByEmail(normalizedEmail)
                .map(this::toIdentity);
    }

    @Override
    public Optional<AuthenticatedRequestSessionSnapshot> findSessionSnapshotByEmail(
            String email
    ) {
        if (email == null || email.isBlank()) {
            return Optional.empty();
        }

        String normalizedEmail = email.trim().toLowerCase(Locale.ROOT);
        return userRepository.findRequestSessionByEmail(normalizedEmail)
                .map(this::toSessionSnapshot);
    }

    private AuthenticatedRequestIdentity toIdentity(
            AuthenticatedRequestIdentityProjection projection
    ) {
        return new AuthenticatedRequestIdentity(
                UUID.fromString(projection.getUserId()),
                projection.getNormalizedEmail(),
                projection.getDisplayName(),
                projection.getAvatarUrl(),
                projection.getPublicHandle(),
                UserStatus.valueOf(projection.getStatus().toUpperCase(Locale.ROOT)),
                projection.getRole()
        );
    }

    private AuthenticatedRequestSessionSnapshot toSessionSnapshot(
            AuthenticatedRequestSessionProjection projection
    ) {
        AuthenticatedRequestIdentity identity = toIdentity(projection);
        String credentialFingerprint = SessionCredentialFingerprint.compute(
                identity.userId(),
                projection.getPasswordHash()
        );
        return new AuthenticatedRequestSessionSnapshot(identity, credentialFingerprint);
    }
}
