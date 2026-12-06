package com.universe.screen.application.usecase;

import com.universe.screen.application.exceptions.ScreenTrackTransitionBlockedException;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
import com.universe.screen.application.ports.ScreenHlsTrackTransitionPort;
import com.universe.screen.application.ports.ScreenTitleRepositoryPort;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort.ScreenTrackTransitionRecord;
import com.universe.screen.application.ports.ScreenTrackTransitionJournalPort.TransitionPhase;
import com.universe.screen.application.usecase.ScreenTrackTransitionHeartbeatSupervisor.CancellationCause;
import com.universe.screen.application.usecase.ScreenTrackTransitionHeartbeatSupervisor.TransitionHeartbeatPolicy;
import com.universe.screen.domain.ScreenEntry;
import com.universe.screen.domain.ScreenEntryAudioTrack;
import com.universe.screen.domain.ScreenEntryType;
import com.universe.screen.domain.ScreenPresentation;
import com.universe.screen.domain.ScreenStructure;
import com.universe.screen.domain.ScreenTitle;
import com.universe.screen.domain.ScreenTrackAccessMode;
import com.universe.screen.domain.ScreenTrackKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(value = 30, unit = TimeUnit.SECONDS)
@DisplayName("MS08-HLS-MASTER01-CORRECTIVE06C (HB-01): Transition Heartbeat Supervisor, Watchdog & Cancellation")
class ScreenTrackTransitionHeartbeatSupervisorTest {

    private static final Instant T0 = Instant.parse("2026-12-06T10:00:00Z");

    private static Clock mutableClock(AtomicReference<Instant> ref) {
        return new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return ref.get();
            }
        };
    }

    private static TransitionHeartbeatPolicy fastPolicy() {
        return new TransitionHeartbeatPolicy(
                Duration.ofSeconds(10),
                Duration.ofMillis(30),
                Duration.ofSeconds(2),
                Duration.ofMillis(20),
                Duration.ofSeconds(30),
                Duration.ofMillis(500),
                3
        );
    }

    @Test
    @DisplayName("HB-A: Independent heartbeat renews lease while remote work is blocked without overlapping beats")
    void hbAIndependentHeartbeatRenewsWhileRemoteBlockedAndNeverOverlaps() throws Exception {
        UUID transitionId = UUID.randomUUID();
        AtomicReference<Instant> clockRef = new AtomicReference<>(T0);
        AtomicReference<Instant> persistedLease = new AtomicReference<>(T0.plusSeconds(10));
        AtomicInteger concurrentBeats = new AtomicInteger(0);
        AtomicInteger maxConcurrentBeats = new AtomicInteger(0);
        CountDownLatch twoBeatsDone = new CountDownLatch(2);

        ScreenTrackTransitionJournalPort journal = mock(ScreenTrackTransitionJournalPort.class);
        when(journal.renewStagedCopyLease(any(), anyString(), anyLong(), any(), any())).thenAnswer(inv -> {
            int inFlight = concurrentBeats.incrementAndGet();
            maxConcurrentBeats.accumulateAndGet(inFlight, Math::max);
            try {
                // Advance controlled clock forward by 4s per renewal to prove persisted lease moves past initial expiry
                Instant nextNow = clockRef.updateAndGet(cur -> cur.plusSeconds(4));
                Instant newLease = nextNow.plusSeconds(10);
                persistedLease.set(newLease);
                twoBeatsDone.countDown();
                return true;
            } finally {
                concurrentBeats.decrementAndGet();
            }
        });

        AtomicBoolean terminatedNotified = new AtomicBoolean(false);
        ScreenTrackTransitionHeartbeatSupervisor supervisor = new ScreenTrackTransitionHeartbeatSupervisor(
                transitionId,
                "worker-A",
                1L,
                T0.plusSeconds(10),
                journal,
                fastPolicy(),
                mutableClock(clockRef),
                System::nanoTime,
                () -> terminatedNotified.set(true)
        );
        supervisor.bindExecutionThread(Thread.currentThread());
        supervisor.start();
        try {
            // Simulate blocked remote operation waiting while independent background heartbeats fire
            assertThat(twoBeatsDone.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(supervisor.heartbeatSuccessCount()).isGreaterThanOrEqualTo(2);
            assertThat(persistedLease.get()).isAfter(T0.plusSeconds(10));
            assertThat(supervisor.confirmedLeaseExpiresAt()).isAfter(T0.plusSeconds(10));
            assertThat(maxConcurrentBeats.get()).isEqualTo(1);
            assertThat(supervisor.isCancelled()).isFalse();
            assertThat(supervisor.isLeaseActiveForContinuation()).isTrue();
        } finally {
            supervisor.markRemoteWorkCompleted();
            assertThat(supervisor.stop()).isTrue();
        }
        assertThat(supervisor.isPhysicallyTerminated()).isTrue();
        assertThat(terminatedNotified.get()).isTrue();
    }

    @Test
    @DisplayName("HB-C: Transient renewal failures preserve expiry and recover; persistent failure cancels fail-closed")
    void hbCTransientAndPersistentHeartbeatFailures() {
        UUID transitionId = UUID.randomUUID();
        AtomicReference<Instant> clockRef = new AtomicReference<>(T0);
        AtomicInteger callCount = new AtomicInteger(0);
        ScreenTrackTransitionJournalPort journal = mock(ScreenTrackTransitionJournalPort.class);
        when(journal.renewStagedCopyLease(any(), anyString(), anyLong(), any(), any())).thenAnswer(inv -> {
            int n = callCount.incrementAndGet();
            if (n <= 2) {
                throw new RuntimeException("Transient DB blip #" + n);
            }
            if (n == 3) {
                return true;
            }
            throw new RuntimeException("Persistent DB outage #" + n);
        });

        ScreenTrackTransitionHeartbeatSupervisor supervisor = new ScreenTrackTransitionHeartbeatSupervisor(
                transitionId,
                "worker-A",
                1L,
                T0.plusSeconds(10),
                journal,
                fastPolicy(),
                mutableClock(clockRef),
                System::nanoTime,
                null
        );

        // Two transient failures (< maxConsecutiveFailures=3): confirmed lease unchanged, NOT cancelled
        clockRef.set(T0.plusSeconds(2));
        supervisor.beatOnce();
        supervisor.beatOnce();
        assertThat(supervisor.isCancelled()).isFalse();
        assertThat(supervisor.confirmedLeaseExpiresAt()).isEqualTo(T0.plusSeconds(10));
        assertThat(supervisor.consecutiveFailureCount()).isEqualTo(2);

        // 3rd call succeeds -> resets consecutive failure count & advances confirmed expiry
        clockRef.set(T0.plusSeconds(4));
        supervisor.beatOnce();
        assertThat(supervisor.isCancelled()).isFalse();
        assertThat(supervisor.consecutiveFailureCount()).isZero();
        assertThat(supervisor.confirmedLeaseExpiresAt()).isEqualTo(T0.plusSeconds(14));

        // 3 consecutive persistent failures -> cancels with LEASE_DEADLINE_EXCEEDED
        supervisor.beatOnce();
        supervisor.beatOnce();
        assertThat(supervisor.isCancelled()).isFalse();
        supervisor.beatOnce();
        assertThat(supervisor.isCancelled()).isTrue();
        assertThat(supervisor.cancellationCause()).contains(CancellationCause.LEASE_DEADLINE_EXCEEDED);
        assertThat(supervisor.isLeaseActiveForContinuation()).isFalse();
    }

    @Test
    @DisplayName("HB-C / HB-D: Stalled DB heartbeat thread cannot starve independent watchdog; physical termination tracked separately")
    void hbCStalledDbHeartbeatDoesNotStarveWatchdogAndTracksPhysicalTermination() throws Exception {
        UUID transitionId = UUID.randomUUID();
        AtomicReference<Instant> clockRef = new AtomicReference<>(T0);
        CountDownLatch beatStalled = new CountDownLatch(1);
        CountDownLatch releaseStalledBeat = new CountDownLatch(1);
        AtomicBoolean physicalTermFired = new AtomicBoolean(false);

        ScreenTrackTransitionJournalPort journal = mock(ScreenTrackTransitionJournalPort.class);
        when(journal.renewStagedCopyLease(any(), anyString(), anyLong(), any(), any())).thenAnswer(inv -> {
            beatStalled.countDown();
            // Simulate uninterruptible / slow JDBC stall ignoring first interrupt until explicitly released
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                try {
                    if (releaseStalledBeat.await(20, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException ignored) {
                    // Intentionally ignore interrupt to prove logical stop != physical termination
                }
            }
            return true;
        });

        TransitionHeartbeatPolicy policy = new TransitionHeartbeatPolicy(
                Duration.ofSeconds(10),
                Duration.ofMillis(20),
                Duration.ofSeconds(2),
                Duration.ofMillis(15),
                Duration.ofSeconds(30),
                Duration.ofMillis(80),
                3
        );
        ScreenTrackTransitionHeartbeatSupervisor supervisor = new ScreenTrackTransitionHeartbeatSupervisor(
                transitionId,
                "worker-A",
                1L,
                T0.plusSeconds(10),
                journal,
                policy,
                mutableClock(clockRef),
                System::nanoTime,
                () -> physicalTermFired.set(true)
        );

        supervisor.start();
        try {
            // Confirm heartbeat thread is blocked inside DB renewal call
            assertThat(beatStalled.await(5, TimeUnit.SECONDS)).isTrue();

            // Advance clock past confirmed safety margin (T0 + 8s) while heartbeat thread is completely stalled!
            clockRef.set(T0.plusSeconds(9));

            // Independent watchdog thread MUST cancel the supervisor without waiting on the stalled DB heartbeat!
            long waitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!supervisor.isCancelled() && System.nanoTime() < waitEnd) {
                Thread.sleep(10);
            }
            assertThat(supervisor.isCancelled()).isTrue();
            assertThat(supervisor.cancellationCause()).contains(CancellationCause.LEASE_DEADLINE_EXCEEDED);

            // Logical stop returns false while stalled DB heartbeat thread has not physically exited!
            boolean stoppedPhysically = supervisor.stop();
            assertThat(stoppedPhysically).isFalse();
            assertThat(supervisor.isPhysicallyTerminated()).isFalse();
            assertThat(physicalTermFired.get()).isFalse();
        } finally {
            releaseStalledBeat.countDown();
        }

        // Once stalled thread physically exits, terminated() fires onPhysicalTermination!
        long termWaitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!supervisor.isPhysicallyTerminated() && System.nanoTime() < termWaitEnd) {
            Thread.sleep(10);
        }
        assertThat(supervisor.isPhysicallyTerminated()).isTrue();
        assertThat(physicalTermFired.get()).isTrue();
    }

    @Test
    @DisplayName("HB-C: Monotonic attempt budget (ATTEMPT_TIMEOUT), rejection (HEARTBEAT_REJECTED), and non-overlapping beat guard")
    void hbCMonotonicAttemptBudgetAndRejection() {
        UUID transitionId = UUID.randomUUID();
        AtomicReference<Instant> clockRef = new AtomicReference<>(T0);
        AtomicLong monoNanos = new AtomicLong(1_000_000_000L);
        ScreenTrackTransitionJournalPort journal = mock(ScreenTrackTransitionJournalPort.class);
        when(journal.renewStagedCopyLease(any(), anyString(), anyLong(), any(), any())).thenReturn(false);

        // 1. Heartbeat rejection (wrong owner / obsolete generation / expired) -> HEARTBEAT_REJECTED
        ScreenTrackTransitionHeartbeatSupervisor rejSup = new ScreenTrackTransitionHeartbeatSupervisor(
                transitionId, "worker-A", 1L, T0.plusSeconds(10), journal, fastPolicy(), mutableClock(clockRef), monoNanos::get, null
        );
        rejSup.beatOnce();
        assertThat(rejSup.isCancelled()).isTrue();
        assertThat(rejSup.cancellationCause()).contains(CancellationCause.HEARTBEAT_REJECTED);

        // 2. Monotonic maxAttemptDuration exceeded -> ATTEMPT_TIMEOUT (even if wall clock never moved!)
        when(journal.renewStagedCopyLease(any(), anyString(), anyLong(), any(), any())).thenReturn(true);
        TransitionHeartbeatPolicy budgetPolicy = new TransitionHeartbeatPolicy(
                Duration.ofSeconds(10), Duration.ofSeconds(2), Duration.ofSeconds(1),
                Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofMillis(100), 3
        );
        ScreenTrackTransitionHeartbeatSupervisor budgetSup = new ScreenTrackTransitionHeartbeatSupervisor(
                transitionId, "worker-A", 1L, T0.plusSeconds(10), journal, budgetPolicy, mutableClock(clockRef), monoNanos::get, null
        );
        budgetSup.start();
        try {
            monoNanos.addAndGet(Duration.ofSeconds(6).toNanos());
            budgetSup.checkWatchdogOnce();
            assertThat(budgetSup.isCancelled()).isTrue();
            assertThat(budgetSup.cancellationCause()).contains(CancellationCause.ATTEMPT_TIMEOUT);
            assertThat(budgetSup.isLeaseActiveForContinuation()).isFalse();
        } finally {
            assertThat(budgetSup.stop()).isTrue();
        }
    }

    @Test
    @DisplayName("HB-B / HB-D: Late remote completion after lease loss is rejected; concurrency cap and @PreDestroy shutdown fail closed")
    void hbBLateCompletionRejectedAndBoundedConcurrencyAndShutdown() throws Exception {
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID track2Id = UUID.randomUUID();
        UUID assetId = UUID.randomUUID();
        UUID privPkgId = UUID.randomUUID();

        ScreenTitle title = ScreenTitle.createDraft(titleId, "t", "Title", ScreenStructure.SERIES, ScreenPresentation.ANIMATION_3D, T0);
        ScreenEntry entry = ScreenEntry.createDraft(entryId, titleId, "ep", ScreenEntryType.EPISODE, 1, "Ep", null, null, null, 1200L, T0);
        ScreenEntryAudioTrack track1 = ScreenEntryAudioTrack.createDraft(trackId, entryId, assetId, ScreenTrackKind.DUBBED, "vi", "Dub1", ScreenTrackAccessMode.PRIVATE, false, 1, T0);
        track1.publish(T0.plusSeconds(1));
        ScreenEntryAudioTrack track2 = ScreenEntryAudioTrack.createDraft(track2Id, entryId, assetId, ScreenTrackKind.DUBBED, "en", "Dub2", ScreenTrackAccessMode.PRIVATE, false, 2, T0);
        track2.publish(T0.plusSeconds(1));

        ScreenTitleRepositoryPort titleRepo = mock(ScreenTitleRepositoryPort.class);
        ScreenEntryRepositoryPort entryRepo = mock(ScreenEntryRepositoryPort.class);
        ScreenEntryAudioTrackRepositoryPort trackRepo = mock(ScreenEntryAudioTrackRepositoryPort.class);
        ScreenTrackMediaContractPort mediaContract = mock(ScreenTrackMediaContractPort.class);
        ScreenHlsTrackTransitionPort hlsPort = mock(ScreenHlsTrackTransitionPort.class);
        ScreenTrackTransitionJournalPort journal = mock(ScreenTrackTransitionJournalPort.class);

        when(titleRepo.findById(titleId)).thenReturn(Optional.of(title));
        when(entryRepo.findById(entryId)).thenReturn(Optional.of(entry));
        when(trackRepo.findSnapshotById(trackId)).thenReturn(Optional.of(new ScreenEntryAudioTrackRepositoryPort.LockedAudioTrackSnapshot(track1, 0L)));
        when(trackRepo.findSnapshotById(track2Id)).thenReturn(Optional.of(new ScreenEntryAudioTrackRepositoryPort.LockedAudioTrackSnapshot(track2, 0L)));
        when(mediaContract.lockAndValidateAudioAsset(assetId)).thenReturn(new ScreenTrackMediaContractPort.ScreenTrackAssetSnapshot(assetId, 1, "audio/mp4", null, "ACTIVE"));
        when(hlsPort.isVisibilityTransitionsEnabled()).thenReturn(true);
        when(hlsPort.hasVerifiedAtomicPublicPublicationBoundary(assetId, 1)).thenReturn(true);
        when(hlsPort.findReadyPackage(assetId, 1, "PUBLIC_HLS")).thenReturn(null);
        when(hlsPort.findReadyPackage(assetId, 1, "PRIVATE_HLS")).thenReturn(
                new ScreenHlsTrackTransitionPort.OptionalPackageSummary(privPkgId, UUID.randomUUID(), assetId, 1, "PRIVATE_HLS", "READY", null)
        );
        when(hlsPort.hasAnyPublicPackageExposure(assetId)).thenReturn(false);
        when(journal.findByIdempotencyKey(anyString())).thenReturn(Optional.empty());
        when(journal.findLatestIncompleteForTrack(any())).thenReturn(Optional.empty());

        UUID stagedId = UUID.randomUUID();
        when(journal.beginStagedTransition(anyString(), any(), any(), any(), any(), anyInt(), any(), any(), anyString(), anyString(), any(), any()))
                .thenReturn(new ScreenTrackTransitionRecord(
                        stagedId, "k-late", titleId, entryId, trackId, assetId, 1, ScreenTrackAccessMode.PUBLIC,
                        TransitionPhase.STAGED_COPY, "worker-A", T0.plusSeconds(10), 1L, privPkgId, null, "PUBLIC_HLS", null, null, null, T0, T0
                ));
        // First background heartbeat rejects (simulating Recovery B reclaimed the lease!)
        CountDownLatch rejectedHeartbeat = new CountDownLatch(1);
        when(journal.renewStagedCopyLease(any(), anyString(), anyLong(), any(), any())).thenAnswer(inv -> {
            rejectedHeartbeat.countDown();
            return false;
        });

        CountDownLatch remoteEntered = new CountDownLatch(1);
        CountDownLatch releaseRemote = new CountDownLatch(1);
        when(hlsPort.transitionTrackStorage(any(ScreenHlsTrackTransitionPort.TransitionCommand.class))).thenAnswer(inv -> {
            remoteEntered.countDown();
            // Intentionally ignore interrupt and return a LATE "successful" TransitionOutcome!
            long waitEnd = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < waitEnd) {
                try {
                    if (releaseRemote.await(20, TimeUnit.MILLISECONDS)) {
                        break;
                    }
                } catch (InterruptedException ignored) {
                }
            }
            return new ScreenHlsTrackTransitionPort.TransitionOutcome(
                    true, "COMPLETED", "PUBLIC_HLS", UUID.randomUUID(), privPkgId,
                    "objects/hls/audio/late/", true, true, false, null, "Late completed outcome"
            );
        });

        AtomicReference<Instant> clockRef = new AtomicReference<>(T0);
        // Set maxConcurrentSupervisedTransitions=1 to test bounded concurrency rejection cleanly
        ManageScreenTrackVisibilityTransitionUseCase useCase = new ManageScreenTrackVisibilityTransitionUseCase(
                titleRepo, entryRepo, trackRepo, mediaContract, hlsPort, journal, null,
                mutableClock(clockRef), "worker-A", fastPolicy(), System::nanoTime, 1
        );

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Throwable> f1 = pool.submit(() -> {
                try {
                    useCase.transitionAudioTrackAccessMode(titleId, entryId, trackId, ScreenTrackAccessMode.PUBLIC, "k-late", null);
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            assertThat(remoteEntered.await(5, TimeUnit.SECONDS)).isTrue();

            // While transition #1 holds the single permit, transition #2 is rejected immediately with TRANSITION_CONCURRENCY_LIMIT_REACHED
            assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, track2Id, ScreenTrackAccessMode.PUBLIC, "k-cap", null))
                    .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                    .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                    .isEqualTo("TRANSITION_CONCURRENCY_LIMIT_REACHED");

            // Wait for background heartbeat rejection while remote work is still blocked, then release late remote result
            assertThat(rejectedHeartbeat.await(5, TimeUnit.SECONDS)).isTrue();
            releaseRemote.countDown();

            Throwable outcome = f1.get(5, TimeUnit.SECONDS);
            assertThat(outcome).isInstanceOf(ScreenTrackTransitionBlockedException.class);
            ScreenTrackTransitionBlockedException blocked = (ScreenTrackTransitionBlockedException) outcome;
            assertThat(blocked.getErrorCode()).isEqualTo("STAGED_COPY_LEASE_LOST");
            assertThat(blocked.isPriorPublicUrlsRemainAccessible()).isTrue();
            assertThat(useCase.activeSupervisedTransitionCount()).isZero();
            assertThat(useCase.availableSupervisedTransitionPermits()).isEqualTo(1);

            // @PreDestroy shutdown rejects subsequent transition attempts fail-closed
            useCase.shutdown();
            assertThatThrownBy(() -> useCase.transitionAudioTrackAccessMode(titleId, entryId, track2Id, ScreenTrackAccessMode.PUBLIC, "k-shut", null))
                    .isInstanceOf(ScreenTrackTransitionBlockedException.class)
                    .extracting(e -> ((ScreenTrackTransitionBlockedException) e).getErrorCode())
                    .isEqualTo("TRANSITION_SHUTDOWN_CANCELLED");
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
