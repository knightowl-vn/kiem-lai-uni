package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("MS-08 HLS-2B3B2: Heartbeat Supervisor & Supervised Lease Guard Tests")
class HlsPackagingHeartbeatSupervisorTest {

    private static final Instant T0 = Instant.parse("2026-11-22T12:00:00Z");
    private static final StorageProviderId R2_HLS = HlsPackageKeyValidator.REQUIRED_PROVIDER_ID;

    private static ClaimedVideoPackagingLease sampleLease(long generation, Instant expiresAt) {
        UUID assetId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildCanonicalPrefix(assetId, 1, pkgUuid);
        return new ClaimedVideoPackagingLease(
                UUID.randomUUID(),
                assetId,
                UUID.randomUUID(),
                1,
                UUID.randomUUID(),
                pkgUuid,
                generation,
                1,
                R2_HLS,
                "kiemlai-hls-priv",
                prefix,
                HlsPackageKeyValidator.buildAndValidateObjectKey(prefix, "master.m3u8"),
                expiresAt,
                6
        );
    }

    private static HlsWorkerRuntimePolicy policy(Duration lease, Duration heartbeat, Duration margin, Duration maxAttempt) {
        return new HlsWorkerRuntimePolicy(
                "hb-worker-1", 1, lease, heartbeat, margin, maxAttempt, Duration.ofSeconds(2),
                R2_HLS, "kiemlai-hls-priv", 6
        );
    }

    @Test
    @DisplayName("15.3 Tests 18-19 & 21 & 28: Heartbeat extends confirmed liveness for exact job/worker/gen and blocks stale gen or invalid interval")
    void successfulHeartbeatExtendsLocalExpiryAndBlocksStaleGeneration() {
        AtomicReference<Instant> clock = new AtomicReference<>(T0);
        AtomicLong nanoClock = new AtomicLong(1_000L);
        ClaimedVideoPackagingLease lease = sampleLease(2L, T0.plusSeconds(60));
        HlsWorkerRuntimePolicy p = policy(Duration.ofSeconds(60), Duration.ofSeconds(10), Duration.ofSeconds(5), Duration.ofMinutes(10));

        HeartbeatMediaVideoPackagingJobUseCase hbMock = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(hbMock.execute(lease.jobId(), "hb-worker-1", 2L, Duration.ofSeconds(60))).thenReturn(true);

        SupervisedHlsPackagingLeaseGuard guard = new SupervisedHlsPackagingLeaseGuard(
                lease.jobId(), "hb-worker-1", 2L, lease.leaseExpiresAt(), p.leaseSafetyMargin(), clock::get
        );
        HlsPackagingHeartbeatSupervisor supervisor = new HlsPackagingHeartbeatSupervisor(
                lease, "hb-worker-1", guard, hbMock, p, clock::get, nanoClock::get
        );

        clock.set(T0.plusSeconds(10));
        supervisor.beatOnce();

        assertThat(supervisor.heartbeatSuccessCount()).isEqualTo(1);
        assertThat(guard.confirmedLeaseExpiresAt()).isEqualTo(T0.plusSeconds(70));
        assertThat(guard.isLeaseConsideredLive()).isTrue();

        // Advance past initial T0+60s expiry — renewed lease T0+70s remains live until safety margin T0+65s!
        clock.set(T0.plusSeconds(62));
        assertThat(guard.isLeaseConsideredLive()).isTrue();

        // Stale generation never modifies guard
        assertThat(guard.recordConfirmedRenewal(1L, T0.plusSeconds(200))).isFalse();
        assertThat(guard.confirmedLeaseExpiresAt()).isEqualTo(T0.plusSeconds(70));

        // Invalid heartbeat >= lease rejected (#28)
        assertThatThrownBy(() -> policy(Duration.ofSeconds(10), Duration.ofSeconds(10), Duration.ofSeconds(1), Duration.ofMinutes(1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("15.3 Test 20: Authoritative heartbeat rejection (false) immediately cancels guard and interrupts worker thread")
    void rejectedHeartbeatImmediatelyCancelsAndInterrupts() throws Exception {
        AtomicReference<Instant> clock = new AtomicReference<>(T0);
        ClaimedVideoPackagingLease lease = sampleLease(1L, T0.plusSeconds(60));
        HlsWorkerRuntimePolicy p = policy(Duration.ofSeconds(60), Duration.ofMillis(20), Duration.ofSeconds(5), Duration.ofMinutes(5));

        HeartbeatMediaVideoPackagingJobUseCase hbMock = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(hbMock.execute(any(), anyString(), anyLong(), any())).thenReturn(false);

        SupervisedHlsPackagingLeaseGuard guard = new SupervisedHlsPackagingLeaseGuard(
                lease.jobId(), "hb-worker-1", 1L, lease.leaseExpiresAt(), p.leaseSafetyMargin(), clock::get
        );
        HlsPackagingHeartbeatSupervisor supervisor = new HlsPackagingHeartbeatSupervisor(
                lease, "hb-worker-1", guard, hbMock, p, clock::get, System::nanoTime
        );

        AtomicBoolean interruptedObserved = new AtomicBoolean(false);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        Thread fakeWorker = new Thread(() -> {
            guard.bindExecutionThread(Thread.currentThread());
            workerStarted.countDown();
            try {
                Thread.sleep(5_000L);
            } catch (InterruptedException ie) {
                interruptedObserved.set(true);
            } finally {
                workerExited.countDown();
            }
        });
        fakeWorker.start();
        assertThat(workerStarted.await(5, TimeUnit.SECONDS)).isTrue();

        supervisor.start();
        assertThat(workerExited.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(interruptedObserved.get()).isTrue();
        assertThat(guard.isCancelled()).isTrue();
        assertThat(guard.cancellationCause())
                .contains(SupervisedHlsPackagingLeaseGuard.CancellationCause.HEARTBEAT_REJECTED);

        supervisor.stop();
        assertThat(supervisor.isSchedulerTerminated()).isTrue();
    }

    @Test
    @DisplayName("15.3 Tests 22-24: Single transient exception stays bounded without extending expiry; repeated failures cancel at safe deadline")
    void transientAndRepeatedHeartbeatExceptionsBehaveConservatively() {
        AtomicReference<Instant> clock = new AtomicReference<>(T0);
        ClaimedVideoPackagingLease lease = sampleLease(1L, T0.plusSeconds(60));
        HlsWorkerRuntimePolicy p = policy(Duration.ofSeconds(60), Duration.ofSeconds(10), Duration.ofSeconds(5), Duration.ofMinutes(5));

        HeartbeatMediaVideoPackagingJobUseCase hbMock = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(hbMock.execute(any(), anyString(), anyLong(), any()))
                .thenThrow(new RuntimeException("transient Hikari timeout"));

        SupervisedHlsPackagingLeaseGuard guard = new SupervisedHlsPackagingLeaseGuard(
                lease.jobId(), "hb-worker-1", 1L, lease.leaseExpiresAt(), p.leaseSafetyMargin(), clock::get
        );
        HlsPackagingHeartbeatSupervisor supervisor = new HlsPackagingHeartbeatSupervisor(
                lease, "hb-worker-1", guard, hbMock, p, clock::get, System::nanoTime
        );

        // #22 & #24: Single failure keeps guard live, NEVER extends expiry
        clock.set(T0.plusSeconds(10));
        supervisor.beatOnce();
        assertThat(supervisor.heartbeatFailureCount()).isEqualTo(1);
        assertThat(guard.confirmedLeaseExpiresAt()).isEqualTo(T0.plusSeconds(60));
        assertThat(guard.isCancelled()).isFalse();
        assertThat(guard.isLeaseConsideredLive()).isTrue();

        // Subsequent recovery updates expiry cleanly
        org.mockito.Mockito.doReturn(true).when(hbMock).execute(any(), anyString(), anyLong(), any());
        clock.set(T0.plusSeconds(20));
        supervisor.beatOnce();
        assertThat(supervisor.heartbeatSuccessCount()).isEqualTo(1);
        assertThat(guard.confirmedLeaseExpiresAt()).isEqualTo(T0.plusSeconds(80));

        // #23: Now simulate repeated failures past safety deadline (80 - 5 = 75s)
        org.mockito.Mockito.doThrow(new RuntimeException("DB unreachable"))
                .when(hbMock).execute(any(), anyString(), anyLong(), any());
        clock.set(T0.plusSeconds(76));
        supervisor.beatOnce();
        assertThat(guard.isCancelled()).isTrue();
        assertThat(guard.cancellationCause())
                .contains(SupervisedHlsPackagingLeaseGuard.CancellationCause.LEASE_DEADLINE_EXCEEDED);
    }

    @Test
    @DisplayName("15.3 Tests 25-27: Non-overlapping fixed-delay heartbeats, stop halts further beats, scheduler terminates cleanly")
    void nonOverlappingBeatsAndCleanStop() throws Exception {
        ClaimedVideoPackagingLease lease = sampleLease(1L, T0.plusSeconds(60));
        HlsWorkerRuntimePolicy p = policy(Duration.ofSeconds(60), Duration.ofMillis(15), Duration.ofSeconds(5), Duration.ofMinutes(5));

        AtomicInteger activeInFlight = new AtomicInteger(0);
        AtomicInteger maxConcurrentObserved = new AtomicInteger(0);
        AtomicInteger totalCalls = new AtomicInteger(0);
        CountDownLatch slowBeatStarted = new CountDownLatch(1);
        CountDownLatch allowBeatFinish = new CountDownLatch(1);

        HeartbeatMediaVideoPackagingJobUseCase hbMock = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(hbMock.execute(any(), anyString(), anyLong(), any())).thenAnswer(inv -> {
            int current = activeInFlight.incrementAndGet();
            maxConcurrentObserved.accumulateAndGet(current, Math::max);
            totalCalls.incrementAndGet();
            slowBeatStarted.countDown();
            allowBeatFinish.await(5, TimeUnit.SECONDS);
            activeInFlight.decrementAndGet();
            return true;
        });

        SupervisedHlsPackagingLeaseGuard guard = new SupervisedHlsPackagingLeaseGuard(
                lease.jobId(), "hb-worker-1", 1L, lease.leaseExpiresAt(), p.leaseSafetyMargin(), () -> T0
        );
        HlsPackagingHeartbeatSupervisor supervisor = new HlsPackagingHeartbeatSupervisor(
                lease, "hb-worker-1", guard, hbMock, p, () -> T0, System::nanoTime
        );

        supervisor.start();
        assertThat(slowBeatStarted.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(60L); // Several heartbeat intervals pass while slow beat holds
        assertThat(maxConcurrentObserved.get()).isEqualTo(1);
        allowBeatFinish.countDown();

        assertThat(supervisor.stop()).isTrue();
        assertThat(supervisor.isSchedulerTerminated()).isTrue();
        int callsAfterStop = totalCalls.get();
        Thread.sleep(50L);
        assertThat(totalCalls.get()).isEqualTo(callsAfterStop);
    }

    @Test
    @DisplayName("CORRECTIVE02 5D: Late cancellation from Attempt A after terminal transition never interrupts reused thread running Attempt B")
    void lateCancellationAfterTerminalTransitionDoesNotInterruptReusedWorkerThread() throws Exception {
        ClaimedVideoPackagingLease leaseA = sampleLease(1L, T0.plusSeconds(60));
        ClaimedVideoPackagingLease leaseB = sampleLease(2L, T0.plusSeconds(60));
        HlsWorkerRuntimePolicy policy = policy(
                Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(2), Duration.ofMinutes(5)
        );

        ExecutorService singleThreadPool = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "reusable-hls-worker-thread");
            t.setDaemon(true);
            return t;
        });
        try {
            // Part 1: Deterministic handoff + delayed stale cancellation
            SupervisedHlsPackagingLeaseGuard guardA = new SupervisedHlsPackagingLeaseGuard(
                    leaseA.jobId(), "hb-worker-1", 1L, leaseA.leaseExpiresAt(), policy.leaseSafetyMargin(), () -> T0
            );
            AtomicReference<Thread> threadSeenByA = new AtomicReference<>();
            singleThreadPool.submit(() -> {
                threadSeenByA.set(Thread.currentThread());
                guardA.bindExecutionThread(Thread.currentThread());
                guardA.markTerminalOutcomeReached();
                Thread.interrupted();
            }).get(5, TimeUnit.SECONDS);

            SupervisedHlsPackagingLeaseGuard guardB = new SupervisedHlsPackagingLeaseGuard(
                    leaseB.jobId(), "hb-worker-1", 2L, leaseB.leaseExpiresAt(), policy.leaseSafetyMargin(), () -> T0
            );
            CountDownLatch bEnteredWait = new CountDownLatch(1);
            CountDownLatch releaseB = new CountDownLatch(1);
            AtomicReference<Thread> threadSeenByB = new AtomicReference<>();
            AtomicBoolean bInterrupted = new AtomicBoolean(false);
            AtomicBoolean bInterruptedBeforeCancellation = new AtomicBoolean(false);

            Future<?> bFuture = singleThreadPool.submit(() -> {
                threadSeenByB.set(Thread.currentThread());
                guardB.bindExecutionThread(Thread.currentThread());
                bEnteredWait.countDown();
                try {
                    if (!releaseB.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Timed out waiting for releaseB");
                    }
                } catch (InterruptedException ie) {
                    bInterrupted.set(true);
                    Thread.currentThread().interrupt();
                }
            });

            assertThat(bEnteredWait.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(threadSeenByB.get()).isSameAs(threadSeenByA.get());

            // Deliberately fire delayed cancellations & supervisor rejection for already-terminal Attempt A while B runs on same thread.
            guardA.cancelAndInterrupt(
                    SupervisedHlsPackagingLeaseGuard.CancellationCause.HEARTBEAT_REJECTED,
                    "Delayed cancellation from Attempt A"
            );
            guardA.cancelAndInterrupt(
                    SupervisedHlsPackagingLeaseGuard.CancellationCause.LEASE_DEADLINE_EXCEEDED,
                    "Second delayed cancellation from Attempt A"
            );
            // Late heartbeat beat for Attempt A returning false must likewise never interrupt B.
            HeartbeatMediaVideoPackagingJobUseCase lateFailHb = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
            when(lateFailHb.execute(any(), anyString(), anyLong(), any())).thenReturn(false);
            HlsPackagingHeartbeatSupervisor supervisorA = new HlsPackagingHeartbeatSupervisor(
                    leaseA, "hb-worker-1", guardA, lateFailHb, policy, () -> T0, System::nanoTime
            );
            supervisorA.beatOnce();

            // Attempt B must remain uninterrupted and live, and cannot bind A again once terminal.
            assertThat(threadSeenByB.get().isInterrupted()).isFalse();
            assertThat(guardB.isCancelled()).isFalse();
            assertThat(guardA.isCancelled()).isTrue();
            guardA.bindExecutionThread(threadSeenByB.get()); // terminal guard ignores late bind

            // Now legitimately cancel Attempt B itself -> must interrupt B promptly.
            guardB.cancelAndInterrupt(
                    SupervisedHlsPackagingLeaseGuard.CancellationCause.HEARTBEAT_REJECTED,
                    "Legitimate Attempt B cancellation"
            );
            bFuture.get(5, TimeUnit.SECONDS);
            assertThat(bInterrupted.get()).isTrue();
            assertThat(guardB.isCancelled()).isTrue();
            assertThat(bInterruptedBeforeCancellation.get()).isFalse();

            // Part 2: Concurrent barrier race between guardA.cancelAndInterrupt(...) and A terminal transition + B reuse
            for (int trial = 0; trial < 25; trial++) {
                final int trialIndex = trial;
                SupervisedHlsPackagingLeaseGuard raceGuardA = new SupervisedHlsPackagingLeaseGuard(
                        UUID.randomUUID(), "hb-worker-1", 10L + trialIndex, T0.plusSeconds(60),
                        policy.leaseSafetyMargin(), () -> T0
                );
                SupervisedHlsPackagingLeaseGuard raceGuardB = new SupervisedHlsPackagingLeaseGuard(
                        UUID.randomUUID(), "hb-worker-1", 100L + trialIndex, T0.plusSeconds(60),
                        policy.leaseSafetyMargin(), () -> T0
                );
                CyclicBarrier raceBarrier = new CyclicBarrier(2);
                CountDownLatch bStartedRace = new CountDownLatch(1);
                CountDownLatch bFinishSignal = new CountDownLatch(1);
                AtomicBoolean bSpuriousInterrupt = new AtomicBoolean(false);

                ExecutorService racer = Executors.newSingleThreadExecutor();
                try {
                    Future<?> cancelFuture = racer.submit(() -> {
                        raceBarrier.await(5, TimeUnit.SECONDS);
                        raceGuardA.cancelAndInterrupt(
                                SupervisedHlsPackagingLeaseGuard.CancellationCause.SHUTDOWN_REQUESTED,
                                "Racing stale cancellation trial " + trialIndex
                        );
                        return null;
                    });
                    singleThreadPool.submit(() -> {
                        raceGuardA.bindExecutionThread(Thread.currentThread());
                        try {
                            raceBarrier.await(5, TimeUnit.SECONDS);
                        } catch (Exception ignored) {
                        } finally {
                            raceGuardA.markTerminalOutcomeReached();
                            Thread.interrupted();
                        }
                    }).get(5, TimeUnit.SECONDS);
                    cancelFuture.get(5, TimeUnit.SECONDS);

                    Future<?> raceBFuture = singleThreadPool.submit(() -> {
                        raceGuardB.bindExecutionThread(Thread.currentThread());
                        if (Thread.currentThread().isInterrupted()) {
                            bSpuriousInterrupt.set(true);
                        }
                        bStartedRace.countDown();
                        try {
                            bFinishSignal.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ie) {
                            bSpuriousInterrupt.set(true);
                        }
                    });
                    assertThat(bStartedRace.await(5, TimeUnit.SECONDS)).isTrue();
                    bFinishSignal.countDown();
                    raceBFuture.get(5, TimeUnit.SECONDS);
                    assertThat(bSpuriousInterrupt.get()).isFalse();
                    assertThat(raceGuardB.isCancelled()).isFalse();
                } finally {
                    racer.shutdownNow();
                }
            }
        } finally {
            singleThreadPool.shutdownNow();
        }
    }

    @Test
    @DisplayName("CORRECTIVE02: Heartbeat token lifecycle handles unstarted stop, startup failure, stop exception, and blocked beat drain cleanly")
    void heartbeatTokenLifecycleHandlesEdgeCasesWithoutLeaksOrDoubleRelease() throws Exception {
        ClaimedVideoPackagingLease lease = sampleLease(1L, T0.plusSeconds(60));
        HlsWorkerRuntimePolicy policy = policy(
                Duration.ofSeconds(30), Duration.ofMillis(15), Duration.ofSeconds(2), Duration.ofMinutes(5)
        );
        HeartbeatMediaVideoPackagingJobUseCase okHb = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(okHb.execute(any(), anyString(), anyLong(), any())).thenReturn(true);

        // 1. Construction without start(): zero tokens acquired/released, stop returns true idempotently.
        AtomicInteger acquiredCount1 = new AtomicInteger();
        AtomicInteger releasedCount1 = new AtomicInteger();
        SupervisedHlsPackagingLeaseGuard guard1 = guardWithCounters(lease, policy, acquiredCount1, releasedCount1);
        HlsPackagingHeartbeatSupervisor sup1 = new HlsPackagingHeartbeatSupervisor(
                lease, "hb-worker-1", guard1, okHb, policy, () -> T0, System::nanoTime
        );
        assertThat(sup1.stop()).isTrue();
        assertThat(sup1.stop()).isTrue();
        assertThat(acquiredCount1.get()).isZero();
        assertThat(releasedCount1.get()).isZero();

        // 2. Startup failure (schedulerFactory throws): acquired token released cleanly once, zero leak.
        AtomicInteger acquiredCount2 = new AtomicInteger();
        AtomicInteger releasedCount2 = new AtomicInteger();
        SupervisedHlsPackagingLeaseGuard guard2 = guardWithCounters(lease, policy, acquiredCount2, releasedCount2);
        HlsPackagingHeartbeatSupervisor sup2 = new HlsPackagingHeartbeatSupervisor(
                lease, "hb-worker-1", guard2, okHb, policy, () -> T0, System::nanoTime,
                (name, onTerm) -> { throw new IllegalStateException("Simulated thread creation failure"); }
        );
        assertThatThrownBy(sup2::start).isInstanceOf(IllegalStateException.class);
        assertThat(acquiredCount2.get()).isEqualTo(1);
        assertThat(releasedCount2.get()).isEqualTo(1);
        assertThat(sup2.stop()).isTrue();
        assertThat(releasedCount2.get()).isEqualTo(1);

        // 3. Blocked beat ignores shutdownNow interrupt: stop returns false and preserves token until beat finishes.
        CountDownLatch beatStarted = new CountDownLatch(1);
        CountDownLatch allowBeatExit = new CountDownLatch(1);
        HeartbeatMediaVideoPackagingJobUseCase blockedHb = mock(HeartbeatMediaVideoPackagingJobUseCase.class);
        when(blockedHb.execute(any(), anyString(), anyLong(), any())).thenAnswer(inv -> {
            beatStarted.countDown();
            while (allowBeatExit.getCount() > 0L) {
                try {
                    allowBeatExit.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            }
            return true;
        });
        AtomicInteger acquiredCount3 = new AtomicInteger();
        AtomicInteger releasedCount3 = new AtomicInteger();
        HlsWorkerRuntimePolicy shortGracePolicy = new HlsWorkerRuntimePolicy(
                "hb-worker-1", 1, Duration.ofSeconds(30), Duration.ofMillis(15), Duration.ofSeconds(2),
                Duration.ofMinutes(5), Duration.ofMillis(60), R2_HLS, "kiemlai-hls-priv", 6
        );
        SupervisedHlsPackagingLeaseGuard guard3 = guardWithCounters(lease, shortGracePolicy, acquiredCount3, releasedCount3);
        HlsPackagingHeartbeatSupervisor sup3 = new HlsPackagingHeartbeatSupervisor(
                lease, "hb-worker-1", guard3, blockedHb, shortGracePolicy, () -> T0, System::nanoTime
        );
        sup3.start();
        assertThat(beatStarted.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(acquiredCount3.get()).isEqualTo(1);
        assertThat(releasedCount3.get()).isZero();
        assertThat(sup3.stop()).isFalse();
        assertThat(sup3.stop()).isFalse();
        assertThat(releasedCount3.get()).isZero();

        allowBeatExit.countDown();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (releasedCount3.get() == 0 && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
        assertThat(releasedCount3.get()).isEqualTo(1);
        assertThat(sup3.stop()).isTrue();
        assertThat(releasedCount3.get()).isEqualTo(1);
    }

    private static SupervisedHlsPackagingLeaseGuard guardWithCounters(
            ClaimedVideoPackagingLease lease,
            HlsWorkerRuntimePolicy policy,
            AtomicInteger acquired,
            AtomicInteger released
    ) {
        return new SupervisedHlsPackagingLeaseGuard(
                lease.jobId(),
                "hb-worker-1",
                lease.leaseGeneration(),
                lease.leaseExpiresAt(),
                policy.leaseSafetyMargin(),
                () -> T0,
                null,
                label -> {
                    acquired.incrementAndGet();
                    AtomicBoolean closed = new AtomicBoolean(false);
                    return () -> {
                        if (closed.compareAndSet(false, true)) {
                            released.incrementAndGet();
                        }
                    };
                }
        );
    }
}
