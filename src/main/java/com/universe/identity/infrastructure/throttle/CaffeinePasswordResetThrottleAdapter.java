package com.universe.identity.infrastructure.throttle;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.universe.identity.application.ports.PasswordResetThrottleDecision;
import com.universe.identity.application.ports.PasswordResetThrottlePort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

/**
 * Bounded, thread-safe Caffeine throttle adapter for Forgot Password requests (Node-Local).
 *
 * <p><strong>Architectural scope:</strong>
 * Counters reside in process-local JVM memory (matching
 * {@code CaffeineWikiContributionSubmissionThrottleAdapter}). Multi-instance deployments
 * require a shared store (e.g., Redis) for cluster-wide enforcement.
 *
 * <p><strong>PII hygiene:</strong>
 * Per-email buckets are keyed exclusively by SHA-256 hex digest of the normalized email
 * address; raw email strings are neither stored in cache keys nor logged.
 */
@Component
public class CaffeinePasswordResetThrottleAdapter implements PasswordResetThrottlePort {

    private static final long MAX_CACHE_SIZE = 10_000L;
    private static final Duration CACHE_EXPIRE_AFTER_ACCESS = Duration.ofHours(1);
    private static final String UNKNOWN_IP_KEY = "unknown";

    private final Duration emailCooldown;
    private final int emailWindowMaxRequests;
    private final Duration emailWindowDuration;
    private final int ipMaxRequests;
    private final Duration ipWindowDuration;

    private final Cache<String, SlidingWindowBucket> ipCache;
    private final Cache<String, EmailThrottleBucket> emailCache;

    @Autowired
    public CaffeinePasswordResetThrottleAdapter(
            @Value("${identity.password-reset.throttle.email-cooldown-seconds:60}") long emailCooldownSeconds,
            @Value("${identity.password-reset.throttle.email-window-max-requests:5}") int emailWindowMaxRequests,
            @Value("${identity.password-reset.throttle.email-window-seconds:900}") long emailWindowSeconds,
            @Value("${identity.password-reset.throttle.ip-max-requests:10}") int ipMaxRequests,
            @Value("${identity.password-reset.throttle.ip-window-seconds:300}") long ipWindowSeconds
    ) {
        this(
                Duration.ofSeconds(Math.max(1L, emailCooldownSeconds)),
                Math.max(1, emailWindowMaxRequests),
                Duration.ofSeconds(Math.max(1L, emailWindowSeconds)),
                Math.max(1, ipMaxRequests),
                Duration.ofSeconds(Math.max(1L, ipWindowSeconds))
        );
    }

    public CaffeinePasswordResetThrottleAdapter(
            Duration emailCooldown,
            int emailWindowMaxRequests,
            Duration emailWindowDuration,
            int ipMaxRequests,
            Duration ipWindowDuration
    ) {
        this.emailCooldown = Objects.requireNonNull(emailCooldown, "emailCooldown must not be null");
        this.emailWindowMaxRequests = Math.max(1, emailWindowMaxRequests);
        this.emailWindowDuration = Objects.requireNonNull(emailWindowDuration, "emailWindowDuration must not be null");
        this.ipMaxRequests = Math.max(1, ipMaxRequests);
        this.ipWindowDuration = Objects.requireNonNull(ipWindowDuration, "ipWindowDuration must not be null");

        this.ipCache = Caffeine.newBuilder()
                .maximumSize(MAX_CACHE_SIZE)
                .expireAfterAccess(CACHE_EXPIRE_AFTER_ACCESS)
                .build();
        this.emailCache = Caffeine.newBuilder()
                .maximumSize(MAX_CACHE_SIZE)
                .expireAfterAccess(CACHE_EXPIRE_AFTER_ACCESS)
                .build();
    }

    @Override
    public PasswordResetThrottleDecision checkClientIp(String trustedClientIp, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        String ipKey = normalizeIpKey(trustedClientIp);
        SlidingWindowBucket bucket = ipCache.get(ipKey, k -> new SlidingWindowBucket(ipMaxRequests));
        return bucket.tryAcquire(now, ipWindowDuration);
    }

    @Override
    public PasswordResetThrottleDecision checkAndRecordEmail(String normalizedEmail, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        if (normalizedEmail == null || normalizedEmail.isBlank()) {
            throw new IllegalArgumentException("normalizedEmail must not be blank");
        }
        String canonical = normalizedEmail.trim().toLowerCase(Locale.ROOT);
        String emailHashKey = sha256Hex(canonical);
        EmailThrottleBucket bucket = emailCache.get(emailHashKey, k -> new EmailThrottleBucket(emailWindowMaxRequests));
        return bucket.tryAcquire(now, emailCooldown, emailWindowDuration);
    }

    private static String normalizeIpKey(String ip) {
        if (ip == null || ip.isBlank()) {
            return UNKNOWN_IP_KEY;
        }
        String trimmed = ip.trim();
        return trimmed.length() <= 64 ? trimmed : trimmed.substring(0, 64);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    private static long ceilSeconds(Duration remaining) {
        if (remaining.isZero() || remaining.isNegative()) {
            return 1L;
        }
        long secs = remaining.toSeconds();
        if (remaining.toMillisPart() > 0 || remaining.toNanosPart() > 0) {
            secs += 1L;
        }
        return Math.max(1L, secs);
    }

    private static final class SlidingWindowBucket {
        private final int maxRequests;
        private final ArrayDeque<Instant> timestamps;

        SlidingWindowBucket(int maxRequests) {
            this.maxRequests = maxRequests;
            this.timestamps = new ArrayDeque<>(maxRequests);
        }

        synchronized PasswordResetThrottleDecision tryAcquire(Instant now, Duration window) {
            Instant cutoff = now.minus(window);
            while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
                timestamps.pollFirst();
            }

            if (timestamps.size() < maxRequests) {
                timestamps.addLast(now);
                return PasswordResetThrottleDecision.allow();
            }

            Instant oldest = timestamps.peekFirst();
            Duration remaining = Duration.between(now, oldest.plus(window));
            return PasswordResetThrottleDecision.deny(
                    PasswordResetThrottleDecision.Reason.IP_BURST_LIMITED,
                    ceilSeconds(remaining)
            );
        }
    }

    private static final class EmailThrottleBucket {
        private final int maxWindowRequests;
        private final ArrayDeque<Instant> timestamps;
        private Instant lastAllowedAt;

        EmailThrottleBucket(int maxWindowRequests) {
            this.maxWindowRequests = maxWindowRequests;
            this.timestamps = new ArrayDeque<>(maxWindowRequests);
        }

        synchronized PasswordResetThrottleDecision tryAcquire(
                Instant now,
                Duration cooldown,
                Duration window
        ) {
            Instant cutoff = now.minus(window);
            while (!timestamps.isEmpty() && !timestamps.peekFirst().isAfter(cutoff)) {
                timestamps.pollFirst();
            }

            if (lastAllowedAt != null) {
                Instant cooldownEndsAt = lastAllowedAt.plus(cooldown);
                if (now.isBefore(cooldownEndsAt)) {
                    return PasswordResetThrottleDecision.deny(
                            PasswordResetThrottleDecision.Reason.EMAIL_COOLDOWN,
                            ceilSeconds(Duration.between(now, cooldownEndsAt))
                    );
                }
            }

            if (timestamps.size() >= maxWindowRequests) {
                Instant oldest = timestamps.peekFirst();
                Duration remaining = Duration.between(now, oldest.plus(window));
                return PasswordResetThrottleDecision.deny(
                        PasswordResetThrottleDecision.Reason.EMAIL_WINDOW_LIMITED,
                        ceilSeconds(remaining)
                );
            }

            lastAllowedAt = now;
            timestamps.addLast(now);
            return PasswordResetThrottleDecision.allow();
        }
    }
}
