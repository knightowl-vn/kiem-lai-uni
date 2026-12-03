package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPhysicalUploadLifecycleObserver;
import com.universe.media.domain.StorageProviderId;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("MS-08 HLS-2B3C1: Dedicated Scheduler Backoff, Sequential Execution & Safe Shutdown Tests")
class HlsPackagingWorkerSchedulerTest {

    private static final Instant T0 = Instant.parse("2026-12-03T12:00:00Z");
    private static final StorageProviderId R2_HLS = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;

    private static HlsWorkerRuntimePolicy testRuntimePolicy(String workerId, Duration shutdownGrace) {
        return new HlsWorkerRuntimePolicy(
                workerId,
                1,
                Duration.ofSeconds(30),
                Duration.ofMillis(30),
                Duration.ofMillis(15),
                Duration.ofMinutes(10),
                shutdownGrace,
                R2_HLS,
                "kiemlai-hls-priv",
                6
        );
    }

    private static HlsWorkerRunOutcome outcomeOf(
            HlsWorkerRuntimeStatus status,
            boolean safelyDrained
    ) {
        return new HlsWorkerRunOutcome(
                status,
                "worker-sched-test",
                UUID.randomUUID(),
                UUID.randomUUID(),
                UUID.randomUUID(),
                1L,
                1,
                "TEST",
                0,
                0,
                "diag-" + status.name(),
                Duration.ofMillis(10),
                safelyDrained,
                null,
                null
        );
    }

    @Test
    @DisplayName("C1 Tests 8-17: Exponential idle backoff, bounded jitter, outcome-to-delay mapping, and fail-closed halts")
    void outcomeMappingExponentialIdleBackoffBoundedJitterAndFailClosed() {
        AtomicReference<Double> jitterSample = new AtomicReference<>(0.5d);
        RunOneHlsPackagingJobUseCase mockUseCase = mock(RunOneHlsPackagingJobUseCase.class);
        when(mockUseCase.workerId()).thenReturn("worker-map-01");

        HlsWorkerSchedulingPolicy policy = new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(10),
                Duration.ofSeconds(60),
                Duration.ofMillis(500),
                Duration.ofSeconds(30),
                0.20d
        );
        HlsPackagingWorkerScheduler scheduler = new HlsPackagingWorkerScheduler(
                mockUseCase, policy, jitterSample::get, System::nanoTime, Duration.ZERO
        );

        // Constructing scheduler performs zero work
        verifyNoInteractions(mockUseCase);
        assertThat(scheduler.isRunning()).isFalse();
        assertThat(scheduler.completedTickCount()).isZero();

        // #8 & #9: Exponential IDLE backoff doubling from base (10 -> 20 -> 40 -> 60 -> 60) when jitter=0.5 (zero offset)
        HlsPackagingWorkerScheduler.TickDecision d1 = scheduler.evaluateOutcome(HlsWorkerRunOutcome.idle("worker-map-01", Duration.ofMillis(1)));
        HlsPackagingWorkerScheduler.TickDecision d2 = scheduler.evaluateOutcome(HlsWorkerRunOutcome.idle("worker-map-01", Duration.ofMillis(1)));
        HlsPackagingWorkerScheduler.TickDecision d3 = scheduler.evaluateOutcome(HlsWorkerRunOutcome.idle("worker-map-01", Duration.ofMillis(1)));
        HlsPackagingWorkerScheduler.TickDecision d4 = scheduler.evaluateOutcome(HlsWorkerRunOutcome.idle("worker-map-01", Duration.ofMillis(1)));
        HlsPackagingWorkerScheduler.TickDecision d5 = scheduler.evaluateOutcome(HlsWorkerRunOutcome.idle("worker-map-01", Duration.ofMillis(1)));
        assertThat(d1.nextDelay()).isEqualTo(Duration.ofSeconds(10));
        assertThat(d2.nextDelay()).isEqualTo(Duration.ofSeconds(20));
        assertThat(d3.nextDelay()).isEqualTo(Duration.ofSeconds(40));
        assertThat(d4.nextDelay()).isEqualTo(Duration.ofSeconds(60));
        assertThat(d5.nextDelay()).isEqualTo(Duration.ofSeconds(60));
        assertThat(scheduler.consecutiveIdleCount()).isEqualTo(5);

        // #10: Bounded jitter stays cleanly within [max(base, exp*(1-f)), min(max, exp*(1+f))] across extreme samples
        for (double sample : new double[]{0.0d, 0.25d, 0.5d, 0.75d, 1.0d, Double.NaN, -5.0d, 5.0d}) {
            Duration idleMin = policy.computeIdleDelay(1, sample);
            Duration idleMid = policy.computeIdleDelay(2, sample); // exp = 20s -> [16s, 24s]
            Duration idleMax = policy.computeIdleDelay(100, sample); // overflow-safe cap = 60s -> [48s, 60s]
            assertThat(idleMin).isBetween(Duration.ofSeconds(10), Duration.ofSeconds(12));
            assertThat(idleMid).isBetween(Duration.ofSeconds(16), Duration.ofSeconds(24));
            assertThat(idleMax).isBetween(Duration.ofSeconds(48), Duration.ofSeconds(60));
        }

        // #11 & #12: SUCCESS resets idle backoff and uses positive bounded work follow-up delay
        HlsPackagingWorkerScheduler.TickDecision successDecision =
                scheduler.evaluateOutcome(outcomeOf(HlsWorkerRuntimeStatus.SUCCESS, true));
        assertThat(successDecision.continueScheduling()).isTrue();
        assertThat(successDecision.directiveKind()).isEqualTo(HlsPackagingWorkerScheduler.ScheduleDirectiveKind.WORK_FOLLOW_UP);
        assertThat(successDecision.nextDelay()).isEqualTo(Duration.ofMillis(500));
        assertThat(scheduler.consecutiveIdleCount()).isZero();

        // Next IDLE after SUCCESS starts cleanly at base interval again
        HlsPackagingWorkerScheduler.TickDecision postSuccessIdle =
                scheduler.evaluateOutcome(HlsWorkerRunOutcome.idle("worker-map-01", Duration.ofMillis(1)));
        assertThat(postSuccessIdle.nextDelay()).isEqualTo(Duration.ofSeconds(10));

        // #13: ADMISSION_REJECTED uses bounded non-busy delay (>= 5s), never spins
        HlsPackagingWorkerScheduler.TickDecision admDecision =
                scheduler.evaluateOutcome(outcomeOf(HlsWorkerRuntimeStatus.ADMISSION_REJECTED, true));
        assertThat(admDecision.continueScheduling()).isTrue();
        assertThat(admDecision.directiveKind()).isEqualTo(HlsPackagingWorkerScheduler.ScheduleDirectiveKind.ADMISSION_BACKOFF);
        assertThat(admDecision.nextDelay()).isEqualTo(Duration.ofSeconds(10));

        // #14: Ordinary failure / blocked outcomes apply error backoff
        for (HlsWorkerRuntimeStatus errStatus : new HlsWorkerRuntimeStatus[]{
                HlsWorkerRuntimeStatus.TRANSIENT_FAILURE,
                HlsWorkerRuntimeStatus.PERMANENT_FAILURE,
                HlsWorkerRuntimeStatus.OPERATIONAL_BLOCKED,
                HlsWorkerRuntimeStatus.CLAIM_OR_RUNTIME_ERROR,
                HlsWorkerRuntimeStatus.ATTEMPT_TIMED_OUT
        }) {
            HlsPackagingWorkerScheduler.TickDecision errDec =
                    scheduler.evaluateOutcome(outcomeOf(errStatus, true));
            assertThat(errDec.continueScheduling()).isTrue();
            assertThat(errDec.directiveKind()).isEqualTo(HlsPackagingWorkerScheduler.ScheduleDirectiveKind.ERROR_BACKOFF);
            assertThat(errDec.nextDelay()).isEqualTo(Duration.ofSeconds(30));
        }

        // #15: STALE_OR_CANCELLED with safelyDrained=true uses bounded retry delay
        HlsPackagingWorkerScheduler.TickDecision staleDec =
                scheduler.evaluateOutcome(outcomeOf(HlsWorkerRuntimeStatus.STALE_OR_CANCELLED, true));
        assertThat(staleDec.continueScheduling()).isTrue();
        assertThat(staleDec.directiveKind()).isEqualTo(HlsPackagingWorkerScheduler.ScheduleDirectiveKind.STALE_RETRY);
        assertThat(staleDec.nextDelay()).isEqualTo(Duration.ofSeconds(10));

        // #16: NOT_SAFELY_DRAINED or any outcome with safelyDrained=false fails closed
        HlsPackagingWorkerScheduler.TickDecision unsafeDec =
                scheduler.evaluateOutcome(outcomeOf(HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED, false));
        assertThat(unsafeDec.continueScheduling()).isFalse();
        assertThat(unsafeDec.directiveKind()).isEqualTo(HlsPackagingWorkerScheduler.ScheduleDirectiveKind.HALT_UNSAFE_DRAIN);
        assertThat(scheduler.evaluateOutcome(outcomeOf(HlsWorkerRuntimeStatus.SUCCESS, false)).continueScheduling())
                .isFalse();

        // #17: Null/unknown outcome fails closed
        HlsPackagingWorkerScheduler.TickDecision nullDec = scheduler.evaluateOutcome(null);
        assertThat(nullDec.continueScheduling()).isFalse();
        assertThat(nullDec.directiveKind()).isEqualTo(HlsPackagingWorkerScheduler.ScheduleDirectiveKind.HALT_UNKNOWN_OUTCOME);
    }

    @Test
    @DisplayName("C1 Tests 16-20: Sequential non-overlapping execution, constant call-stack depth, zero queue growth, live halt on unsafe drain")
    void sequentialExecutionNoRecursionNoOverlapAndHaltsOnUnsafeDrain() throws Exception {
        AtomicInteger concurrentActive = new AtomicInteger(0);
        AtomicInteger maxConcurrentObserved = new AtomicInteger(0);
        List<Integer> stackDepths = Collections.synchronizedList(new ArrayList<>());

        // Short policy delays via direct policy + capture scheduled queue size on custom executor
        List<Integer> queuedTaskCounts = Collections.synchronizedList(new ArrayList<>());
        HlsWorkerSchedulingPolicy fastTestPolicy = new HlsWorkerSchedulingPolicy(
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                Duration.ofMillis(10),
                Duration.ofMillis(15),
                0.0d
        );
        AtomicInteger successCount = new AtomicInteger(0);
        CountDownLatch tenSuccessDone = new CountDownLatch(1);
        RunOneHlsPackagingJobUseCase successUseCase = mock(RunOneHlsPackagingJobUseCase.class);
        when(successUseCase.workerId()).thenReturn("worker-stack-01");
        when(successUseCase.isShutdownRequested()).thenReturn(false);
        when(successUseCase.shutdown()).thenReturn(new HlsWorkerShutdownResult(true, 0, Duration.ZERO));
        when(successUseCase.runOnce()).thenAnswer(inv -> {
            int cur = concurrentActive.incrementAndGet();
            maxConcurrentObserved.accumulateAndGet(cur, Math::max);
            try {
                stackDepths.add(Thread.currentThread().getStackTrace().length);
                if (successCount.incrementAndGet() >= 10) {
                    tenSuccessDone.countDown();
                    return outcomeOf(HlsWorkerRuntimeStatus.NOT_SAFELY_DRAINED, false);
                }
                return outcomeOf(HlsWorkerRuntimeStatus.SUCCESS, true);
            } finally {
                concurrentActive.decrementAndGet();
            }
        });

        HlsPackagingWorkerScheduler scheduler = new HlsPackagingWorkerScheduler(
                successUseCase,
                fastTestPolicy,
                () -> 0.5d,
                System::nanoTime,
                Duration.ZERO,
                tf -> {
                    ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1, tf) {
                        @Override
                        protected void afterExecute(Runnable r, Throwable t) {
                            queuedTaskCounts.add(getQueue().size());
                            super.afterExecute(r, t);
                        }
                    };
                    exec.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
                    exec.setRemoveOnCancelPolicy(true);
                    return exec;
                }
        );

        try {
            scheduler.start();
            assertThat(tenSuccessDone.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (scheduler.isRunning() && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }

            // #18: Zero overlapping ticks
            assertThat(maxConcurrentObserved.get()).isEqualTo(1);
            // #19: Zero recursive stack growth across 10 ticks
            assertThat(stackDepths).hasSize(10);
            assertThat(Collections.max(stackDepths) - Collections.min(stackDepths)).isZero();
            // #20: Never more than 1 queued delayed tick
            assertThat(queuedTaskCounts).allSatisfy(q -> assertThat(q).isLessThanOrEqualTo(1));
            // #16: NOT_SAFELY_DRAINED halted scheduler cleanly and refuses restart
            assertThat(scheduler.isRunning()).isFalse();
            assertThat(scheduler.isHaltedUnhealthy()).isTrue();
            assertThat(scheduler.completedTickCount()).isEqualTo(10L);
            Thread.sleep(80L);
            assertThat(successCount.get()).isEqualTo(10);
            scheduler.start(); // Refuses restart once halted unhealthy
            assertThat(scheduler.isRunning()).isFalse();
        } finally {
            scheduler.stop();
        }
    }

    @Test
    @DisplayName("C1 Tests 21-30: Safe stop across idle, pre-first-tick, blocked B1/HB/R2, race, repeated stop, zero premature permit release")
    void stopSemanticsAcrossIdleBlockedRaceAndDetachedOwnership(@TempDir Path tmp) throws Exception {
        // #21 & #22 & #26: Stop before first tick + stop while idle + repeated stop idempotent
        RunOneHlsPackagingJobUseCase idleMock = mock(RunOneHlsPackagingJobUseCase.class);
        when(idleMock.workerId()).thenReturn("worker-prestart");
        when(idleMock.isShutdownRequested()).thenReturn(false);
        when(idleMock.shutdown()).thenReturn(new HlsWorkerShutdownResult(true, 0, Duration.ZERO));

        HlsPackagingWorkerScheduler preFirstTickScheduler = new HlsPackagingWorkerScheduler(
                idleMock,
                HlsWorkerSchedulingPolicy.defaults(),
                () -> 0.5d,
                System::nanoTime,
                Duration.ofSeconds(30)
        );
        preFirstTickScheduler.start();
        HlsPackagingWorkerScheduler.SchedulerStopResult stopPreFirst = preFirstTickScheduler.stop();
        assertThat(stopPreFirst.safelyDrained()).isTrue();
        assertThat(stopPreFirst.executorTerminated()).isTrue();
        assertThat(preFirstTickScheduler.completedTickCount()).isZero();
        assertThat(preFirstTickScheduler.stop().safelyDrained()).isTrue(); // idempotent #26
        verify(idleMock, never()).runOnce(); // no claim attempted after shutdown
        verify(idleMock, org.mockito.Mockito.atLeastOnce()).shutdown();

        // #21: Stop while sleeping idle after 1st IDLE tick
        CountDownLatch idleTickDone = new CountDownLatch(1);
        RunOneHlsPackagingJobUseCase oneIdleMock = mock(RunOneHlsPackagingJobUseCase.class);
        when(oneIdleMock.workerId()).thenReturn("worker-idle-stop");
        when(oneIdleMock.isShutdownRequested()).thenReturn(false);
        when(oneIdleMock.shutdown()).thenReturn(new HlsWorkerShutdownResult(true, 0, Duration.ZERO));
        when(oneIdleMock.runOnce()).thenAnswer(inv -> {
            idleTickDone.countDown();
            return HlsWorkerRunOutcome.idle("worker-idle-stop", Duration.ofMillis(2));
        });
        HlsPackagingWorkerScheduler idleStopSched = new HlsPackagingWorkerScheduler(
                oneIdleMock, HlsWorkerSchedulingPolicy.defaults(), () -> 0.5d, System::nanoTime, Duration.ZERO
        );
        idleStopSched.start();
        assertThat(idleTickDone.await(5, TimeUnit.SECONDS)).isTrue();
        HlsPackagingWorkerScheduler.SchedulerStopResult idleStopRes = idleStopSched.stop();
        assertThat(idleStopRes.safelyDrained()).isTrue();
        assertThat(idleStopSched.isRunning()).isFalse();

        // #23, #28, #29, #30: Stop during blocked uninterruptible B1 processing -> NOT_SAFELY_DRAINED, holds permit at 0 until B1 exits!
        verifyBlockedB2StopPreservesPermitUntilPhysicalExit(tmp, false, false);

        // #24: Stop during blocked uninterruptible heartbeat -> NOT_SAFELY_DRAINED, holds permit at 0 until heartbeat exits!
        verifyBlockedB2StopPreservesPermitUntilPhysicalExit(tmp, true, false);

        // #25: Stop during detached R2 upload handle -> NOT_SAFELY_DRAINED, holds permit at 0 until handle closes!
        verifyBlockedB2StopPreservesPermitUntilPhysicalExit(tmp, false, true);

        // #27: Stop racing head-to-head with start()/tick submission across 15 barrier iterations
        for (int i = 0; i < 15; i++) {
            RunOneHlsPackagingJobUseCase raceUseCase = mock(RunOneHlsPackagingJobUseCase.class);
            when(raceUseCase.workerId()).thenReturn("worker-race-" + i);
            when(raceUseCase.isShutdownRequested()).thenReturn(false);
            when(raceUseCase.shutdown()).thenReturn(new HlsWorkerShutdownResult(true, 0, Duration.ZERO));
            when(raceUseCase.runOnce()).thenReturn(HlsWorkerRunOutcome.idle("worker-race-" + i, Duration.ZERO));

            HlsPackagingWorkerScheduler raceSched = new HlsPackagingWorkerScheduler(
                    raceUseCase, HlsWorkerSchedulingPolicy.defaults(), () -> 0.5d, System::nanoTime, Duration.ZERO
            );
            CyclicBarrier barrier = new CyclicBarrier(2);
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
                Future<HlsPackagingWorkerScheduler.SchedulerStopResult> stopFut = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return raceSched.stop();
                });
                barrier.await(5, TimeUnit.SECONDS);
                raceSched.start();
                HlsPackagingWorkerScheduler.SchedulerStopResult res = stopFut.get(5, TimeUnit.SECONDS);
                assertThat(res.executorTerminated()).isTrue();
                assertThat(raceSched.isRunning()).isFalse();
                assertThat(raceSched.isStopRequested()).isTrue();
            } finally {
                pool.shutdownNow();
                raceSched.stop();
            }
        }
    }

    private void verifyBlockedB2StopPreservesPermitUntilPhysicalExit(
            Path tmp,
            boolean blockHeartbeatInsteadOfB1,
            boolean acquireDetachedR2Handle
    ) throws Exception {
        ClockPort clockPort = Instant::now;
        ClaimedVideoPackagingLease lease = new ClaimedVideoPackagingLease(
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 1,
                UUID.randomUUID(), UUID.randomUUID(), 1L, 1,
                R2_HLS, "kiemlai-hls-priv",
                com.universe.media.domain.StorageKey.of("objects/hls/11111111-2222-3333-4444-555555555555/v1/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee/"),
                com.universe.media.domain.StorageKey.of("objects/hls/11111111-2222-3333-4444-555555555555/v1/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee/master.m3u8"),
                clockPort.now().plusSeconds(30), 6
        );

        Semaphore sem = new Semaphore(1, true);
        AtomicInteger releaseCount = new AtomicInteger(0);
        HlsWorkerAdmissionPort admission = new HlsWorkerAdmissionPort() {
            @Override public AdmissionDecision tryAcquire() {
                if (!sem.tryAcquire()) {
                    return AdmissionDecision.rejected("CONCURRENCY_LIMIT_REACHED", "busy");
                }
                AtomicBoolean released = new AtomicBoolean(false);
                return AdmissionDecision.admitted(new AdmissionLease() {
                    @Override public void release() {
                        if (released.compareAndSet(false, true)) {
                            releaseCount.incrementAndGet();
                            sem.release();
                        }
                    }
                    @Override public boolean isReleased() { return released.get(); }
                });
            }
            @Override public int availablePermits() { return sem.availablePermits(); }
            @Override public int maxConcurrentPermits() { return 1; }
        };

        AtomicInteger claimCalls = new AtomicInteger(0);
        ClaimMediaVideoPackagingJobUseCase claimUseCase = mock(ClaimMediaVideoPackagingJobUseCase.class);
        when(claimUseCase.claimNext(any(), any(), any(), any(), anyInt())).thenAnswer(inv -> {
            claimCalls.incrementAndGet();
            return Optional.of(lease);
        });

        CountDownLatch activeReachedLatch = new CountDownLatch(1);
        CountDownLatch releaseBlockedWorkLatch = new CountDownLatch(1);
        AtomicReference<HlsPhysicalUploadLifecycleObserver.PhysicalUploadHandle> r2HandleRef = new AtomicReference<>();

        HeartbeatMediaVideoPackagingJobUseCase hbUseCase = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(hbUseCase.execute(any(), any(), anyLong(), any())).thenAnswer(inv -> {
            if (blockHeartbeatInsteadOfB1) {
                activeReachedLatch.countDown();
                while (releaseBlockedWorkLatch.getCount() > 0L) {
                    try {
                        releaseBlockedWorkLatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
            return true;
        });

        ProcessClaimedHlsPackagingLeaseUseCase coreUseCase = mock(ProcessClaimedHlsPackagingLeaseUseCase.class);
        when(coreUseCase.process(any(), any(), any())).thenAnswer(inv -> {
            HlsPackagingLeaseGuard guard = inv.getArgument(2);
            if (acquireDetachedR2Handle) {
                r2HandleRef.set(guard.uploadLifecycleObserver().onUploadStarted());
                activeReachedLatch.countDown();
                return HlsPackagingAttemptOutcome.staleOrCancelled(lease, "DETACHED_R2", "R2 worker detached", null);
            }
            if (blockHeartbeatInsteadOfB1) {
                activeReachedLatch.await(5, TimeUnit.SECONDS);
            } else {
                activeReachedLatch.countDown();
                while (releaseBlockedWorkLatch.getCount() > 0L) {
                    try {
                        releaseBlockedWorkLatch.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
            }
            return HlsPackagingAttemptOutcome.staleOrCancelled(lease, "CANCELLED", "Cancelled cleanly", null);
        });

        RunOneHlsPackagingJobUseCase workerRuntime = new RunOneHlsPackagingJobUseCase(
                admission,
                claimUseCase,
                hbUseCase,
                coreUseCase,
                testRuntimePolicy("worker-stop-" + blockHeartbeatInsteadOfB1 + "-" + acquireDetachedR2Handle, Duration.ofMillis(60)),
                clockPort
        );

        HlsPackagingWorkerScheduler scheduler = new HlsPackagingWorkerScheduler(
                workerRuntime, HlsWorkerSchedulingPolicy.defaults(), () -> 0.5d, System::nanoTime, Duration.ZERO
        );
        try {
            scheduler.start();
            assertThat(activeReachedLatch.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(admission.availablePermits()).isZero();

            if (acquireDetachedR2Handle) {
                // Allow NOT_SAFELY_DRAINED to halt scheduler automatically before explicit stop()
                long haltDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (scheduler.isRunning() && System.nanoTime() < haltDeadline) {
                    Thread.sleep(10L);
                }
                assertThat(scheduler.isHaltedUnhealthy()).isTrue();
            }

            HlsPackagingWorkerScheduler.SchedulerStopResult stopResult = scheduler.stop(Duration.ofMillis(120));
            assertThat(stopResult.safelyDrained()).isFalse();
            assertThat(stopResult.workerShutdown().safelyDrained()).isFalse();
            // Permit MUST STILL be held (0 free, 0 releases) until blocked B1/HB/R2 physically completes!
            assertThat(admission.availablePermits()).isZero();
            assertThat(releaseCount.get()).isZero();
            // No second claim issued once stopped
            assertThat(claimCalls.get()).isEqualTo(1);
            assertThat(workerRuntime.runOnce().status()).isEqualTo(HlsWorkerRuntimeStatus.SHUTDOWN_REQUESTED);
            assertThat(claimCalls.get()).isEqualTo(1);

            // Release blocked physical resource
            releaseBlockedWorkLatch.countDown();
            if (r2HandleRef.get() != null) {
                r2HandleRef.get().close();
            }

            long permitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (admission.availablePermits() == 0 && System.nanoTime() < permitDeadline) {
                Thread.sleep(10L);
            }
            assertThat(admission.availablePermits()).isEqualTo(1);
            assertThat(releaseCount.get()).isEqualTo(1);
            assertThat(scheduler.stop().workerShutdown().safelyDrained()).isTrue();
            assertThat(releaseCount.get()).isEqualTo(1);
        } finally {
            releaseBlockedWorkLatch.countDown();
            if (r2HandleRef.get() != null) {
                r2HandleRef.get().close();
            }
            scheduler.stop();
        }
    }
}
