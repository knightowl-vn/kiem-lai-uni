package com.universe.identity.infrastructure.email;

import com.universe.identity.application.ports.PasswordResetEmailFailureCategory;
import com.universe.identity.application.ports.PasswordResetMailHealthPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;

/**
 * Thread-safe, account-agnostic provider availability gate (circuit breaker) for SMTP delivery.
 *
 * <p>States:
 * <ul>
 *   <li>{@code HEALTHY}: Requests proceed normally; transient provider failures are tracked in a
 *       bounded sliding {@code failureWindow} so widely separated blips decay naturally.</li>
 *   <li>{@code UNAVAILABLE}: Provider-wide failure detected; all requests fail closed uniformly
 *       before user lookup until {@code openDuration} expires.</li>
 *   <li>{@code PROBING}: Single-flight recovery probe fenced by a monotonic {@code probeGeneration}
 *       owner token; late or unrelated callbacks from older generations or non-probe tasks cannot
 *       release, complete, or overwrite newer health state.</li>
 * </ul>
 *
 * <p>Does NOT execute blocking network probes on HTTP requests. Never logs credentials or PII.
 */
@Component
public class PasswordResetMailHealthGate implements PasswordResetMailHealthPort {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetMailHealthGate.class);
    private static final Duration DEFAULT_FAILURE_WINDOW = Duration.ofSeconds(300);

    private final int failureThreshold;
    private final Duration openDuration;
    private final Duration probeTimeout;
    private final Duration failureWindow;
    private final boolean staticConfigurationInvalid;

    private final Object lock = new Object();
    private State state;
    private final Deque<Instant> recentFailureTimestamps = new ArrayDeque<>();
    private PasswordResetEmailFailureCategory lastFailureCategory;
    private Instant openUntil;
    private Instant probeExpiresAt;
    private long probeGenerationSeq;
    private long activeProbeGeneration;

    @Autowired
    public PasswordResetMailHealthGate(
            @Value("${identity.password-reset.mail.health.failure-threshold:2}") int failureThreshold,
            @Value("${identity.password-reset.mail.health.open-duration-seconds:60}") long openDurationSeconds,
            @Value("${identity.password-reset.mail.health.probe-timeout-seconds:30}") long probeTimeoutSeconds,
            @Value("${identity.password-reset.mail.health.failure-window-seconds:300}") long failureWindowSeconds,
            @Value("${spring.mail.host:}") String mailHost,
            @Value("${spring.mail.username:}") String mailUsername,
            @Value("${spring.mail.password:}") String mailPassword,
            @Value("${app.mail.from:${spring.mail.username:}}") String senderEmail,
            @Value("${spring.mail.properties.mail.smtp.auth:true}") boolean smtpAuthEnabled
    ) {
        this(
                failureThreshold,
                Duration.ofSeconds(Math.max(1L, openDurationSeconds)),
                Duration.ofSeconds(Math.max(1L, probeTimeoutSeconds)),
                Duration.ofSeconds(Math.max(1L, failureWindowSeconds)),
                isStaticConfigInvalid(mailHost, mailUsername, mailPassword, senderEmail, smtpAuthEnabled)
        );
    }

    public PasswordResetMailHealthGate(
            int failureThreshold,
            long openDurationSeconds,
            long probeTimeoutSeconds,
            String mailHost,
            String mailUsername,
            String mailPassword,
            String senderEmail,
            boolean smtpAuthEnabled
    ) {
        this(
                failureThreshold,
                Duration.ofSeconds(Math.max(1L, openDurationSeconds)),
                Duration.ofSeconds(Math.max(1L, probeTimeoutSeconds)),
                DEFAULT_FAILURE_WINDOW,
                isStaticConfigInvalid(mailHost, mailUsername, mailPassword, senderEmail, smtpAuthEnabled)
        );
    }

    public PasswordResetMailHealthGate(
            int failureThreshold,
            Duration openDuration,
            Duration probeTimeout
    ) {
        this(failureThreshold, openDuration, probeTimeout, DEFAULT_FAILURE_WINDOW, false);
    }

    public PasswordResetMailHealthGate(
            int failureThreshold,
            Duration openDuration,
            Duration probeTimeout,
            boolean staticConfigurationInvalid
    ) {
        this(failureThreshold, openDuration, probeTimeout, DEFAULT_FAILURE_WINDOW, staticConfigurationInvalid);
    }

    public PasswordResetMailHealthGate(
            int failureThreshold,
            Duration openDuration,
            Duration probeTimeout,
            Duration failureWindow,
            boolean staticConfigurationInvalid
    ) {
        this.failureThreshold = Math.max(1, failureThreshold);
        this.openDuration = Objects.requireNonNull(openDuration, "openDuration must not be null");
        this.probeTimeout = Objects.requireNonNull(probeTimeout, "probeTimeout must not be null");
        this.failureWindow = Objects.requireNonNull(failureWindow, "failureWindow must not be null");
        if (this.failureWindow.isZero() || this.failureWindow.isNegative()) {
            throw new IllegalArgumentException("failureWindow must be positive");
        }
        this.staticConfigurationInvalid = staticConfigurationInvalid;
        this.probeGenerationSeq = NO_PROBE_GENERATION;
        this.activeProbeGeneration = NO_PROBE_GENERATION;
        if (staticConfigurationInvalid) {
            this.state = State.UNAVAILABLE;
            this.lastFailureCategory = PasswordResetEmailFailureCategory.CONFIGURATION_ERROR;
            this.openUntil = Instant.MAX;
            log.error("Password reset SMTP health gate initialized in UNAVAILABLE state due to incomplete static mail configuration.");
        } else {
            this.state = State.HEALTHY;
        }
    }

    @Override
    public AvailabilityPermit tryAcquireAvailability(Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        synchronized (lock) {
            if (staticConfigurationInvalid) {
                return AvailabilityPermit.unavailable();
            }

            if (state == State.HEALTHY) {
                pruneExpiredFailuresLocked(now);
                return AvailabilityPermit.allowed();
            }

            if (state == State.UNAVAILABLE) {
                if (openUntil != null && now.isBefore(openUntil)) {
                    return AvailabilityPermit.unavailable();
                }
                state = State.PROBING;
                activeProbeGeneration = ++probeGenerationSeq;
                probeExpiresAt = now.plus(probeTimeout);
                log.info(
                        "Password reset SMTP health gate transitioning UNAVAILABLE -> PROBING (single-flight probeGeneration={}).",
                        activeProbeGeneration
                );
                return AvailabilityPermit.probeAllowed(activeProbeGeneration);
            }

            // state == PROBING
            if (probeExpiresAt != null && !now.isBefore(probeExpiresAt)) {
                // Previous probe timed out without reporting; advance generation to fence off the hung worker.
                activeProbeGeneration = ++probeGenerationSeq;
                probeExpiresAt = now.plus(probeTimeout);
                log.warn(
                        "Previous password reset SMTP probe permit expired; granting fresh single-flight probeGeneration={}.",
                        activeProbeGeneration
                );
                return AvailabilityPermit.probeAllowed(activeProbeGeneration);
            }
            return AvailabilityPermit.unavailable();
        }
    }

    @Override
    public void releaseUnusedProbe(long probeGeneration, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        if (probeGeneration <= NO_PROBE_GENERATION) {
            return;
        }
        synchronized (lock) {
            if (staticConfigurationInvalid
                    || state != State.PROBING
                    || activeProbeGeneration != probeGeneration) {
                return;
            }
            // Return to UNAVAILABLE with openUntil = now so the next real SMTP candidate can probe immediately.
            state = State.UNAVAILABLE;
            openUntil = now;
            probeExpiresAt = null;
            activeProbeGeneration = NO_PROBE_GENERATION;
        }
    }

    @Override
    public void recordSuccess(long probeGeneration, Instant now) {
        Objects.requireNonNull(now, "now must not be null");
        synchronized (lock) {
            if (staticConfigurationInvalid) {
                return;
            }
            if (probeGeneration > NO_PROBE_GENERATION) {
                if (state != State.PROBING || activeProbeGeneration != probeGeneration) {
                    // Late/stale probe callback from an older generation MUST NOT overwrite newer health state.
                    return;
                }
                State previous = state;
                state = State.HEALTHY;
                recentFailureTimestamps.clear();
                lastFailureCategory = null;
                openUntil = null;
                probeExpiresAt = null;
                activeProbeGeneration = NO_PROBE_GENERATION;
                log.info(
                        "Password reset SMTP health gate recovered: {} -> HEALTHY (probeGeneration={})",
                        previous,
                        probeGeneration
                );
                return;
            }

            // Non-probe success applies only while HEALTHY; late pre-outage successes never bypass UNAVAILABLE/PROBING.
            if (state == State.HEALTHY) {
                recentFailureTimestamps.clear();
                lastFailureCategory = null;
            }
        }
    }

    @Override
    public void recordProviderFailure(
            long probeGeneration,
            PasswordResetEmailFailureCategory category,
            Instant now
    ) {
        Objects.requireNonNull(category, "category must not be null");
        Objects.requireNonNull(now, "now must not be null");
        if (!category.isProviderWide()) {
            // Per-recipient rejections must NEVER open the global provider health gate.
            return;
        }

        synchronized (lock) {
            if (staticConfigurationInvalid) {
                return;
            }

            if (probeGeneration > NO_PROBE_GENERATION) {
                if (state != State.PROBING || activeProbeGeneration != probeGeneration) {
                    // Stale/expired probe failure MUST NOT overwrite newer PROBING, UNAVAILABLE, or HEALTHY state.
                    return;
                }
                pruneExpiredFailuresLocked(now);
                recentFailureTimestamps.addLast(now);
                lastFailureCategory = category;
                State previous = state;
                state = State.UNAVAILABLE;
                openUntil = now.plus(openDuration);
                probeExpiresAt = null;
                activeProbeGeneration = NO_PROBE_GENERATION;
                log.error(
                        "Password reset SMTP health gate re-opened: {} -> UNAVAILABLE probeGeneration={} category={} windowFailures={} openDurationSec={}",
                        previous,
                        probeGeneration,
                        category,
                        recentFailureTimestamps.size(),
                        openDuration.toSeconds()
                );
                return;
            }

            // Non-probe failure applies only while HEALTHY; late pre-outage failures cannot clobber active PROBING or extend UNAVAILABLE.
            if (state != State.HEALTHY) {
                return;
            }

            pruneExpiredFailuresLocked(now);
            recentFailureTimestamps.addLast(now);
            lastFailureCategory = category;

            boolean shouldOpen = category.isImmediateOutageTrigger()
                    || recentFailureTimestamps.size() >= failureThreshold;

            if (shouldOpen) {
                State previous = state;
                state = State.UNAVAILABLE;
                openUntil = now.plus(openDuration);
                probeExpiresAt = null;
                activeProbeGeneration = NO_PROBE_GENERATION;
                log.error(
                        "Password reset SMTP health gate opened: {} -> UNAVAILABLE category={} windowFailures={} openDurationSec={}",
                        previous,
                        category,
                        recentFailureTimestamps.size(),
                        openDuration.toSeconds()
                );
            }
        }
    }

    @Override
    public Snapshot getSnapshot() {
        synchronized (lock) {
            return new Snapshot(
                    state,
                    recentFailureTimestamps.size(),
                    lastFailureCategory,
                    openUntil,
                    activeProbeGeneration
            );
        }
    }

    private void pruneExpiredFailuresLocked(Instant now) {
        Instant cutoff = now.minus(failureWindow);
        recentFailureTimestamps.removeIf(ts -> !ts.isAfter(cutoff));
        if (recentFailureTimestamps.isEmpty() && state == State.HEALTHY) {
            lastFailureCategory = null;
        }
    }

    private static boolean isStaticConfigInvalid(
            String mailHost,
            String mailUsername,
            String mailPassword,
            String senderEmail,
            boolean smtpAuthEnabled
    ) {
        if (mailHost == null || mailHost.isBlank()) {
            return true;
        }
        if (!SpringMailPasswordResetAdapter.isValidSenderAddress(senderEmail)) {
            return true;
        }
        if (smtpAuthEnabled && (mailUsername == null || mailUsername.isBlank()
                || mailPassword == null || mailPassword.isBlank())) {
            return true;
        }
        return false;
    }
}
