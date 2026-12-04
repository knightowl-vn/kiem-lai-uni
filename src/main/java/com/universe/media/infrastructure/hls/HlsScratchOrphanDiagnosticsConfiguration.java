package com.universe.media.infrastructure.hls;

import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/**
 * Strictly read-only Spring wiring for HLS scratch orphan discovery diagnostics
 * (MS-08 HLS-2B3C3A1).
 *
 * <p>Activated only when {@code media.hls.scratch-orphan.diagnostics.enabled=true}.
 * Schedules zero background tasks or executors, holds zero R2 or database deletion
 * dependencies, and never permits scratch deletion.
 */
@Configuration
@ConditionalOnProperty(prefix = "media.hls.scratch-orphan.diagnostics", name = "enabled", havingValue = "true")
public class HlsScratchOrphanDiagnosticsConfiguration {

    @Bean
    public HlsScratchOrphanDiagnosticsService hlsScratchOrphanDiagnosticsService(
            HlsScratchOrphanDiagnosticsProperties properties,
            ObjectProvider<ClockPort> clockPortProvider
    ) {
        ClockPort clockPort = clockPortProvider.getIfAvailable();
        Clock clock = clockPort != null
                ? new Clock() {
                    @Override
                    public ZoneId getZone() {
                        return ZoneOffset.UTC;
                    }

                    @Override
                    public Clock withZone(ZoneId zone) {
                        return this;
                    }

                    @Override
                    public Instant instant() {
                        return clockPort.now();
                    }
                }
                : Clock.systemUTC();
        return new HlsScratchOrphanDiagnosticsService(
                properties.sourceTempRootDir(),
                properties.packagingScratchRootDir(),
                new HlsScratchOwnership(),
                clock,
                properties.toDefaultQuery()
        );
    }
}
