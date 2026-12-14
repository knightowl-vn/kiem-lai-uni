package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsWorkerSchedulingPolicy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Validated configuration properties for controlled dedicated HLS worker scheduling (MS-08 HLS-2B3C1).
 *
 * <p>Disabled by default ({@code media.hls.worker.schedule.enabled=false}) so ordinary web startup
 * and integration tests never start autonomous background packaging loops.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.worker.schedule", name = "enabled", havingValue = "true")
public class HlsWorkerSchedulingProperties {

    private final boolean enabled;
    private final Duration idleBaseInterval;
    private final Duration idleMaxInterval;
    private final Duration workFollowUpDelay;
    private final Duration errorBackoffInterval;
    private final double idleJitterFraction;

    @Autowired
    public HlsWorkerSchedulingProperties(
            @Value("${media.hls.worker.schedule.enabled:false}") boolean enabled,
            @Value("${media.hls.worker.schedule.idle-base-interval:10s}") String idleBaseInterval,
            @Value("${media.hls.worker.schedule.idle-max-interval:60s}") String idleMaxInterval,
            @Value("${media.hls.worker.schedule.work-follow-up-delay:500ms}") String workFollowUpDelay,
            @Value("${media.hls.worker.schedule.error-backoff-interval:30s}") String errorBackoffInterval,
            @Value("${media.hls.worker.schedule.idle-jitter-fraction:0.15}") double idleJitterFraction
    ) {
        this(
                enabled,
                parseDuration("media.hls.worker.schedule.idle-base-interval", idleBaseInterval),
                parseDuration("media.hls.worker.schedule.idle-max-interval", idleMaxInterval),
                parseDuration("media.hls.worker.schedule.work-follow-up-delay", workFollowUpDelay),
                parseDuration("media.hls.worker.schedule.error-backoff-interval", errorBackoffInterval),
                idleJitterFraction
        );
    }

    public HlsWorkerSchedulingProperties(
            boolean enabled,
            Duration idleBaseInterval,
            Duration idleMaxInterval,
            Duration workFollowUpDelay,
            Duration errorBackoffInterval,
            double idleJitterFraction
    ) {
        if (!enabled) {
            throw new IllegalStateException(
                    "HlsWorkerSchedulingProperties must not be instantiated when media.hls.worker.schedule.enabled=false."
            );
        }
        HlsWorkerSchedulingPolicy validated = new HlsWorkerSchedulingPolicy(
                idleBaseInterval,
                idleMaxInterval,
                workFollowUpDelay,
                errorBackoffInterval,
                idleJitterFraction
        );
        this.enabled = true;
        this.idleBaseInterval = validated.idleBaseInterval();
        this.idleMaxInterval = validated.idleMaxInterval();
        this.workFollowUpDelay = validated.workFollowUpDelay();
        this.errorBackoffInterval = validated.errorBackoffInterval();
        this.idleJitterFraction = validated.idleJitterFraction();
    }

    public HlsWorkerSchedulingPolicy toPolicy() {
        return new HlsWorkerSchedulingPolicy(
                idleBaseInterval,
                idleMaxInterval,
                workFollowUpDelay,
                errorBackoffInterval,
                idleJitterFraction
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

    public Duration idleBaseInterval() {
        return idleBaseInterval;
    }

    public Duration idleMaxInterval() {
        return idleMaxInterval;
    }

    public Duration workFollowUpDelay() {
        return workFollowUpDelay;
    }

    public Duration errorBackoffInterval() {
        return errorBackoffInterval;
    }

    public double idleJitterFraction() {
        return idleJitterFraction;
    }
}
