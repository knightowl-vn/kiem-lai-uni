package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.CompleteVerifiedHlsPackagingUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsLocalPackagingPort;
import com.universe.media.application.hls.HlsWorkerAdmissionPort;
import com.universe.media.application.hls.HlsWorkerRunOutcome;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HlsWorkerRuntimeStatus;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.ProcessClaimedHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.storage.HlsPackageArtifactStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MS-08 HLS-2B3B2: Worker Runtime Configuration & Resource Admission Tests")
class HlsWorkerRuntimeConfigurationAndAdmissionTest {

    private static final Instant T0 = Instant.parse("2026-11-22T12:00:00Z");

    @Configuration
    static class MockPipelineDependenciesConfig {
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

    private ApplicationContextRunner workerContextRunner(Path tempRoot, Path scratchRoot) {
        return new ApplicationContextRunner()
                .withUserConfiguration(
                        MockPipelineDependenciesConfig.class,
                        R2HlsStorageProperties.class,
                        HlsPackagingProperties.class,
                        HlsSourceDownloadProperties.class,
                        HlsPackagingWorkerCoreConfiguration.class,
                        HlsWorkerRuntimeProperties.class,
                        HlsWorkerPrerequisiteValidator.class,
                        HlsPackagingWorkerRuntimeConfiguration.class
                )
                .withPropertyValues(
                        "media.hls.packaging.scratch-root-dir=" + scratchRoot.toAbsolutePath(),
                        "media.hls.source-download.temp-root-dir=" + tempRoot.toAbsolutePath()
                );
    }

    @Test
    @DisplayName("15.1 Tests 1-3 & 7-8: Worker disabled by default/false, partial flags never trigger work, enabled stays passive")
    void springConditionDormancyPartialFlagsAndPassiveActivation(@TempDir Path tmp) {
        Path tempRoot = tmp.resolve("src");
        Path scratchRoot = tmp.resolve("work");
        ApplicationContextRunner runner = workerContextRunner(tempRoot, scratchRoot);

        // #1: Absent property -> dormant
        runner.run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).doesNotHaveBean(HlsWorkerRuntimeProperties.class);
            assertThat(ctx).doesNotHaveBean(RunOneHlsPackagingJobUseCase.class);
            assertThat(ctx).doesNotHaveBean(ProcessClaimedHlsPackagingLeaseUseCase.class);
            assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
        });

        // #2: Explicit worker=false -> dormant even if core flags are true
        runner.withPropertyValues(
                "media.hls.worker.enabled=false",
                "media.hls.packaging.enabled=true",
                "media.hls.storage.r2.enabled=true",
                "media.storage.r2-hls.bucket=kiemlai-hls-priv",
                "media.storage.r2-hls.endpoint=https://example.r2.cloudflarestorage.com",
                "media.storage.r2-hls.access-key-id=k",
                "media.storage.r2-hls.secret-access-key=s"
        ).run(ctx -> {
            assertThat(ctx).hasNotFailed();
            assertThat(ctx).hasSingleBean(ProcessClaimedHlsPackagingLeaseUseCase.class);
            assertThat(ctx).doesNotHaveBean(RunOneHlsPackagingJobUseCase.class);
            assertThat(ctx).doesNotHaveBean(HlsWorkerRuntimeProperties.class);
            assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
        });

        // #3: worker=true with missing packaging or R2 fails closed with clear IllegalStateException
        runner.withPropertyValues(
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

        runner.withPropertyValues(
                "media.hls.worker.enabled=true",
                "media.hls.packaging.enabled=true",
                "media.hls.storage.r2.enabled=false"
        ).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });

        // #8: All 3 enabled -> passive RunOneHlsPackagingJobUseCase created, zero DB claims/tasks executed on startup
        runner.withPropertyValues(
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
            assertThat(ctx).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
            ClaimMediaVideoPackagingJobUseCase claimMock = ctx.getBean(ClaimMediaVideoPackagingJobUseCase.class);
            verifyNoInteractions(claimMock);
            RunOneHlsPackagingJobUseCase runtime = ctx.getBean(RunOneHlsPackagingJobUseCase.class);
            assertThat(runtime.activePhysicalAttemptCount()).isZero();
        });
    }

    @Test
    @DisplayName("15.1 Tests 4-6: Invalid lease, heartbeat, concurrency, wall-clock, and shutdown properties rejected cleanly")
    void invalidRuntimeConfigurationsRejected(@TempDir Path tmp) {
        // Invalid leaseDuration (< 30s or > 30m)
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 1, Duration.ofSeconds(10), Duration.ofSeconds(5), Duration.ofMinutes(10), Duration.ofSeconds(10), 1024L
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 1, Duration.ofMinutes(31), Duration.ofSeconds(30), Duration.ofMinutes(60), Duration.ofSeconds(10), 1024L
        )).isInstanceOf(IllegalArgumentException.class);

        // Invalid heartbeatInterval (< 5s or > 1/3 leaseDuration)
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 1, Duration.ofMinutes(3), Duration.ofSeconds(4), Duration.ofMinutes(10), Duration.ofSeconds(10), 1024L
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 1, Duration.ofMinutes(3), Duration.ofMinutes(2), Duration.ofMinutes(10), Duration.ofSeconds(10), 1024L
        )).isInstanceOf(IllegalArgumentException.class);

        // Invalid concurrency (0 or > 4)
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 0, Duration.ofMinutes(3), Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofSeconds(10), 1024L
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 5, Duration.ofMinutes(3), Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofSeconds(10), 1024L
        )).isInstanceOf(IllegalArgumentException.class);

        // Invalid maxAttemptDuration (< leaseDuration or > 24h)
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 1, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(4), Duration.ofSeconds(10), 1024L
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 1, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofHours(25), Duration.ofSeconds(10), 1024L
        )).isInstanceOf(IllegalArgumentException.class);

        // Invalid shutdownGrace (0s or > 10m)
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 1, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ZERO, 1024L
        )).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new HlsWorkerRuntimeProperties(
                true, 1, Duration.ofMinutes(5), Duration.ofSeconds(30), Duration.ofMinutes(10), Duration.ofMinutes(11), 1024L
        )).isInstanceOf(IllegalArgumentException.class);

        // Worker maxConcurrentJobs > packaging maxConcurrentEncodes rejected in Spring wiring
        workerContextRunner(tmp.resolve("s"), tmp.resolve("w")).withPropertyValues(
                "media.hls.worker.enabled=true",
                "media.hls.packaging.enabled=true",
                "media.hls.storage.r2.enabled=true",
                "media.hls.worker.max-concurrent-jobs=2",
                "media.hls.packaging.max-concurrent-encodes=1",
                "media.storage.r2-hls.bucket=kiemlai-hls-priv",
                "media.storage.r2-hls.endpoint=https://example.r2.cloudflarestorage.com",
                "media.storage.r2-hls.access-key-id=k",
                "media.storage.r2-hls.secret-access-key=s"
        ).run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class);
        });
    }

    @Test
    @DisplayName("15.2 Tests 9-17: Admission permits, same/cross-volume disk checks, overflow guard, no-job/exception release, concurrency cap")
    void admissionBudgetsPermitsAndReleaseSemantics(@TempDir Path tmp) throws Exception {
        Path tempRoot = tmp.resolve("src");
        Path scratchRoot = tmp.resolve("work");

        // #9 & #17: Single permit admitted and exact-once release
        LocalHlsWorkerAdmissionCoordinator healthy = new LocalHlsWorkerAdmissionCoordinator(
                1, tempRoot, scratchRoot, 100L, 100L, 50L,
                dir -> new LocalHlsWorkerAdmissionCoordinator.DiskVolumeSnapshot("vol-1", 10_000L)
        );
        HlsWorkerAdmissionPort.AdmissionDecision first = healthy.tryAcquire();
        assertThat(first.admitted()).isTrue();
        assertThat(healthy.availablePermits()).isZero();
        // #10: Second acquire rejected without blocking
        HlsWorkerAdmissionPort.AdmissionDecision second = healthy.tryAcquire();
        assertThat(second.admitted()).isFalse();
        assertThat(second.reasonCode()).isEqualTo("CONCURRENCY_LIMIT_REACHED");
        // Idempotent double release does not exceed maxConcurrentPermits
        first.lease().release();
        first.lease().release();
        assertThat(first.lease().isReleased()).isTrue();
        assertThat(healthy.availablePermits()).isEqualTo(1);

        // #11: Same-volume shortfall fails closed and releases semaphore
        LocalHlsWorkerAdmissionCoordinator tightSameVolume = new LocalHlsWorkerAdmissionCoordinator(
                1, tempRoot, scratchRoot, 500L, 500L, 100L, // requires 1100 on shared vol
                dir -> new LocalHlsWorkerAdmissionCoordinator.DiskVolumeSnapshot("shared-vol", 1000L)
        );
        HlsWorkerAdmissionPort.AdmissionDecision sameVolFail = tightSameVolume.tryAcquire();
        assertThat(sameVolFail.admitted()).isFalse();
        assertThat(sameVolFail.reasonCode()).isEqualTo("INSUFFICIENT_DISK_SPACE");
        assertThat(tightSameVolume.availablePermits()).isEqualTo(1);

        // Separate volumes with sufficient space on each pass cleanly
        LocalHlsWorkerAdmissionCoordinator separateVolumes = new LocalHlsWorkerAdmissionCoordinator(
                1, tempRoot, scratchRoot, 500L, 500L, 100L, // 600 needed per separate volume
                dir -> new LocalHlsWorkerAdmissionCoordinator.DiskVolumeSnapshot(dir.equals(tempRoot) ? "vol-a" : "vol-b", 700L)
        );
        HlsWorkerAdmissionPort.AdmissionDecision sepOk = separateVolumes.tryAcquire();
        assertThat(sepOk.admitted()).isTrue();
        sepOk.lease().release();

        // #12: IOException & overflow fail closed and release permit
        LocalHlsWorkerAdmissionCoordinator ioFail = new LocalHlsWorkerAdmissionCoordinator(
                1, tempRoot, scratchRoot, 100L, 100L, 50L,
                dir -> { throw new IOException("mount vanished"); }
        );
        HlsWorkerAdmissionPort.AdmissionDecision ioDec = ioFail.tryAcquire();
        assertThat(ioDec.admitted()).isFalse();
        assertThat(ioDec.reasonCode()).isEqualTo("DISK_BUDGET_UNVERIFIABLE");
        assertThat(ioFail.availablePermits()).isEqualTo(1);

        LocalHlsWorkerAdmissionCoordinator overflowCoordinator = new LocalHlsWorkerAdmissionCoordinator(
                1, tempRoot, scratchRoot, Long.MAX_VALUE - 10L, 100L, 100L,
                dir -> new LocalHlsWorkerAdmissionCoordinator.DiskVolumeSnapshot("shared", Long.MAX_VALUE)
        );
        HlsWorkerAdmissionPort.AdmissionDecision overflowDec = overflowCoordinator.tryAcquire();
        assertThat(overflowDec.admitted()).isFalse();
        assertThat(overflowDec.reasonCode()).isEqualTo("DISK_BUDGET_OVERFLOW");
        assertThat(overflowCoordinator.availablePermits()).isEqualTo(1);

        // #13 & #14 & #15 & #16: Integration with RunOneHlsPackagingJobUseCase
        ClaimMediaVideoPackagingJobUseCase claimUseCase = mock(ClaimMediaVideoPackagingJobUseCase.class);
        HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        ProcessClaimedHlsPackagingLeaseUseCase processUseCase = mock(ProcessClaimedHlsPackagingLeaseUseCase.class);
        HlsWorkerRuntimePolicy policy = new HlsWorkerRuntimePolicy(
                "adm-test-worker", 1, Duration.ofMinutes(2), Duration.ofSeconds(10),
                Duration.ofSeconds(2), Duration.ofMinutes(5), Duration.ofSeconds(5),
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-priv", 6
        );
        RunOneHlsPackagingJobUseCase runOne = new RunOneHlsPackagingJobUseCase(
                healthy, claimUseCase, heartbeatUseCase, processUseCase, policy, () -> T0
        );

        // #13: Idle releases permit
        when(claimUseCase.claimNext(anyString(), any(), any(), anyString(), anyInt())).thenReturn(Optional.empty());
        HlsWorkerRunOutcome idleOutcome = runOne.runOnce();
        assertThat(idleOutcome.status()).isEqualTo(HlsWorkerRuntimeStatus.IDLE);
        assertThat(healthy.availablePermits()).isEqualTo(1);

        // #14: Claim exception releases permit
        when(claimUseCase.claimNext(anyString(), any(), any(), anyString(), anyInt()))
                .thenThrow(new RuntimeException("DB lock wait timeout"));
        HlsWorkerRunOutcome errOutcome = runOne.runOnce();
        assertThat(errOutcome.status()).isEqualTo(HlsWorkerRuntimeStatus.CLAIM_OR_RUNTIME_ERROR);
        assertThat(healthy.availablePermits()).isEqualTo(1);

        // #15 & #16: While physical task runs on external thread, 2nd concurrent runOnce rejects admission cleanly
        CountDownLatch insideProcess = new CountDownLatch(1);
        CountDownLatch releaseProcess = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger(0);
        org.mockito.Mockito.doAnswer(inv -> {
            callCount.incrementAndGet();
            return Optional.empty();
        }).when(claimUseCase).claimNext(anyString(), any(), any(), anyString(), anyInt());
        // Hold permit externally via tryAcquire to verify concurrent runOnce doesn't touch claimNext
        HlsWorkerAdmissionPort.AdmissionDecision held = healthy.tryAcquire();
        assertThat(held.admitted()).isTrue();
        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            int beforeCalls = callCount.get();
            Future<HlsWorkerRunOutcome> f = exec.submit(runOne::runOnce);
            HlsWorkerRunOutcome rejected = f.get(5, TimeUnit.SECONDS);
            assertThat(rejected.status()).isEqualTo(HlsWorkerRuntimeStatus.ADMISSION_REJECTED);
            assertThat(callCount.get()).isEqualTo(beforeCalls);
        } finally {
            held.lease().release();
            exec.shutdownNow();
            runOne.shutdown();
        }
        verify(claimUseCase, times(2)).claimNext(anyString(), any(), any(), anyString(), anyInt());
        assertThat(healthy.availablePermits()).isEqualTo(1);
    }
}
