package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Objects;

/**
 * Validated runtime configuration for the controlled HLS packaging worker runtime (MS-08 HLS-2B3B2).
 *
 * <p>Disabled by default ({@code media.hls.worker.enabled=false}) so normal web startup and CI tests
 * never start packaging worker threads or claims.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.worker", name = "enabled", havingValue = "true")
public class HlsWorkerRuntimeProperties {

    public static final int DEFAULT_MAX_CONCURRENT_JOBS = 1;
    public static final Duration DEFAULT_LEASE_DURATION = Duration.ofMinutes(5);
    public static final Duration MIN_LEASE_DURATION = Duration.ofSeconds(30);
    public static final Duration MAX_LEASE_DURATION = Duration.ofMinutes(30);
    public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofSeconds(30);
    public static final Duration MIN_HEARTBEAT_INTERVAL = Duration.ofSeconds(5);
    public static final Duration DEFAULT_MAX_ATTEMPT_DURATION = Duration.ofMinutes(120);
    public static final Duration DEFAULT_EFFICIENT_MAX_ATTEMPT_DURATION = Duration.ofMinutes(480);
    public static final Duration MAX_ATTEMPT_DURATION_CEILING = Duration.ofHours(24);
    public static final Duration DEFAULT_OFFLINE_COMPUTATION_GRACE = HlsWorkerRuntimePolicy.DEFAULT_OFFLINE_COMPUTATION_GRACE;
    public static final Duration MAX_OFFLINE_COMPUTATION_GRACE = HlsWorkerRuntimePolicy.MAX_OFFLINE_COMPUTATION_GRACE;
    public static final Duration DEFAULT_SHUTDOWN_GRACE = Duration.ofSeconds(30);
    public static final Duration MIN_SHUTDOWN_GRACE = Duration.ofSeconds(1);
    public static final Duration MAX_SHUTDOWN_GRACE = Duration.ofMinutes(10);
    public static final long DEFAULT_MIN_ADMISSION_HEADROOM_BYTES = 512L * 1024L * 1024L;
    public static final long MAX_ADMISSION_HEADROOM_BYTES = 100L * 1024L * 1024L * 1024L;

    private final boolean enabled;
    private final int maxConcurrentJobs;
    private final Duration leaseDuration;
    private final Duration heartbeatInterval;
    private final Duration maxAttemptDuration;
    private final Duration efficientMaxAttemptDuration;
    private final Duration offlineComputationGrace;
    private final Duration shutdownGrace;
    private final long minAdmissionHeadroomBytes;
    private final HlsWorkerSourceLocalityMode sourceLocalityMode;

    @Autowired
    public HlsWorkerRuntimeProperties(
            @Value("${media.hls.worker.enabled:false}") boolean enabled,
            @Value("${media.hls.worker.max-concurrent-jobs:1}") int maxConcurrentJobs,
            @Value("${media.hls.worker.lease-duration:5m}") String leaseDuration,
            @Value("${media.hls.worker.heartbeat-interval:30s}") String heartbeatInterval,
            @Value("${media.hls.worker.max-attempt-duration:120m}") String maxAttemptDuration,
            @Value("${media.hls.worker.shutdown-grace:30s}") String shutdownGrace,
            @Value("${media.hls.worker.min-admission-headroom-bytes:536870912}") long minAdmissionHeadroomBytes,
            @Value("${media.hls.worker.source-locality-mode:AUTO}") String sourceLocalityMode,
            @Value("${media.hls.worker.efficient-max-attempt-duration:480m}") String efficientMaxAttemptDuration,
            @Value("${media.hls.worker.offline-computation-grace:15m}") String offlineComputationGrace
    ) {
        this(
                enabled,
                maxConcurrentJobs,
                parseDuration("media.hls.worker.lease-duration", leaseDuration),
                parseDuration("media.hls.worker.heartbeat-interval", heartbeatInterval),
                parseDuration("media.hls.worker.max-attempt-duration", maxAttemptDuration),
                parseDuration("media.hls.worker.shutdown-grace", shutdownGrace),
                minAdmissionHeadroomBytes,
                HlsWorkerSourceLocalityMode.parse(sourceLocalityMode),
                parseDuration("media.hls.worker.efficient-max-attempt-duration", efficientMaxAttemptDuration),
                parseDuration("media.hls.worker.offline-computation-grace", offlineComputationGrace)
        );
    }

    public HlsWorkerRuntimeProperties(
            boolean enabled,
            int maxConcurrentJobs,
            Duration leaseDuration,
            Duration heartbeatInterval,
            Duration maxAttemptDuration,
            Duration shutdownGrace,
            long minAdmissionHeadroomBytes
    ) {
        this(
                enabled,
                maxConcurrentJobs,
                leaseDuration,
                heartbeatInterval,
                maxAttemptDuration,
                shutdownGrace,
                minAdmissionHeadroomBytes,
                HlsWorkerSourceLocalityMode.AUTO,
                DEFAULT_EFFICIENT_MAX_ATTEMPT_DURATION
        );
    }

    public HlsWorkerRuntimeProperties(
            boolean enabled,
            int maxConcurrentJobs,
            Duration leaseDuration,
            Duration heartbeatInterval,
            Duration maxAttemptDuration,
            Duration shutdownGrace,
            long minAdmissionHeadroomBytes,
            HlsWorkerSourceLocalityMode sourceLocalityMode
    ) {
        this(
                enabled,
                maxConcurrentJobs,
                leaseDuration,
                heartbeatInterval,
                maxAttemptDuration,
                shutdownGrace,
                minAdmissionHeadroomBytes,
                sourceLocalityMode,
                DEFAULT_EFFICIENT_MAX_ATTEMPT_DURATION
        );
    }

    public HlsWorkerRuntimeProperties(
            boolean enabled,
            int maxConcurrentJobs,
            Duration leaseDuration,
            Duration heartbeatInterval,
            Duration maxAttemptDuration,
            Duration shutdownGrace,
            long minAdmissionHeadroomBytes,
            HlsWorkerSourceLocalityMode sourceLocalityMode,
            Duration efficientMaxAttemptDuration
    ) {
        this(
                enabled,
                maxConcurrentJobs,
                leaseDuration,
                heartbeatInterval,
                maxAttemptDuration,
                shutdownGrace,
                minAdmissionHeadroomBytes,
                sourceLocalityMode,
                efficientMaxAttemptDuration,
                DEFAULT_OFFLINE_COMPUTATION_GRACE
        );
    }

    public HlsWorkerRuntimeProperties(
            boolean enabled,
            int maxConcurrentJobs,
            Duration leaseDuration,
            Duration heartbeatInterval,
            Duration maxAttemptDuration,
            Duration shutdownGrace,
            long minAdmissionHeadroomBytes,
            HlsWorkerSourceLocalityMode sourceLocalityMode,
            Duration efficientMaxAttemptDuration,
            Duration offlineComputationGrace
    ) {
        if (!enabled) {
            throw new IllegalStateException(
                    "HlsWorkerRuntimeProperties must not be instantiated when media.hls.worker.enabled=false."
            );
        }
        if (maxConcurrentJobs < 1 || maxConcurrentJobs > HlsWorkerRuntimePolicy.MAX_CONCURRENT_JOBS) {
            throw new IllegalArgumentException(
                    "media.hls.worker.max-concurrent-jobs must be between 1 and "
                            + HlsWorkerRuntimePolicy.MAX_CONCURRENT_JOBS + ", got: " + maxConcurrentJobs
            );
        }
        Objects.requireNonNull(leaseDuration, "media.hls.worker.lease-duration cannot be null.");
        if (leaseDuration.compareTo(MIN_LEASE_DURATION) < 0 || leaseDuration.compareTo(MAX_LEASE_DURATION) > 0) {
            throw new IllegalArgumentException(
                    "media.hls.worker.lease-duration must be between " + MIN_LEASE_DURATION
                            + " and " + MAX_LEASE_DURATION + ", got: " + leaseDuration
            );
        }
        Objects.requireNonNull(heartbeatInterval, "media.hls.worker.heartbeat-interval cannot be null.");
        if (heartbeatInterval.compareTo(MIN_HEARTBEAT_INTERVAL) < 0) {
            throw new IllegalArgumentException(
                    "media.hls.worker.heartbeat-interval must be >= " + MIN_HEARTBEAT_INTERVAL
                            + ", got: " + heartbeatInterval
            );
        }
        if (heartbeatInterval.multipliedBy(3).compareTo(leaseDuration) > 0) {
            throw new IllegalArgumentException(
                    "media.hls.worker.heartbeat-interval (" + heartbeatInterval
                            + ") must be <= 1/3 of lease-duration (" + leaseDuration
                            + ") to tolerate transient renewal delays safely."
            );
        }
        Objects.requireNonNull(maxAttemptDuration, "media.hls.worker.max-attempt-duration cannot be null.");
        if (maxAttemptDuration.compareTo(leaseDuration) < 0
                || maxAttemptDuration.compareTo(MAX_ATTEMPT_DURATION_CEILING) > 0) {
            throw new IllegalArgumentException(
                    "media.hls.worker.max-attempt-duration must be between lease-duration (" + leaseDuration
                            + ") and " + MAX_ATTEMPT_DURATION_CEILING + ", got: " + maxAttemptDuration
            );
        }
        Objects.requireNonNull(efficientMaxAttemptDuration, "media.hls.worker.efficient-max-attempt-duration cannot be null.");
        if (efficientMaxAttemptDuration.compareTo(leaseDuration) < 0
                || efficientMaxAttemptDuration.compareTo(MAX_ATTEMPT_DURATION_CEILING) > 0) {
            throw new IllegalArgumentException(
                    "media.hls.worker.efficient-max-attempt-duration must be between lease-duration (" + leaseDuration
                            + ") and " + MAX_ATTEMPT_DURATION_CEILING + ", got: " + efficientMaxAttemptDuration
            );
        }
        Objects.requireNonNull(offlineComputationGrace, "media.hls.worker.offline-computation-grace cannot be null.");
        if (offlineComputationGrace.isNegative()
                || offlineComputationGrace.compareTo(MAX_OFFLINE_COMPUTATION_GRACE) > 0) {
            throw new IllegalArgumentException(
                    "media.hls.worker.offline-computation-grace must be between 0s and "
                            + MAX_OFFLINE_COMPUTATION_GRACE + ", got: " + offlineComputationGrace
            );
        }
        Objects.requireNonNull(shutdownGrace, "media.hls.worker.shutdown-grace cannot be null.");
        if (shutdownGrace.compareTo(MIN_SHUTDOWN_GRACE) < 0 || shutdownGrace.compareTo(MAX_SHUTDOWN_GRACE) > 0) {
            throw new IllegalArgumentException(
                    "media.hls.worker.shutdown-grace must be between " + MIN_SHUTDOWN_GRACE
                            + " and " + MAX_SHUTDOWN_GRACE + ", got: " + shutdownGrace
            );
        }
        if (minAdmissionHeadroomBytes < 0L || minAdmissionHeadroomBytes > MAX_ADMISSION_HEADROOM_BYTES) {
            throw new IllegalArgumentException(
                    "media.hls.worker.min-admission-headroom-bytes must be between 0 and "
                            + MAX_ADMISSION_HEADROOM_BYTES + ", got: " + minAdmissionHeadroomBytes
            );
        }
        this.enabled = true;
        this.maxConcurrentJobs = maxConcurrentJobs;
        this.leaseDuration = leaseDuration;
        this.heartbeatInterval = heartbeatInterval;
        this.maxAttemptDuration = maxAttemptDuration;
        this.efficientMaxAttemptDuration = efficientMaxAttemptDuration;
        this.offlineComputationGrace = offlineComputationGrace;
        this.shutdownGrace = shutdownGrace;
        this.minAdmissionHeadroomBytes = minAdmissionHeadroomBytes;
        this.sourceLocalityMode = Objects.requireNonNull(
                sourceLocalityMode, "media.hls.worker.source-locality-mode cannot be null."
        );
    }

    private static Duration parseDuration(String propertyName, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(propertyName + " must not be blank.");
        }
        return DurationStyle.detectAndParse(raw.trim());
    }

    public boolean enabled() {
        return enabled;
    }

    public int maxConcurrentJobs() {
        return maxConcurrentJobs;
    }

    public Duration leaseDuration() {
        return leaseDuration;
    }

    public Duration heartbeatInterval() {
        return heartbeatInterval;
    }

    public Duration maxAttemptDuration() {
        return maxAttemptDuration;
    }

    public Duration efficientMaxAttemptDuration() {
        return efficientMaxAttemptDuration;
    }

    public Duration offlineComputationGrace() {
        return offlineComputationGrace;
    }

    public Duration shutdownGrace() {
        return shutdownGrace;
    }

    public long minAdmissionHeadroomBytes() {
        return minAdmissionHeadroomBytes;
    }

    public HlsWorkerSourceLocalityMode sourceLocalityMode() {
        return sourceLocalityMode;
    }
}
