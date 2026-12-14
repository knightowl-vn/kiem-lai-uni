package com.universe.media.infrastructure.hls;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

/**
 * Validated configuration properties for read-only HLS scratch orphan discovery diagnostics
 * (MS-08 HLS-2B3C3A1).
 *
 * <p>Disabled by default ({@code media.hls.scratch-orphan.diagnostics.enabled=false}) so normal
 * application startup, workers, and tests stay unaffected unless explicitly enabled.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.scratch-orphan.diagnostics", name = "enabled", havingValue = "true")
public class HlsScratchOrphanDiagnosticsProperties {

    private final boolean enabled;
    private final Path sourceTempRootDir;
    private final Path packagingScratchRootDir;
    private final int maxEntriesPerRoot;
    private final int maxFindings;
    private final Duration scanTimeout;

    @Autowired
    public HlsScratchOrphanDiagnosticsProperties(
            @Value("${media.hls.scratch-orphan.diagnostics.enabled:false}") boolean enabled,
            @Value("${media.hls.source-download.temp-root-dir:}") String sourceTempRootDir,
            @Value("${media.hls.packaging.scratch-root-dir:}") String packagingScratchRootDir,
            @Value("${media.hls.scratch-orphan.diagnostics.max-entries-per-root:100}") int maxEntriesPerRoot,
            @Value("${media.hls.scratch-orphan.diagnostics.max-findings:100}") int maxFindings,
            @Value("${media.hls.scratch-orphan.diagnostics.scan-timeout:5s}") String scanTimeout,
            @Value("${media.hls.scratch-orphan.diagnostics.allow-delete:false}") boolean allowDelete
    ) {
        this(
                enabled,
                HlsSourceDownloadProperties.resolveTempRoot(sourceTempRootDir),
                HlsPackagingProperties.resolveScratchRoot(packagingScratchRootDir),
                maxEntriesPerRoot,
                maxFindings,
                parseDuration("media.hls.scratch-orphan.diagnostics.scan-timeout", scanTimeout),
                allowDelete
        );
    }

    public HlsScratchOrphanDiagnosticsProperties(
            boolean enabled,
            Path sourceTempRootDir,
            Path packagingScratchRootDir,
            int maxEntriesPerRoot,
            int maxFindings,
            Duration scanTimeout,
            boolean allowDelete
    ) {
        if (!enabled) {
            throw new IllegalStateException(
                    "HlsScratchOrphanDiagnosticsProperties must not be instantiated when "
                            + "media.hls.scratch-orphan.diagnostics.enabled=false."
            );
        }
        if (allowDelete) {
            throw new IllegalStateException(
                    "Scratch orphan deletion is strictly forbidden in MS-08 HLS-2B3C3A1; "
                            + "media.hls.scratch-orphan.diagnostics.allow-delete must remain false."
            );
        }
        Objects.requireNonNull(sourceTempRootDir, "sourceTempRootDir cannot be null.");
        Objects.requireNonNull(packagingScratchRootDir, "packagingScratchRootDir cannot be null.");
        Path normalizedSource = sourceTempRootDir.toAbsolutePath().normalize();
        Path normalizedPackaging = packagingScratchRootDir.toAbsolutePath().normalize();
        HlsPackagingProperties.validateDirectoryOutsideWorktree(
                normalizedSource, "HLS source download tempRootDir");
        HlsPackagingProperties.validateDirectoryOutsideWorktree(
                normalizedPackaging, "HLS packaging scratchRootDir");
        HlsSourceDownloadProperties.validateDisjointFromPackagingScratch(normalizedSource, normalizedPackaging);

        HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery validated =
                new HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery(
                        maxEntriesPerRoot,
                        maxFindings,
                        scanTimeout
                );

        this.enabled = true;
        this.sourceTempRootDir = normalizedSource;
        this.packagingScratchRootDir = normalizedPackaging;
        this.maxEntriesPerRoot = validated.maxEntriesPerRoot();
        this.maxFindings = validated.maxFindings();
        this.scanTimeout = validated.scanTimeout();
    }

    public HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery toDefaultQuery() {
        return new HlsScratchOrphanDiagnosticsService.HlsScratchOrphanScanQuery(
                maxEntriesPerRoot,
                maxFindings,
                scanTimeout
        );
    }

    public boolean enabled() {
        return enabled;
    }

    public Path sourceTempRootDir() {
        return sourceTempRootDir;
    }

    public Path packagingScratchRootDir() {
        return packagingScratchRootDir;
    }

    public int maxEntriesPerRoot() {
        return maxEntriesPerRoot;
    }

    public int maxFindings() {
        return maxFindings;
    }

    public Duration scanTimeout() {
        return scanTimeout;
    }

    private static Duration parseDuration(String propertyName, String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(propertyName + " must not be blank.");
        }
        return DurationStyle.detectAndParse(raw.trim());
    }
}
