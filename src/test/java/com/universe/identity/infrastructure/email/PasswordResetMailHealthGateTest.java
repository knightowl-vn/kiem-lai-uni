package com.universe.identity.infrastructure.email;

import com.universe.identity.application.ports.PasswordResetEmailFailureCategory;
import com.universe.identity.application.ports.PasswordResetMailHealthPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PasswordResetMailHealthGate State-Machine Tests")
class PasswordResetMailHealthGateTest {

    private static final Instant T0 = Instant.parse("2026-12-21T10:00:00Z");

    @Test
    @DisplayName("AUTHENTICATION_FAILED and CONFIGURATION_ERROR immediately open the gate from HEALTHY -> UNAVAILABLE")
    void authFailureImmediatelyOpensGate() {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));

        assertThat(gate.tryAcquireAvailability(T0).available()).isTrue();
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0);

        PasswordResetMailHealthPort.Snapshot snap = gate.getSnapshot();
        assertThat(snap.state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(snap.lastFailureCategory()).isEqualTo(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED);
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(30)).available()).isFalse();
    }

    @Test
    @DisplayName("Transient transport/timeout failures open the gate after reaching failureThreshold")
    void transientFailuresOpenAfterThreshold() {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));

        gate.recordProviderFailure(PasswordResetEmailFailureCategory.CONNECTION_FAILED, T0);
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(1)).available()).isTrue();

        gate.recordProviderFailure(PasswordResetEmailFailureCategory.TIMEOUT, T0.plusSeconds(2));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(10)).available()).isFalse();
    }

    @Test
    @DisplayName("RECIPIENT_REJECTED never opens the global provider health gate")
    void recipientRejectedNeverOpensGlobalGate() {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(1, Duration.ofSeconds(60), Duration.ofSeconds(30));

        for (int i = 0; i < 10; i++) {
            gate.recordProviderFailure(PasswordResetEmailFailureCategory.RECIPIENT_REJECTED, T0.plusSeconds(i));
        }

        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        assertThat(gate.getSnapshot().consecutiveFailures()).isZero();
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(11)).available()).isTrue();
    }

    @Test
    @DisplayName("UNAVAILABLE transitions to single-flight PROBING after openDuration, blocks concurrent callers, and recovers on success or reopens on failure")
    void halfOpenSingleFlightProbeLifecycle() {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0);

        // Before 60s -> blocked
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(59)).available()).isFalse();

        // At 60s -> single-flight probe permit granted
        PasswordResetMailHealthPort.AvailabilityPermit probe1 = gate.tryAcquireAvailability(T0.plusSeconds(60));
        assertThat(probe1.available()).isTrue();
        assertThat(probe1.probeClaimed()).isTrue();
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.PROBING);

        // Second concurrent request while probe is in-flight -> blocked (prevents thundering herd)
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(61)).available()).isFalse();

        // Probe fails -> immediately re-opens for another 60s
        gate.recordProviderFailure(probe1.probeGeneration(), PasswordResetEmailFailureCategory.CONNECTION_FAILED, T0.plusSeconds(62));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(100)).available()).isFalse();

        // After second cooldown -> probe claimed, then unused (e.g. nonexistent user) -> released cleanly
        PasswordResetMailHealthPort.AvailabilityPermit probe2 = gate.tryAcquireAvailability(T0.plusSeconds(123));
        assertThat(probe2.available()).isTrue();
        assertThat(probe2.probeClaimed()).isTrue();
        assertThat(probe2.probeGeneration()).isGreaterThan(probe1.probeGeneration());
        gate.releaseUnusedProbe(probe2.probeGeneration(), T0.plusSeconds(123));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);

        // Next real candidate can immediately probe without waiting another 60s
        PasswordResetMailHealthPort.AvailabilityPermit probe3 = gate.tryAcquireAvailability(T0.plusSeconds(124));
        assertThat(probe3.available()).isTrue();
        assertThat(probe3.probeClaimed()).isTrue();
        assertThat(probe3.probeGeneration()).isGreaterThan(probe2.probeGeneration());

        // Probe succeeds -> HEALTHY
        gate.recordSuccess(probe3.probeGeneration(), T0.plusSeconds(125));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        assertThat(gate.getSnapshot().consecutiveFailures()).isZero();
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(126)).probeClaimed()).isFalse();
    }

    @Test
    @DisplayName("DEF-01: Stale probe generations and non-probe tasks cannot release, succeed, or fail an active probe or newer state")
    void probeGenerationFencingPreventsClobberingAndStaleOverwrites() {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(
                2, Duration.ofSeconds(60), Duration.ofSeconds(30), Duration.ofSeconds(300), false
        );
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0);

        // Gen 1 acquires probe at T+60
        PasswordResetMailHealthPort.AvailabilityPermit gen1 = gate.tryAcquireAvailability(T0.plusSeconds(60));
        assertThat(gen1.probeClaimed()).isTrue();
        assertThat(gen1.probeGeneration()).isEqualTo(1L);

        // Non-probe (0L) and wrong generation (99L) release/success/failure must ALL be ignored while Gen 1 is active
        gate.releaseUnusedProbe(PasswordResetMailHealthPort.NO_PROBE_GENERATION, T0.plusSeconds(65));
        gate.releaseUnusedProbe(99L, T0.plusSeconds(65));
        gate.recordSuccess(PasswordResetMailHealthPort.NO_PROBE_GENERATION, T0.plusSeconds(65));
        gate.recordSuccess(99L, T0.plusSeconds(65));
        gate.recordProviderFailure(PasswordResetMailHealthPort.NO_PROBE_GENERATION, PasswordResetEmailFailureCategory.CONNECTION_FAILED, T0.plusSeconds(65));
        gate.recordProviderFailure(99L, PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0.plusSeconds(65));

        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.PROBING);
        assertThat(gate.getSnapshot().activeProbeGeneration()).isEqualTo(1L);

        // Gen 1 expires at T+90 -> Gen 2 takes over cleanly (no stuck PROBING!)
        PasswordResetMailHealthPort.AvailabilityPermit gen2 = gate.tryAcquireAvailability(T0.plusSeconds(90));
        assertThat(gen2.available()).isTrue();
        assertThat(gen2.probeClaimed()).isTrue();
        assertThat(gen2.probeGeneration()).isEqualTo(2L);

        // Late callbacks from expired Gen 1 CANNOT clobber Gen 2!
        gate.releaseUnusedProbe(gen1.probeGeneration(), T0.plusSeconds(95));
        gate.recordSuccess(gen1.probeGeneration(), T0.plusSeconds(95));
        gate.recordProviderFailure(gen1.probeGeneration(), PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0.plusSeconds(95));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.PROBING);
        assertThat(gate.getSnapshot().activeProbeGeneration()).isEqualTo(2L);

        // Gen 2 succeeds -> HEALTHY; late failure from Gen 1 cannot re-open HEALTHY!
        gate.recordSuccess(gen2.probeGeneration(), T0.plusSeconds(96));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        gate.recordProviderFailure(gen1.probeGeneration(), PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0.plusSeconds(97));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);

        // Re-open with AUTH failure, start Gen 3, fail Gen 3 -> UNAVAILABLE; late success from Gen 2 cannot flip UNAVAILABLE -> HEALTHY!
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0.plusSeconds(100));
        PasswordResetMailHealthPort.AvailabilityPermit gen3 = gate.tryAcquireAvailability(T0.plusSeconds(160));
        assertThat(gen3.probeGeneration()).isEqualTo(3L);
        gate.recordProviderFailure(gen3.probeGeneration(), PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0.plusSeconds(161));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        gate.recordSuccess(gen2.probeGeneration(), T0.plusSeconds(162));
        gate.recordSuccess(PasswordResetMailHealthPort.NO_PROBE_GENERATION, T0.plusSeconds(162));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
    }

    @Test
    @DisplayName("DEF-01: Multithreaded concurrent probe acquisition grants strictly one single-flight probe winner")
    void concurrentProbeAcquisitionGrantsStrictlyOneWinner() throws Exception {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(
                2, Duration.ofSeconds(60), Duration.ofSeconds(30), Duration.ofSeconds(300), false
        );
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0);

        int threads = 16;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger winners = new AtomicInteger();
        List<Future<PasswordResetMailHealthPort.AvailabilityPermit>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    PasswordResetMailHealthPort.AvailabilityPermit permit = gate.tryAcquireAvailability(T0.plusSeconds(60));
                    if (permit.available() && permit.probeClaimed()) {
                        winners.incrementAndGet();
                    }
                    return permit;
                }));
            }
            for (Future<PasswordResetMailHealthPort.AvailabilityPermit> f : futures) {
                f.get(5, TimeUnit.SECONDS);
            }
            assertThat(winners.get()).isEqualTo(1);
            assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.PROBING);
            assertThat(gate.getSnapshot().activeProbeGeneration()).isEqualTo(1L);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("DEF-05: Transient failures decay after quiet window; failures inside window trip breaker; auth/config still fail closed")
    void failureCounterDecaysAcrossQuietWindowAndPreservesAuthFailClosed() throws Exception {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(
                2, Duration.ofSeconds(60), Duration.ofSeconds(30), Duration.ofSeconds(300), false
        );

        // Failure 1 at T0
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.TIMEOUT, T0);
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        assertThat(gate.getSnapshot().consecutiveFailures()).isEqualTo(1);

        // Failure 2 at T0 + 300s (exact window boundary -> T0 expired!) -> does NOT trip breaker!
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.TIMEOUT, T0.plusSeconds(300));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        assertThat(gate.getSnapshot().consecutiveFailures()).isEqualTo(1);

        // Quiet period passes: at T0 + 600s, tryAcquireAvailability prunes stale count to 0
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(600)).available()).isTrue();
        assertThat(gate.getSnapshot().consecutiveFailures()).isZero();

        // Two closely spaced failures inside window (T+610 and T+909 = 299s apart < 300s) DO trip breaker!
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.CONNECTION_FAILED, T0.plusSeconds(610));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.TIMEOUT, T0.plusSeconds(909));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(gate.getSnapshot().consecutiveFailures()).isEqualTo(2);

        // Successful probe clears failure history completely
        PasswordResetMailHealthPort.AvailabilityPermit probe = gate.tryAcquireAvailability(T0.plusSeconds(970));
        gate.recordSuccess(probe.probeGeneration(), T0.plusSeconds(971));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        assertThat(gate.getSnapshot().consecutiveFailures()).isZero();

        // AUTHENTICATION_FAILED still opens immediately on 1st failure even with empty window
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0.plusSeconds(1500));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);

        // Concurrent failure recording remains thread-safe
        PasswordResetMailHealthGate concurrentGate = new PasswordResetMailHealthGate(
                5, Duration.ofSeconds(60), Duration.ofSeconds(30), Duration.ofSeconds(300), false
        );
        int threads = 8;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                fs.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    concurrentGate.recordProviderFailure(PasswordResetEmailFailureCategory.TIMEOUT, T0.plusSeconds(idx));
                    return null;
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : fs) {
                f.get(5, TimeUnit.SECONDS);
            }
            assertThat(concurrentGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("Incomplete static mail configuration initializes permanently UNAVAILABLE without touching network")
    void incompleteStaticConfigurationStartsUnavailable() {
        PasswordResetMailHealthGate blankPasswordGate = new PasswordResetMailHealthGate(
                2, 60, 30,
                "smtp.gmail.com", "user@example.test", "   ", "user@example.test", true
        );

        assertThat(blankPasswordGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(blankPasswordGate.getSnapshot().lastFailureCategory())
                .isEqualTo(PasswordResetEmailFailureCategory.CONFIGURATION_ERROR);
        assertThat(blankPasswordGate.tryAcquireAvailability(T0).available()).isFalse();
        assertThat(blankPasswordGate.tryAcquireAvailability(T0.plusSeconds(3600)).available()).isFalse();

        PasswordResetMailHealthGate bareSenderGate = new PasswordResetMailHealthGate(
                2, 60, 30,
                "smtp.resend.com", "resend", "synthetic-key", "resend", true
        );
        assertThat(bareSenderGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(bareSenderGate.getSnapshot().lastFailureCategory())
                .isEqualTo(PasswordResetEmailFailureCategory.CONFIGURATION_ERROR);
    }
}
