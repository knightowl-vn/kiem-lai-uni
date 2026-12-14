package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsPurgeDiagnosticsService;
import com.universe.media.application.ports.HlsPackagePurgeDiagnosticsPort;
import com.universe.shared.time.ClockPort;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Strictly read-only Spring wiring for HLS purge planning and diagnostics (MS-08 HLS-2B3C2A1).
 *
 * <p>Assembles ONLY when {@code media.hls.purge.diagnostics.enabled=true}. Does NOT require
 * R2 storage credentials, schedules zero background pollers or executors, and holds zero
 * dependencies on R2 storage or DB-mutating purge use cases.
 */
@Configuration
@ConditionalOnProperty(prefix = "media.hls.purge.diagnostics", name = "enabled", havingValue = "true")
public class HlsPurgeDiagnosticsConfiguration {

    @Bean
    public HlsPurgeDiagnosticsService hlsPurgeDiagnosticsService(
            HlsPackagePurgeDiagnosticsPort diagnosticsPort,
            ClockPort clockPort,
            HlsPurgeDiagnosticsProperties properties
    ) {
        return new HlsPurgeDiagnosticsService(
                diagnosticsPort,
                clockPort,
                properties.toDefaultQuery()
        );
    }
}
