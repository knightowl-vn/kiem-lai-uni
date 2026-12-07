package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.CompleteVerifiedHlsPackagingUseCase;
import com.universe.media.application.hls.CompleteVerifiedHybridHlsPackagingJobUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsLocalPackagingPort;
import com.universe.media.application.hls.HlsPackagingWorkerScheduler;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HybridHlsPackagingCoordinator;
import com.universe.media.application.hls.MediaAudioSourceDownloadPort;
import com.universe.media.application.hls.MediaHlsHybridPackagingContractService;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.ProcessClaimedHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ProcessClaimedHybridHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaAudioSourceSnapshotUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageArtifactStoragePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.contracts.exceptions.HybridHlsPackagingDisabledException;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.infrastructure.storage.r2hls.HybridR2HlsStorageProperties;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.util.PropertyPlaceholderHelper;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MS08-HLS-HYBRID-RUNTIME-INTEGRATION01: Hybrid Worker Wiring, Isolation & Fail-Closed Configuration Tests")
class HybridHlsWorkerConfigurationAndWiringTest {

    private static final Instant T0 = Instant.parse("2026-12-06T12:00:00Z");

    @Configuration
    static class MockDepsConfig {
        @Bean ResolveMediaVideoSourceSnapshotUseCase resolveVideoUseCase() { return mock(ResolveMediaVideoSourceSnapshotUseCase.class); }
        @Bean ResolveMediaAudioSourceSnapshotUseCase resolveAudioUseCase() { return mock(ResolveMediaAudioSourceSnapshotUseCase.class); }
        @Bean MediaVideoSourceDownloadPort videoDownloadPort() { return mock(MediaVideoSourceDownloadPort.class); }
        @Bean MediaAudioSourceDownloadPort audioDownloadPort() { return mock(MediaAudioSourceDownloadPort.class); }
        @Bean HlsLocalPackagingPort legacyLocalPackagingPort() { return mock(HlsLocalPackagingPort.class); }
        @Bean LocalFfmpegHlsPackagingEngine packagingEngine() { return mock(LocalFfmpegHlsPackagingEngine.class); }
        @Bean HlsPackageArtifactStoragePort legacyStoragePort() { return mock(HlsPackageArtifactStoragePort.class); }
        @Bean HlsDualDestinationStoragePort dualStoragePort() { return mock(HlsDualDestinationStoragePort.class); }
        @Bean MediaHlsTrackPackagePort trackPackagePort() { return mock(MediaHlsTrackPackagePort.class); }
        @Bean CompleteVerifiedHlsPackagingUseCase legacyCompleteUseCase() { return mock(CompleteVerifiedHlsPackagingUseCase.class); }
        @Bean CompleteVerifiedHybridHlsPackagingJobUseCase hybridCompleteUseCase() { return mock(CompleteVerifiedHybridHlsPackagingJobUseCase.class); }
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
                        R2HlsStorageProperties.class,
                        HybridR2HlsStorageProperties.class,
                        HlsPackagingProperties.class,
                        HlsSourceDownloadProperties.class,
                        HlsPackagingWorkerCoreConfiguration.class,
                        HybridHlsPackagingCoordinator.class,
                        HybridHlsWorkerPrerequisiteValidator.class,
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
    @DisplayName("Default dormant configuration registers zero Hybrid/Legacy worker or scheduler beans")
    void defaultDormantStartupRegistersNoWorkers(@TempDir Path tmp) throws Exception {
        contextRunner(tmp.resolve("src"), tmp.resolve("work")).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(HybridHlsPackagingCoordinator.class);
            assertThat(ctx).doesNotHaveBean(ProcessClaimedHybridHlsPackagingLeaseUseCase.class);
            assertThat(ctx).doesNotHaveBean(ProcessClaimedHlsPackagingLeaseUseCase.class);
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
        assertThat(helper.replacePlaceholders(props.getProperty("media.hls.hybrid.request.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(helper.replacePlaceholders(props.getProperty("media.hls.hybrid.worker.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(helper.replacePlaceholders(props.getProperty("media.hls.hybrid.storage.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(helper.replacePlaceholders(props.getProperty("media.hls.hybrid.playback.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(helper.replacePlaceholders(props.getProperty("media.hls.worker.enabled"), emptyEnv)).isEqualTo("false");
        assertThat(helper.replacePlaceholders(props.getProperty("media.hls.worker.schedule.enabled"), emptyEnv)).isEqualTo("false");
    }

    @Test
    @DisplayName("Hybrid worker mode activates without legacy R2 flag and binds PUBLIC_HLS bucket")
    void hybridWorkerModeWiresCleanlyWithoutLegacyR2(@TempDir Path tmp) {
        contextRunner(tmp.resolve("src"), tmp.resolve("work"))
                .withPropertyValues(
                        "media.hls.packaging.enabled=true",
                        "media.hls.hybrid.storage.enabled=true",
                        "media.hls.hybrid.worker.enabled=true",
                        "media.hls.worker.enabled=true",
                        "media.hls.storage.r2.enabled=false",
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
                    assertThat(ctx).hasSingleBean(HybridHlsPackagingCoordinator.class);
                    assertThat(ctx).hasSingleBean(ProcessClaimedHybridHlsPackagingLeaseUseCase.class);
                    assertThat(ctx).doesNotHaveBean(ProcessClaimedHlsPackagingLeaseUseCase.class);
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
    @DisplayName("Partial Hybrid prerequisites and conflicting legacy+hybrid flags fail closed")
    void partialOrConflictingFlagsFailClosed(@TempDir Path tmp) {
        ApplicationContextRunner runner = contextRunner(tmp.resolve("src"), tmp.resolve("work"));

        // Hybrid worker enabled without hybrid storage -> fails closed
        runner.withPropertyValues(
                "media.hls.packaging.enabled=true",
                "media.hls.hybrid.worker.enabled=true",
                "media.hls.hybrid.storage.enabled=false"
        ).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });

        // Hybrid worker enabled without packaging -> fails closed
        runner.withPropertyValues(
                "media.hls.packaging.enabled=false",
                "media.hls.hybrid.worker.enabled=true",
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

        // Conflicting legacy R2 + hybrid worker -> fails closed
        runner.withPropertyValues(
                "media.hls.packaging.enabled=true",
                "media.hls.storage.r2.enabled=true",
                "media.hls.hybrid.storage.enabled=true",
                "media.hls.hybrid.worker.enabled=true",
                "media.hls.worker.enabled=true",
                "media.storage.r2-hls.bucket=kiemlai-hls-legacy",
                "media.storage.r2-hls.endpoint=https://example.r2.cloudflarestorage.com",
                "media.storage.r2-hls.access-key-id=leg-k",
                "media.storage.r2-hls.secret-access-key=leg-s",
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
    @DisplayName("Legacy worker mode continues to wire legacy ProcessClaimedHlsPackagingLeaseUseCase when Hybrid is disabled")
    void legacyModePreservedWhenHybridDisabled(@TempDir Path tmp) {
        contextRunner(tmp.resolve("src"), tmp.resolve("work"))
                .withPropertyValues(
                        "media.hls.packaging.enabled=true",
                        "media.hls.storage.r2.enabled=true",
                        "media.hls.worker.enabled=true",
                        "media.hls.hybrid.worker.enabled=false",
                        "media.storage.r2-hls.bucket=kiemlai-hls-legacy",
                        "media.storage.r2-hls.endpoint=https://example.r2.cloudflarestorage.com",
                        "media.storage.r2-hls.access-key-id=leg-k",
                        "media.storage.r2-hls.secret-access-key=leg-s"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(ProcessClaimedHlsPackagingLeaseUseCase.class);
                    assertThat(ctx).doesNotHaveBean(ProcessClaimedHybridHlsPackagingLeaseUseCase.class);
                    assertThat(ctx).hasSingleBean(RunOneHlsPackagingJobUseCase.class);
                    assertThat(ctx.getBean(HlsWorkerRuntimePolicy.class).outputBucketName())
                            .isEqualTo("kiemlai-hls-legacy");
                    assertThat(ctx.getBean(HlsWorkerRuntimePolicy.class).packagingMode())
                            .isEqualTo(MediaVideoPackagingMode.LEGACY);
                });
    }

    @Test
    @DisplayName("RI-02: Web-only process admits Hybrid requests independently of FFmpeg/worker; default disabled fails closed with zero DB writes")
    void webOnlyRequestAdmissionIndependentOfWorkerAndDisabledByDefault(@TempDir Path tmp) {
        // Default disabled -> fails closed with zero DB interactions
        contextRunner(tmp.resolve("src1"), tmp.resolve("work1")).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            MediaHlsHybridPackagingContractService svc = ctx.getBean(MediaHlsHybridPackagingContractService.class);
            assertThat(svc.isHybridRequestAdmissionEnabled()).isFalse();
            assertThatThrownBy(() -> svc.requestHybridPackaging(UUID.randomUUID(), List.of()))
                    .isInstanceOf(HybridHlsPackagingDisabledException.class);
            verifyNoInteractions(ctx.getBean(MediaAssetRepositoryPort.class));
            verifyNoInteractions(ctx.getBean(MediaVideoPackagingJobRepositoryPort.class));
            verifyNoInteractions(ctx.getBean(CreateMediaVideoPackagingJobUseCase.class));
        });

        // Web-only enabled -> request admission active with ZERO FFmpeg/worker/storage beans
        contextRunner(tmp.resolve("src2"), tmp.resolve("work2"))
                .withPropertyValues(
                        "media.hls.hybrid.request.enabled=true",
                        "media.hls.worker.enabled=false",
                        "media.hls.packaging.enabled=false",
                        "media.hls.hybrid.worker.enabled=false",
                        "media.hls.hybrid.storage.enabled=false"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(MediaHlsHybridPackagingContractService.class).isHybridRequestAdmissionEnabled()).isTrue();
                    assertThat(ctx).doesNotHaveBean(HybridHlsPackagingCoordinator.class);
                    assertThat(ctx).doesNotHaveBean(ProcessClaimedHybridHlsPackagingLeaseUseCase.class);
                    assertThat(ctx).doesNotHaveBean(RunOneHlsPackagingJobUseCase.class);
                    assertThat(ctx).doesNotHaveBean(HlsPackagingWorkerScheduler.class);
                });
    }
}
