package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsPackagingWorkerScheduler;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.util.PropertyPlaceholderHelper;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("MS-08 HLS-2B3C3A1: Read-Only Scratch Orphan Diagnostics Dormancy & Configuration Tests")
class HlsScratchOrphanDiagnosticsConfigurationAndPropertiesTest {

    private static final Instant T0 = Instant.parse("2026-12-04T12:00:00Z");

    @Test
    @DisplayName("C3A1 Tests 17, 18, 19: Default-off application.properties, dormant Spring boot, opt-in wiring, worktree/disjoint & allow-delete fail-closed guards")
    void dormancyOptInWiringAndFailClosedConfiguration(@TempDir Path tempDir) throws Exception {
        Properties props = new Properties();
        try (InputStream in = new ClassPathResource("application.properties").getInputStream()) {
            props.load(in);
        }
        PropertyPlaceholderHelper placeholders = new PropertyPlaceholderHelper("${", "}", ":", null, false);
        PropertyPlaceholderHelper.PlaceholderResolver emptyEnv = name -> null;

        assertThat(placeholders.replacePlaceholders(
                props.getProperty("media.hls.scratch-orphan.diagnostics.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(placeholders.replacePlaceholders(
                props.getProperty("media.hls.scratch-orphan.diagnostics.max-entries-per-root"), emptyEnv)).isEqualTo("100");
        assertThat(placeholders.replacePlaceholders(
                props.getProperty("media.hls.scratch-orphan.diagnostics.max-findings"), emptyEnv)).isEqualTo("100");
        assertThat(placeholders.replacePlaceholders(
                props.getProperty("media.hls.scratch-orphan.diagnostics.scan-timeout"), emptyEnv)).isEqualTo("5s");
        assertThat(placeholders.replacePlaceholders(
                props.getProperty("media.hls.scratch-orphan.diagnostics.allow-delete"), emptyEnv)).isEqualTo("false");

        ApplicationContextRunner baseRunner = new ApplicationContextRunner()
                .withBean(ClockPort.class, () -> () -> T0)
                .withUserConfiguration(
                        HlsScratchOrphanDiagnosticsProperties.class,
                        HlsScratchOrphanDiagnosticsConfiguration.class
                );

        // Default: zero scratch orphan diagnostic beans created
        baseRunner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(HlsScratchOrphanDiagnosticsProperties.class);
            assertThat(ctx).doesNotHaveBean(HlsScratchOrphanDiagnosticsService.class);
            assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
            assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
        });

        Path srcRoot = tempDir.resolve("diag-src");
        Path pkgRoot = tempDir.resolve("diag-pkg");

        // Opt-in enabled=true without DB, R2, or packaging workers boots cleanly and forbids deletion
        baseRunner.withPropertyValues(
                "media.hls.scratch-orphan.diagnostics.enabled=true",
                "media.hls.source-download.temp-root-dir=" + srcRoot.toAbsolutePath(),
                "media.hls.packaging.scratch-root-dir=" + pkgRoot.toAbsolutePath()
        ).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(HlsScratchOrphanDiagnosticsProperties.class);
            assertThat(ctx).hasSingleBean(HlsScratchOrphanDiagnosticsService.class);
            assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);

            HlsScratchOrphanDiagnosticsService service = ctx.getBean(HlsScratchOrphanDiagnosticsService.class);
            HlsScratchOrphanDiagnosticsService.HlsScratchOrphanReport report = service.scan();
            assertThat(report.deletionPermitted()).isFalse();
            assertThat(report.executionMode())
                    .isEqualTo(HlsScratchOrphanDiagnosticsService.ScratchScanExecutionMode.READ_ONLY_DRY_RUN);
            assertThat(report.scannedAt()).isEqualTo(T0);
        });

        // Fail closed when allow-delete=true
        baseRunner.withPropertyValues(
                "media.hls.scratch-orphan.diagnostics.enabled=true",
                "media.hls.scratch-orphan.diagnostics.allow-delete=true",
                "media.hls.source-download.temp-root-dir=" + srcRoot.toAbsolutePath(),
                "media.hls.packaging.scratch-root-dir=" + pkgRoot.toAbsolutePath()
        ).run(ctx -> assertThat(ctx).hasFailed());

        // Fail closed when source and packaging roots overlap
        baseRunner.withPropertyValues(
                "media.hls.scratch-orphan.diagnostics.enabled=true",
                "media.hls.source-download.temp-root-dir=" + srcRoot.toAbsolutePath(),
                "media.hls.packaging.scratch-root-dir=" + srcRoot.toAbsolutePath()
        ).run(ctx -> assertThat(ctx).hasFailed());

        // Fail closed when root is inside repository worktree
        baseRunner.withPropertyValues(
                "media.hls.scratch-orphan.diagnostics.enabled=true",
                "media.hls.source-download.temp-root-dir=" + Path.of("target/worktree-forbidden").toAbsolutePath(),
                "media.hls.packaging.scratch-root-dir=" + pkgRoot.toAbsolutePath()
        ).run(ctx -> assertThat(ctx).hasFailed());
    }
}
