package com.universe.identity.application.password;

import com.universe.identity.application.ports.PasswordResetDispatchTask;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.identity.application.ports.UserRepositoryPort;
import com.universe.identity.domain.Email;
import com.universe.identity.domain.PasswordResetToken;
import com.universe.identity.domain.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Dedicated Spring-managed transactional collaborator for password-reset token issuance.
 *
 * <p>Uses {@link Propagation#REQUIRES_NEW} so user lookup, active-token revocation,
 * and new hashed-token insertion commit and release the JDBC connection strictly BEFORE
 * asynchronous SMTP dispatch begins. Raw reset tokens remain strictly in volatile JVM memory.
 */
@Component
public class PasswordResetTokenIssuer {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetTokenIssuer.class);

    static final int TOKEN_SIZE_BYTES = 32;
    static final int TOKEN_EXPIRATION_MINUTES = 15;
    private static final int MAX_USER_AGENT_LENGTH = 500;
    private static final int MAX_IP_ADDRESS_LENGTH = 45;

    private final UserRepositoryPort userRepository;
    private final PasswordResetTokenRepositoryPort tokenRepository;
    private final PasswordResetTokenHasher tokenHasher;
    private final String baseUrl;
    private final SecureRandom secureRandom = new SecureRandom();

    public PasswordResetTokenIssuer(
            UserRepositoryPort userRepository,
            PasswordResetTokenRepositoryPort tokenRepository,
            PasswordResetTokenHasher tokenHasher,
            @Value("${app.base-url}") String baseUrl
    ) {
        this.userRepository = Objects.requireNonNull(userRepository, "userRepository must not be null");
        this.tokenRepository = Objects.requireNonNull(tokenRepository, "tokenRepository must not be null");
        this.tokenHasher = Objects.requireNonNull(tokenHasher, "tokenHasher must not be null");
        this.baseUrl = normalizeBaseUrl(baseUrl);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<PasswordResetDispatchTask> issueResetToken(
            Email normalizedEmail,
            String requestedIp,
            String userAgent,
            Instant now
    ) {
        Objects.requireNonNull(normalizedEmail, "normalizedEmail must not be null");
        Objects.requireNonNull(now, "now must not be null");

        User user = userRepository.findByEmail(normalizedEmail).orElse(null);
        if (user == null) {
            log.info("Password reset request received for non-existent email (no token issued).");
            return Optional.empty();
        }

        tokenRepository.revokeAllActiveByUserId(user.getId(), now);

        String rawToken = generateSecureToken();
        String tokenHash = tokenHasher.hash(rawToken);
        Instant expiresAt = now.plus(TOKEN_EXPIRATION_MINUTES, ChronoUnit.MINUTES);
        UUID tokenId = UUID.randomUUID();

        PasswordResetToken token = new PasswordResetToken(
                tokenId,
                user.getId(),
                tokenHash,
                expiresAt,
                now,
                normalizeIpAddress(requestedIp),
                normalizeUserAgent(userAgent),
                null,
                null
        );

        tokenRepository.create(token);

        String resetLink = baseUrl + "/reset-password?token=" + rawToken;
        log.info("Issued password reset token tokenId={} for userId={}", tokenId, user.getId());

        return Optional.of(new PasswordResetDispatchTask(
                tokenId,
                user.getId(),
                user.getEmail().value(),
                resetLink,
                now,
                expiresAt
        ));
    }

    @Transactional(readOnly = true)
    public boolean isTokenStillActive(UUID tokenId, Instant now) {
        if (tokenId == null || now == null) {
            return false;
        }
        return tokenRepository.isTokenActive(tokenId, now);
    }

    private String generateSecureToken() {
        byte[] bytes = new byte[TOKEN_SIZE_BYTES];
        secureRandom.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String normalizeBaseUrl(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Thiếu cấu hình app.base-url.");
        }
        String normalized = value.trim();
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty()) {
            throw new IllegalStateException("app.base-url must be a valid http or https origin.");
        }
        final URI uri;
        try {
            uri = new URI(normalized);
        } catch (URISyntaxException ex) {
            throw new IllegalStateException("app.base-url must be a valid http or https origin.");
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalStateException("app.base-url must use http or https scheme.");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalStateException("app.base-url must include a valid host.");
        }
        if (uri.getRawUserInfo() != null) {
            throw new IllegalStateException("app.base-url must not include embedded credentials.");
        }
        if (uri.getRawQuery() != null) {
            throw new IllegalStateException("app.base-url must not include a query string.");
        }
        if (uri.getRawFragment() != null) {
            throw new IllegalStateException("app.base-url must not include a fragment.");
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty()) {
            throw new IllegalStateException("app.base-url must be a root origin without a path.");
        }
        return normalized;
    }

    private static String normalizeIpAddress(String ipAddress) {
        if (ipAddress == null || ipAddress.isBlank()) {
            return null;
        }
        String normalized = ipAddress.trim();
        if (normalized.length() <= MAX_IP_ADDRESS_LENGTH) {
            return normalized;
        }
        return normalized.substring(0, MAX_IP_ADDRESS_LENGTH);
    }

    private static String normalizeUserAgent(String userAgent) {
        if (userAgent == null || userAgent.isBlank()) {
            return null;
        }
        String normalized = userAgent.trim();
        if (normalized.length() <= MAX_USER_AGENT_LENGTH) {
            return normalized;
        }
        return normalized.substring(0, MAX_USER_AGENT_LENGTH);
    }
}
