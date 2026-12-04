package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsPurgeDiagnosticsService;
import com.universe.media.application.ports.HlsPackagePurgeDiagnosticsPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Validated configuration properties for read-only HLS purge planning and diagnostics
 * (MS-08 HLS-2B3C2A1).
 *
 * <p>Disabled by default ({@code media.hls.purge.diagnostics.enabled=false}) so web boot and
 * normal packaging workers stay untouched until explicitly enabled.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.purge.diagnostics", name = "enabled", havingValue = "true")
public class HlsPurgeDiagnosticsProperties {

    private final boolean enabled;
    private final int defaultCandidateLimit;
    private final int maxCandidateLimit;
    private final Duration quietHorizonTarget;
    private final int maxProtectedSamplePerStatus;
    private final boolean includeExactStatusCounts;

    @Autowired
    public HlsPurgeDiagnosticsProperties(
            @Value("${media.hls.purge.diagnostics.enabled:false}") boolean enabled,
            @Value("${media.hls.purge.diagnostics.default-candidate-limit:25}") int defaultCandidateLimit,
            @Value("${media.hls.purge.diagnostics.max-candidate-limit:100}") int maxCandidateLimit,
            @Value("${media.hls.purge.diagnostics.quiet-horizon-target:36h}") String quietHorizonTarget,
            @Value("${media.hls.purge.diagnostics.max-protected-sample-per-status:5}") int maxProtectedSamplePerStatus,
            @Value("${media.hls.purge.diagnostics.include-exact-status-counts:false}") boolean includeExactStatusCounts
    ) {
        this(
                enabled,
                defaultCandidateLimit,
                maxCandidateLimit,
                parseDuration("media.hls.purge.diagnostics.quiet-horizon-target", quietHorizonTarget),
                maxProtectedSamplePerStatus,
                includeExactStatusCounts
        );
    }

    public HlsPurgeDiagnosticsProperties(
            boolean enabled,
            int defaultCandidateLimit,
            int maxCandidateLimit,
            Duration quietHorizonTarget,
            int maxProtectedSamplePerStatus,
            boolean includeExactStatusCounts
    ) {
        if (!enabled) {
            throw new IllegalStateException(
                    "HlsPurgeDiagnosticsProperties must not be instantiated when media.hls.purge.diagnostics.enabled=false."
            );
        }
        if (maxCandidateLimit < 1 || maxCandidateLimit > HlsPackagePurgeDiagnosticsPort.MAX_DIAGNOSTIC_LIMIT) {
            throw new IllegalArgumentException(
                    "media.hls.purge.diagnostics.max-candidate-limit must be between 1 and "
                            + HlsPackagePurgeDiagnosticsPort.MAX_DIAGNOSTIC_LIMIT + ", got: " + maxCandidateLimit
            );
        }
        if (defaultCandidateLimit < 1 || defaultCandidateLimit > maxCandidateLimit) {
            throw new IllegalArgumentException(
                    "media.hls.purge.diagnostics.default-candidate-limit (" + defaultCandidateLimit
                            + ") must be between 1 and max-candidate-limit (" + maxCandidateLimit + ")."
            );
        }
        // Validate exact query bounds through HlsPurgePlanQuery domain contract
        HlsPurgeDiagnosticsService.HlsPurgePlanQuery validated = new HlsPurgeDiagnosticsService.HlsPurgePlanQuery(
                defaultCandidateLimit,
                defaultCandidateLimit,
                maxProtectedSamplePerStatus,
                includeExactStatusCounts,
                quietHorizonTarget
        );
        this.enabled = true;
        this.defaultCandidateLimit = validated.maxCandidates();
        this.maxCandidateLimit = maxCandidateLimit;
        this.quietHorizonTarget = validated.quietHorizonTarget();
        this.maxProtectedSamplePerStatus = validated.maxProtectedSamplePerStatus();
        this.includeExactStatusCounts = validated.includeExactStatusCounts();
    }

    public HlsPurgeDiagnosticsService.HlsPurgePlanQuery toDefaultQuery() {
        return new HlsPurgeDiagnosticsService.HlsPurgePlanQuery(
                defaultCandidateLimit,
                defaultCandidateLimit,
                maxProtectedSamplePerStatus,
                includeExactStatusCounts,
                quietHorizonTarget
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

    public int defaultCandidateLimit() {
        return defaultCandidateLimit;
    }

    public int maxCandidateLimit() {
        return maxCandidateLimit;
    }

    public Duration quietHorizonTarget() {
        return quietHorizonTarget;
    }

    public int maxProtectedSamplePerStatus() {
        return maxProtectedSamplePerStatus;
    }

    public boolean includeExactStatusCounts() {
        return includeExactStatusCounts;
    }
}
