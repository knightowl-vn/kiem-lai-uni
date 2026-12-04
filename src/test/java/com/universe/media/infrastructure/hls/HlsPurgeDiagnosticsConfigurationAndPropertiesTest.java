package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsPackagingWorkerScheduler;
import com.universe.media.application.hls.HlsPurgeDiagnosticsService;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.HlsPackagePurgeDiagnosticsPort;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.util.PropertyPlaceholderHelper;

import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

@DisplayName("MS-08 HLS-2B3C2A1: Read-Only Purge Diagnostics Dormancy & Fail-Closed Guard Tests")
class HlsPurgeDiagnosticsConfigurationAndPropertiesTest {

    private static final Instant T0 = Instant.parse("2026-12-04T00:00:00Z");

    @Test
    @DisplayName("C2A1 Tests 1, 2, 3, 14: Default dormancy, opt-in DB-only diagnostics without R2 creds/threads, and fail-closed execute-remote-delete=true")
    void dormancyOptInDiagnosticsAndFailClosedRemoteDeleteGuard() throws Exception {
        // Check application.properties keeps all purge & scheduler flags false by default
        Properties props = new Properties();
        try (InputStream in = new ClassPathResource("application.properties").getInputStream()) {
            props.load(in);
        }
        PropertyPlaceholderHelper placeholders = new PropertyPlaceholderHelper("${", "}", ":", null, false);
        PropertyPlaceholderHelper.PlaceholderResolver emptyEnv = name -> null;
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.purge.diagnostics.enabled"), emptyEnv))
                .isEqualTo("false");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.purge.diagnostics.default-candidate-limit"), emptyEnv))
                .isEqualTo("25");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.purge.diagnostics.max-candidate-limit"), emptyEnv))
                .isEqualTo("100");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.purge.diagnostics.quiet-horizon-target"), emptyEnv))
                .isEqualTo("36h");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.purge.enabled"), emptyEnv))
                .isEqualTo("false");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.purge.execute-remote-delete"), emptyEnv))
                .isEqualTo("false");

        ApplicationContextRunner baseRunner = new ApplicationContextRunner()
                .withBean(HlsPackagePurgeDiagnosticsPort.class, () -> mock(HlsPackagePurgeDiagnosticsPort.class))
                .withBean(ClockPort.class, () -> () -> T0)
                .withUserConfiguration(
                        HlsPurgeExecutionForbiddenValidator.class,
                        HlsPurgeDiagnosticsProperties.class,
                        HlsPurgeDiagnosticsConfiguration.class
                );

        // #1: Default (flags unset / false) creates ZERO diagnostics beans and passes forbidden validator
        baseRunner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(HlsPurgeExecutionForbiddenValidator.class);
            assertThat(ctx).doesNotHaveBean(HlsPurgeDiagnosticsProperties.class);
            assertThat(ctx).doesNotHaveBean(HlsPurgeDiagnosticsService.class);
            assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
            assertThat(ctx).doesNotHaveBean(RunOneHlsPackagingJobUseCase.class);
        });

        // #2 & #14: Enabling diagnostics=true works WITHOUT R2 creds and creates NO schedulers or background threads
        baseRunner.withPropertyValues("media.hls.purge.diagnostics.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(HlsPurgeDiagnosticsProperties.class);
                    assertThat(ctx).hasSingleBean(HlsPurgeDiagnosticsService.class);
                    assertThat(ctx).doesNotHaveBean(R2HlsStorageProperties.class);
                    assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
                    assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
                    assertThat(ctx).doesNotHaveBean(RunOneHlsPackagingJobUseCase.class);
                });

        // #3: execute-remote-delete=true MUST fail closed at Spring startup even if diagnostics=true or false
        baseRunner.withPropertyValues("media.hls.purge.execute-remote-delete=true")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
                });

        baseRunner.withPropertyValues(
                        "media.hls.purge.diagnostics.enabled=true",
                        "media.hls.purge.execute-remote-delete=true"
                )
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
                });

        // #3b: purge.enabled=true MUST also fail closed in C2A1
        baseRunner.withPropertyValues("media.hls.purge.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
                });

        assertThat(Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().contains("hls-purge") || t.getName().startsWith("hls-worker-"))
                .filter(Thread::isAlive)
                .count()).isZero();
    }

    @Test
    @DisplayName("C2A1: Rejects invalid diagnostics property bounds and disabled direct instantiation")
    void invalidDiagnosticsPropertiesRejected() {
        assertThatThrownBy(() -> new HlsPurgeDiagnosticsProperties(
                false, 25, 100, Duration.ofHours(36), 5, false
        )).isInstanceOf(IllegalStateException.class);

        assertThatThrownBy(() -> new HlsPurgeDiagnosticsProperties(
                true, 50, 25, Duration.ofHours(36), 5, false
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new HlsPurgeDiagnosticsProperties(
                true, 25, 101, Duration.ofHours(36), 5, false
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new HlsPurgeDiagnosticsProperties(
                true, 25, 100, Duration.ofHours(20), 5, false
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new HlsPurgeDiagnosticsProperties(
                true, 25, 100, " ", 5, false
        )).isInstanceOf(IllegalArgumentException.class);
    }
}
