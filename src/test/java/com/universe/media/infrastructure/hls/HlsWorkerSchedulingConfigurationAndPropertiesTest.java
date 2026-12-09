package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.CompleteVerifiedHlsPackagingUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsAutoEnqueueProperties;
import com.universe.media.application.hls.HlsLocalPackagingPort;
import com.universe.media.application.hls.HlsPackagingWorkerScheduler;
import com.universe.media.application.hls.HlsWorkerSchedulingPolicy;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.OptInHlsPackagingEnqueueCoordinator;
import com.universe.media.application.hls.ProcessClaimedHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageArtifactStoragePort;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.StorageProviderId;
import com.universe.media.infrastructure.storage.localfirst.LocalFirstSourceStorageProperties;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.util.PropertyPlaceholderHelper;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MS-08 HLS-2B3C1: Scheduler Configuration, Prerequisites, Validation & Dormancy Tests")
class HlsWorkerSchedulingConfigurationAndPropertiesTest {

    private static final Instant T0 = Instant.parse("2026-12-03T12:00:00Z");

    @Configuration
    static class MockSchedulerDepsConfig {
        @Bean ResolveMediaVideoSourceSnapshotUseCase resolveUseCase() { return mock(ResolveMediaVideoSourceSnapshotUseCase.class); }
        @Bean MediaVideoSourceDownloadPort downloadPort() { return mock(MediaVideoSourceDownloadPort.class); }
        @Bean HlsLocalPackagingPort localPackagingPort() { return mock(HlsLocalPackagingPort.class); }
        @Bean HlsPackageArtifactStoragePort storagePort() { return mock(HlsPackageArtifactStoragePort.class); }
        @Bean CompleteVerifiedHlsPackagingUseCase completeUseCase() { return mock(CompleteVerifiedHlsPackagingUseCase.class); }
        @Bean FailMediaVideoPackagingJobUseCase failUseCase() { return mock(FailMediaVideoPackagingJobUseCase.class); }
        @Bean ClaimMediaVideoPackagingJobUseCase claimJobUseCase() { return mock(ClaimMediaVideoPackagingJobUseCase.class); }
        @Bean HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase() { return mock(HeartbeatMediaVideoPackagingJobUseCase.class); }
        @Bean ClockPort clockPort() { return () -> T0; }
    }

    private ApplicationContextRunner schedulerContextRunner(Path tempRoot, Path scratchRoot) {
        return new ApplicationContextRunner()
                .withUserConfiguration(
                        MockSchedulerDepsConfig.class,
                        R2HlsStorageProperties.class,
                        HlsPackagingProperties.class,
                        HlsSourceDownloadProperties.class,
                        HlsPackagingWorkerCoreConfiguration.class,
                        HlsWorkerRuntimeProperties.class,
                        HlsWorkerPrerequisiteValidator.class,
                        HlsPackagingWorkerRuntimeConfiguration.class,
                        HlsWorkerSchedulingProperties.class,
                        HlsWorkerSchedulePrerequisiteValidator.class,
                        HlsPackagingWorkerSchedulingConfiguration.class
                )
                .withPropertyValues(
                        "media.hls.packaging.scratch-root-dir=" + scratchRoot.toAbsolutePath(),
                        "media.hls.source-download.temp-root-dir=" + tempRoot.toAbsolutePath()
                );
    }

    @Test
    @DisplayName("C1 Tests 1-4 & 6-7: Schedule dormant when missing/false, partial flags fail closed, enabled runs cleanly and stops on close")
    void schedulingConditionDormancyPrerequisitesAndLifecycle(@TempDir Path tmp) throws Exception {
        Path tempRoot = tmp.resolve("src");
        Path scratchRoot = tmp.resolve("work");
        ApplicationContextRunner runner = schedulerContextRunner(tempRoot, scratchRoot);

        // #1: Missing schedule flag creates no scheduler and starts no threads
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(HlsWorkerSchedulingProperties.class);
            assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
            assertThat(ctx).doesNotHaveBean(SmartLifecycle.class);
            assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
            verifyNoInteractions(ctx.getBean(ClaimMediaVideoPackagingJobUseCase.class));
        });

        // #2: Explicit schedule=false creates no scheduler even with all B2 worker flags enabled
        runner.withPropertyValues(
                "media.hls.worker.schedule.enabled=false",
                "media.hls.worker.enabled=true",
                "media.hls.packaging.enabled=true",
                "media.hls.storage.r2.enabled=true",
                "media.storage.r2-hls.bucket=kiemlai-hls-priv",
                "media.storage.r2-hls.endpoint=https://example.r2.cloudflarestorage.com",
                "media.storage.r2-hls.access-key-id=k",
                "media.storage.r2-hls.secret-access-key=s"
        ).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(RunOneHlsPackagingJobUseCase.class);
            assertThat(ctx).doesNotHaveBean(HlsWorkerSchedulingProperties.class);
            assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
            assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
            verifyNoInteractions(ctx.getBean(ClaimMediaVideoPackagingJobUseCase.class));
        });

        // #3: schedule=true with missing B2 prerequisites fails closed
        runner.withPropertyValues(
                "media.hls.worker.schedule.enabled=true",
                "media.hls.worker.enabled=false",
                "media.hls.packaging.enabled=true",
                "media.hls.storage.r2.enabled=true",
                "media.storage.r2-hls.bucket=kiemlai-hls-priv",
                "media.storage.r2-hls.endpoint=https://example.r2.cloudflarestorage.com",
                "media.storage.r2-hls.access-key-id=k",
                "media.storage.r2-hls.secret-access-key=s"
        ).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });

        runner.withPropertyValues(
                "media.hls.worker.schedule.enabled=true",
                "media.hls.worker.enabled=true",
                "media.hls.packaging.enabled=false",
                "media.hls.storage.r2.enabled=true",
                "media.storage.r2-hls.bucket=kiemlai-hls-priv",
                "media.storage.r2-hls.endpoint=https://example.r2.cloudflarestorage.com",
                "media.storage.r2-hls.access-key-id=k",
                "media.storage.r2-hls.secret-access-key=s"
        ).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });

        // #4: Partial flag combination without worker never activates packaging core or scheduler
        runner.withPropertyValues(
                "media.hls.packaging.enabled=true",
                "media.hls.storage.r2.enabled=false"
        ).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(ProcessClaimedHlsPackagingLeaseUseCase.class);
            assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
        });

        // #7: A3b auto-enqueue alone creates no scheduler or worker threads
        new ApplicationContextRunner()
                .withBean(HlsAutoEnqueueProperties.class, () -> new HlsAutoEnqueueProperties(true, false))
                .withBean(OptInHlsPackagingEnqueueCoordinator.class, () -> new OptInHlsPackagingEnqueueCoordinator(
                        new HlsAutoEnqueueProperties(true, false),
                        mock(com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase.class)
                ))
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
                    assertThat(ctx).doesNotHaveBean(RunOneHlsPackagingJobUseCase.class);
                });

        // Enabled all 4 flags -> dedicated scheduler starts, enforces CP05-A locality filter on claim, and shuts down cleanly on close
        CountDownLatch firstClaimSeen = new CountDownLatch(1);
        AtomicReference<HlsWorkerSourceLocalityFilter> seenLocalityFilter = new AtomicReference<>();
        new ApplicationContextRunner()
                .withBean(ResolveMediaVideoSourceSnapshotUseCase.class, () -> mock(ResolveMediaVideoSourceSnapshotUseCase.class))
                .withBean(MediaVideoSourceDownloadPort.class, () -> mock(MediaVideoSourceDownloadPort.class))
                .withBean(HlsLocalPackagingPort.class, () -> mock(HlsLocalPackagingPort.class))
                .withBean(HlsPackageArtifactStoragePort.class, () -> mock(HlsPackageArtifactStoragePort.class))
                .withBean(CompleteVerifiedHlsPackagingUseCase.class, () -> mock(CompleteVerifiedHlsPackagingUseCase.class))
                .withBean(FailMediaVideoPackagingJobUseCase.class, () -> mock(FailMediaVideoPackagingJobUseCase.class))
                .withBean(ClaimMediaVideoPackagingJobUseCase.class, () -> {
                    ClaimMediaVideoPackagingJobUseCase mockClaim = mock(ClaimMediaVideoPackagingJobUseCase.class);
                    when(mockClaim.claimNext(
                            anyString(),
                            any(Duration.class),
                            any(StorageProviderId.class),
                            anyString(),
                            anyInt(),
                            eq(MediaVideoPackagingMode.LEGACY),
                            any(HlsWorkerSourceLocalityFilter.class)
                    )).thenAnswer(inv -> {
                        seenLocalityFilter.set(inv.getArgument(6));
                        firstClaimSeen.countDown();
                        return Optional.empty();
                    });
                    return mockClaim;
                })
                .withBean(HeartbeatMediaVideoPackagingJobUseCase.class, () -> mock(HeartbeatMediaVideoPackagingJobUseCase.class))
                .withBean(ClockPort.class, () -> () -> T0)
                .withUserConfiguration(
                        R2HlsStorageProperties.class,
                        HlsPackagingProperties.class,
                        HlsSourceDownloadProperties.class,
                        HlsPackagingWorkerCoreConfiguration.class,
                        HlsWorkerRuntimeProperties.class,
                        HlsWorkerPrerequisiteValidator.class,
                        HlsPackagingWorkerRuntimeConfiguration.class,
                        HlsWorkerSchedulingProperties.class,
                        HlsWorkerSchedulePrerequisiteValidator.class,
                        HlsPackagingWorkerSchedulingConfiguration.class
                )
                .withPropertyValues(
                        "media.hls.packaging.scratch-root-dir=" + scratchRoot.toAbsolutePath(),
                        "media.hls.source-download.temp-root-dir=" + tempRoot.toAbsolutePath(),
                        "media.hls.worker.schedule.enabled=true",
                        "media.hls.worker.schedule.idle-base-interval=5s",
                        "media.hls.worker.schedule.idle-max-interval=30s",
                        "media.hls.worker.enabled=true",
                        "media.hls.packaging.enabled=true",
                        "media.hls.storage.r2.enabled=true",
                        "media.storage.r2-hls.bucket=kiemlai-hls-priv",
                        "media.storage.r2-hls.endpoint=https://example.r2.cloudflarestorage.com",
                        "media.storage.r2-hls.access-key-id=k",
                        "media.storage.r2-hls.secret-access-key=s"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(HlsPackagingWorkerScheduler.class);
                    assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
                    HlsPackagingWorkerScheduler scheduler = ctx.getBean(HlsPackagingWorkerScheduler.class);
                    assertThat(firstClaimSeen.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(seenLocalityFilter.get()).isEqualTo(
                            HlsWorkerSourceLocalityFilter.excludingProvider(LocalFirstSourceStorageProperties.PROVIDER_ID)
                    );
                    assertThat(scheduler.isRunning()).isTrue();
                    ctx.close();
                    assertThat(scheduler.isRunning()).isFalse();
                    assertThat(scheduler.isStopRequested()).isTrue();
                });

        // #6: Check application.properties keeps all worker/schedule/purge flags false by default
        Properties props = new Properties();
        try (InputStream in = new ClassPathResource("application.properties").getInputStream()) {
            props.load(in);
        }
        PropertyPlaceholderHelper placeholders = new PropertyPlaceholderHelper("${", "}", ":", null, false);
        PropertyPlaceholderHelper.PlaceholderResolver emptyEnv = name -> null;
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.auto-enqueue.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.packaging.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.storage.r2.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.worker.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.worker.schedule.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.purge.enabled", "false"), emptyEnv)).isEqualTo("false");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.worker.schedule.idle-base-interval"), emptyEnv)).isEqualTo("10s");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.worker.schedule.idle-max-interval"), emptyEnv)).isEqualTo("60s");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.worker.schedule.work-follow-up-delay"), emptyEnv)).isEqualTo("500ms");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.worker.schedule.error-backoff-interval"), emptyEnv)).isEqualTo("30s");
        assertThat(placeholders.replacePlaceholders(props.getProperty("media.hls.worker.schedule.idle-jitter-fraction"), emptyEnv)).isEqualTo("0.15");

        assertThat(Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith("hls-worker-scheduler-"))
                .filter(Thread::isAlive)
                .count()).isZero();
    }

    @Test
    @DisplayName("C1 Test 5: Rejects invalid scheduling intervals, zero/negative delays, inverted bounds, and invalid jitter")
    void invalidSchedulingPropertiesAndPolicyRejected() {
        // Explicit false constructor rejected
        assertThatThrownBy(() -> new HlsWorkerSchedulingProperties(
                false, Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofMillis(500), Duration.ofSeconds(30), 0.15d
        )).isInstanceOf(IllegalStateException.class);

        // Idle base < 5s rejected
        assertThatThrownBy(() -> new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(4), Duration.ofSeconds(60), Duration.ofMillis(500), Duration.ofSeconds(30), 0.15d
        )).isInstanceOf(IllegalArgumentException.class);

        // Zero/negative follow-up or error backoff rejected
        assertThatThrownBy(() -> new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(5), Duration.ofSeconds(60), Duration.ZERO, Duration.ofSeconds(30), 0.15d
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(5), Duration.ofSeconds(60), Duration.ofMillis(500), Duration.ofSeconds(-1), 0.15d
        )).isInstanceOf(IllegalArgumentException.class);

        // Max < base or > 1h rejected
        assertThatThrownBy(() -> new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(20), Duration.ofSeconds(10), Duration.ofMillis(500), Duration.ofSeconds(30), 0.15d
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(10), Duration.ofMinutes(61), Duration.ofMillis(500), Duration.ofSeconds(30), 0.15d
        )).isInstanceOf(IllegalArgumentException.class);

        // Work follow-up > 5m or error backoff > 1h rejected
        assertThatThrownBy(() -> new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofMinutes(6), Duration.ofSeconds(30), 0.15d
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofMillis(500), Duration.ofMinutes(61), 0.15d
        )).isInstanceOf(IllegalArgumentException.class);

        // Invalid jitter fractions rejected
        assertThatThrownBy(() -> new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofMillis(500), Duration.ofSeconds(30), -0.01d
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofMillis(500), Duration.ofSeconds(30), 0.51d
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(10), Duration.ofSeconds(60), Duration.ofMillis(500), Duration.ofSeconds(30), Double.NaN
        )).isInstanceOf(IllegalArgumentException.class);

        // Blank string duration rejected cleanly via properties parser
        assertThatThrownBy(() -> new HlsWorkerSchedulingProperties(
                true, " ", "60s", "500ms", "30s", 0.15d
        )).isInstanceOf(IllegalArgumentException.class);
    }
}
