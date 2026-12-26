package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPackagingRetentionPolicy;
import com.universe.media.application.hls.HlsPackagingWorkerScheduler;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HybridHlsAudioPackagingCoordinator;
import com.universe.media.application.hls.IncrementalHlsRenditionCoordinator;
import com.universe.media.application.hls.MediaAudioSourceDownloadPort;
import com.universe.media.application.hls.MediaHlsHybridPackagingContractService;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.ProcessClaimedHybridHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaAudioSourceSnapshotUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.infrastructure.storage.r2hls.HybridR2HlsStorageProperties;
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
import java.time.Instant;
import java.util.Optional;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MS08-VIDEO-LEGACY-RETIREMENT02: Canonical Single-Pipeline Immutable HLS Worker Wiring & Configuration Tests")
class HybridHlsWorkerConfigurationAndWiringTest {

    private static final Instant T0 = Instant.parse("2026-12-06T12:00:00Z");

    @Configuration
    static class MockDepsConfig {
        @Bean ResolveMediaVideoSourceSnapshotUseCase resolveVideoUseCase() { return mock(ResolveMediaVideoSourceSnapshotUseCase.class); }
        @Bean ResolveMediaAudioSourceSnapshotUseCase resolveAudioUseCase() { return mock(ResolveMediaAudioSourceSnapshotUseCase.class); }
        @Bean MediaVideoSourceDownloadPort videoDownloadPort() { return mock(MediaVideoSourceDownloadPort.class); }
        @Bean MediaAudioSourceDownloadPort audioDownloadPort() { return mock(MediaAudioSourceDownloadPort.class); }
        @Bean LocalFfmpegHlsPackagingEngine packagingEngine() { return mock(LocalFfmpegHlsPackagingEngine.class); }
        @Bean HlsDualDestinationStoragePort dualStoragePort() { return mock(HlsDualDestinationStoragePort.class); }
        @Bean MediaHlsTrackPackagePort trackPackagePort() { return mock(MediaHlsTrackPackagePort.class); }
        @Bean MediaHlsVideoRenditionPort renditionPort() { return mock(MediaHlsVideoRenditionPort.class); }
        @Bean HlsRenditionRemoteVerificationService remoteVerificationService() { return mock(HlsRenditionRemoteVerificationService.class); }
        @Bean HlsPackagingRetentionPolicy retentionPolicy() { return mock(HlsPackagingRetentionPolicy.class); }
        @Bean CompleteVerifiedIncrementalHlsPublicationUseCase incrementalCompleteUseCase() { return mock(CompleteVerifiedIncrementalHlsPublicationUseCase.class); }
        @Bean FailMediaVideoPackagingJobUseCase failUseCase() { return mock(FailMediaVideoPackagingJobUseCase.class); }
        @Bean ClaimMediaVideoPackagingJobUseCase claimUseCase() {
            ClaimMediaVideoPackagingJobUseCase mockClaim = mock(ClaimMediaVideoPackagingJobUseCase.class);
            when(mockClaim.claimNext(any(), any(), any(), any(), anyInt())).thenReturn(Optional.empty());
            return mockClaim;
        }
        @Bean HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase() { return mock(HeartbeatMediaVideoPackagingJobUseCase.class); }
        @Bean MediaAssetRepositoryPort mediaAssetRepositoryPort() { return mock(MediaAssetRepositoryPort.class); }
        @Bean MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort() { return mock(MediaAssetVersionRepositoryPort.class); }
        @Bean MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort() { return mock(MediaVideoPackagingJobRepositoryPort.class); }
        @Bean CreateMediaVideoPackagingJobUseCase createJobUseCase() { return mock(CreateMediaVideoPackagingJobUseCase.class); }
        @Bean ClockPort clockPort() { return () -> T0; }
    }

    private ApplicationContextRunner contextRunner(Path tempRoot, Path scratchRoot) {
        return new ApplicationContextRunner()
                .withUserConfiguration(
                        MockDepsConfig.class,
                        HybridR2HlsStorageProperties.class,
                        HlsPackagingProperties.class,
                        HlsSourceDownloadProperties.class,
                        HybridHlsPackagingWorkerConfiguration.class,
                        HlsWorkerRuntimeProperties.class,
                        HlsWorkerPrerequisiteValidator.class,
                        HlsPackagingWorkerRuntimeConfiguration.class,
                        HlsWorkerSchedulingProperties.class,
                        HlsWorkerSchedulePrerequisiteValidator.class,
                        HlsPackagingWorkerSchedulingConfiguration.class,
                        MediaHlsHybridPackagingContractService.class
                )
                .withPropertyValues(
                        "media.hls.packaging.scratch-root-dir=" + scratchRoot.toAbsolutePath(),
                        "media.hls.source-download.temp-root-dir=" + tempRoot.toAbsolutePath()
                );
    }

    @Test
    @DisplayName("Default dormant configuration registers zero worker or scheduler beans and retired pipeline flags are removed")
    void defaultDormantStartupRegistersNoWorkers(@TempDir Path tmp) throws Exception {
        contextRunner(tmp.resolve("src"), tmp.resolve("work")).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(IncrementalHlsRenditionCoordinator.class);
            assertThat(ctx).doesNotHaveBean(HybridHlsAudioPackagingCoordinator.class);
            assertThat(ctx).doesNotHaveBean(ProcessClaimedHybridHlsPackagingLeaseUseCase.class);
            assertThat(ctx).doesNotHaveBean(RunOneHlsPackagingJobUseCase.class);
            assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
            assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
            verifyNoInteractions(ctx.getBean(ClaimMediaVideoPackagingJobUseCase.class));
        });

        Properties props = new Properties();
        try (InputStream in = new ClassPathResource("application.properties").getInputStream()) {
            props.load(in);
        }
        PropertyPlaceholderHelper helper = new PropertyPlaceholderHelper("${", "}", ":", null, false);
        PropertyPlaceholderHelper.PlaceholderResolver emptyEnv = name -> null;
        assertThat(props.getProperty("media.hls.hybrid.request.enabled")).isNull();
        assertThat(props.getProperty("media.hls.hybrid.worker.enabled")).isNull();
        assertThat(props.getProperty("media.hls.storage.r2.enabled")).isNull();
        assertThat(props.getProperty("media.hls.incremental-renditions.enabled")).isNull();
        assertThat(helper.replacePlaceholders(props.getProperty("media.hls.hybrid.storage.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(helper.replacePlaceholders(props.getProperty("media.hls.hybrid.playback.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(helper.replacePlaceholders(props.getProperty("media.hls.worker.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(helper.replacePlaceholders(props.getProperty("media.hls.worker.schedule.enabled"), emptyEnv)).isEqualTo("false");
    }

    @Test
    @DisplayName("Canonical worker activates with packaging + hybrid storage + worker enabled and binds PUBLIC_HLS bucket")
    void canonicalWorkerModeWiresCleanly(@TempDir Path tmp) {
        contextRunner(tmp.resolve("src"), tmp.resolve("work"))
                .withPropertyValues(
                        "media.hls.packaging.enabled=true",
                        "media.hls.hybrid.storage.enabled=true",
                        "media.hls.worker.enabled=true",
                        "media.storage.r2-hls-public.bucket=kiemlai-hls-pub",
                        "media.storage.r2-hls-public.endpoint=https://example.r2.cloudflarestorage.com",
                        "media.storage.r2-hls-public.access-key-id=pub-k",
                        "media.storage.r2-hls-public.secret-access-key=pub-s",
                        "media.storage.r2-hls-private.bucket=kiemlai-hls-priv",
                        "media.storage.r2-hls-private.endpoint=https://example.r2.cloudflarestorage.com",
                        "media.storage.r2-hls-private.access-key-id=priv-k",
                        "media.storage.r2-hls-private.secret-access-key=priv-s"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(IncrementalHlsRenditionCoordinator.class);
                    assertThat(ctx).hasSingleBean(HybridHlsAudioPackagingCoordinator.class);
                    assertThat(ctx).hasSingleBean(ProcessClaimedHybridHlsPackagingLeaseUseCase.class);
                    assertThat(ctx).hasSingleBean(RunOneHlsPackagingJobUseCase.class);
                    assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
                    assertThat(ctx.getBean(HlsWorkerRuntimePolicy.class).outputBucketName())
                            .isEqualTo("kiemlai-hls-pub");
                    assertThat(ctx.getBean(HlsWorkerRuntimePolicy.class).packagingMode())
                            .isEqualTo(MediaVideoPackagingMode.HYBRID);
                    verifyNoInteractions(ctx.getBean(ClaimMediaVideoPackagingJobUseCase.class));
                });
    }

    @Test
    @DisplayName("Scheduled headless worker activates scheduler and SmartLifecycle using canonical flags only")
    void scheduledHeadlessWorkerWiresWithoutLegacyHybridWorkerFlag(@TempDir Path tmp) {
        contextRunner(tmp.resolve("src-sched"), tmp.resolve("work-sched"))
                .withPropertyValues(
                        "media.hls.packaging.enabled=true",
                        "media.hls.hybrid.storage.enabled=true",
                        "media.hls.worker.enabled=true",
                        "media.hls.worker.schedule.enabled=true",
                        "media.storage.r2-hls-public.bucket=kiemlai-hls-pub",
                        "media.storage.r2-hls-public.endpoint=https://example.r2.cloudflarestorage.com",
                        "media.storage.r2-hls-public.access-key-id=pub-k",
                        "media.storage.r2-hls-public.secret-access-key=pub-s",
                        "media.storage.r2-hls-private.bucket=kiemlai-hls-priv",
                        "media.storage.r2-hls-private.endpoint=https://example.r2.cloudflarestorage.com",
                        "media.storage.r2-hls-private.access-key-id=priv-k",
                        "media.storage.r2-hls-private.secret-access-key=priv-s"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(IncrementalHlsRenditionCoordinator.class);
                    assertThat(ctx).hasSingleBean(HybridHlsAudioPackagingCoordinator.class);
                    assertThat(ctx).hasSingleBean(ProcessClaimedHybridHlsPackagingLeaseUseCase.class);
                    assertThat(ctx).hasSingleBean(RunOneHlsPackagingJobUseCase.class);
                    assertThat(ctx).hasSingleBean(HlsPackagingWorkerScheduler.class);
                    assertThat(ctx).hasSingleBean(SmartLifecycle.class);
                });
    }

    @Test
    @DisplayName("Partial worker prerequisites fail closed when packaging or hybrid storage is missing")
    void partialWorkerPrerequisitesFailClosed(@TempDir Path tmp) {
        ApplicationContextRunner runner = contextRunner(tmp.resolve("src"), tmp.resolve("work"));

        // Worker enabled without hybrid storage -> fails closed
        runner.withPropertyValues(
                "media.hls.packaging.enabled=true",
                "media.hls.worker.enabled=true",
                "media.hls.hybrid.storage.enabled=false"
        ).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });

        // Worker enabled without packaging -> fails closed
        runner.withPropertyValues(
                "media.hls.packaging.enabled=false",
                "media.hls.worker.enabled=true",
                "media.hls.hybrid.storage.enabled=true",
                "media.storage.r2-hls-public.bucket=kiemlai-hls-pub",
                "media.storage.r2-hls-public.endpoint=https://example.r2.cloudflarestorage.com",
                "media.storage.r2-hls-public.access-key-id=pub-k",
                "media.storage.r2-hls-public.secret-access-key=pub-s",
                "media.storage.r2-hls-private.bucket=kiemlai-hls-priv",
                "media.storage.r2-hls-private.endpoint=https://example.r2.cloudflarestorage.com",
                "media.storage.r2-hls-private.access-key-id=priv-k",
                "media.storage.r2-hls-private.secret-access-key=priv-s"
        ).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });
    }

    @Test
    @DisplayName("Web-only process admits canonical HLS requests by default with zero FFmpeg/worker/storage beans")
    void webOnlyRequestAdmissionActiveByDefaultWithZeroWorkerBeans(@TempDir Path tmp) {
        contextRunner(tmp.resolve("src2"), tmp.resolve("work2"))
                .withPropertyValues(
                        "media.hls.worker.enabled=false",
                        "media.hls.packaging.enabled=false",
                        "media.hls.hybrid.storage.enabled=false"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(MediaHlsHybridPackagingContractService.class).isHybridRequestAdmissionEnabled()).isTrue();
                    assertThat(ctx).doesNotHaveBean(IncrementalHlsRenditionCoordinator.class);
                    assertThat(ctx).doesNotHaveBean(HybridHlsAudioPackagingCoordinator.class);
                    assertThat(ctx).doesNotHaveBean(ProcessClaimedHybridHlsPackagingLeaseUseCase.class);
                    assertThat(ctx).doesNotHaveBean(RunOneHlsPackagingJobUseCase.class);
                    assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
                });
    }

    @Test
    @DisplayName("Web-only role with hybrid storage enabled still registers zero worker, coordinator, or scheduler beans")
    void webOnlyWithHybridStorageRegistersZeroWorkerBeans(@TempDir Path tmp) {
        contextRunner(tmp.resolve("src-web"), tmp.resolve("work-web"))
                .withPropertyValues(
                        "media.hls.worker.enabled=false",
                        "media.hls.worker.schedule.enabled=false",
                        "media.hls.packaging.enabled=false",
                        "media.hls.hybrid.storage.enabled=true",
                        "media.storage.r2-hls-public.bucket=kiemlai-hls-pub",
                        "media.storage.r2-hls-public.endpoint=https://example.r2.cloudflarestorage.com",
                        "media.storage.r2-hls-public.access-key-id=pub-k",
                        "media.storage.r2-hls-public.secret-access-key=pub-s",
                        "media.storage.r2-hls-private.bucket=kiemlai-hls-priv",
                        "media.storage.r2-hls-private.endpoint=https://example.r2.cloudflarestorage.com",
                        "media.storage.r2-hls-private.access-key-id=priv-k",
                        "media.storage.r2-hls-private.secret-access-key=priv-s"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(IncrementalHlsRenditionCoordinator.class);
                    assertThat(ctx).doesNotHaveBean(HybridHlsAudioPackagingCoordinator.class);
                    assertThat(ctx).doesNotHaveBean(ProcessClaimedHybridHlsPackagingLeaseUseCase.class);
                    assertThat(ctx).doesNotHaveBean(RunOneHlsPackagingJobUseCase.class);
                    assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
                });
    }
}
