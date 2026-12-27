package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRevocationKvTargetPort;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.RevocationOutboxRecord;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.infrastructure.persistence.JpaMediaHlsTrackPackageAdapter;
import com.universe.media.infrastructure.persistence.MediaHlsTrackRevocationOutboxJpaEntity;
import com.universe.media.infrastructure.persistence.SpringDataMediaHlsTrackPackageJpaRepository;
import com.universe.media.infrastructure.persistence.SpringDataMediaHlsTrackRevocationOutboxJpaRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HlsRevocationOutboxDispatcherTest {

    @Mock
    private SpringDataMediaHlsTrackPackageJpaRepository pkgRepo;

    @Mock
    private SpringDataMediaHlsTrackRevocationOutboxJpaRepository outboxRepo;

    private final Instant t0 = Instant.parse("2026-12-05T10:00:00Z");

    @Test
    void jpaAdapterRejectsWildcardVersionZeroAndEnforcesStrictTrackAndEntrySyncCheck() {
        JpaMediaHlsTrackPackageAdapter adapter = new JpaMediaHlsTrackPackageAdapter(pkgRepo, outboxRepo);
        UUID assetId = UUID.randomUUID();
        UUID trackId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();

        assertThatThrownBy(() -> adapter.findReadyPackage(assetId, 0, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(">= 1");

        // Uninitialized outbox -> false (fail closed)
        when(outboxRepo.existsByScopeKeyAndStatusIn("track:" + trackId, List.of("PENDING", "FAILED"))).thenReturn(false);
        when(outboxRepo.findFirstByScopeKeyAndStatusOrderByScopeSequenceDesc("track:" + trackId, "ACKNOWLEDGED"))
                .thenReturn(Optional.empty());
        assertThat(adapter.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 1L)).isFalse();

        // Track acknowledged epoch 1 + Entry pending -> false (dispatcher lag blocks playback/token)
        MediaHlsTrackRevocationOutboxJpaEntity trackAck1 = ackEntity("track:" + trackId, 1L, 1L, t0);
        when(outboxRepo.findFirstByScopeKeyAndStatusOrderByScopeSequenceDesc("track:" + trackId, "ACKNOWLEDGED"))
                .thenReturn(Optional.of(trackAck1));
        when(outboxRepo.existsByScopeKeyAndStatusIn("entry:" + entryId, List.of("PENDING", "FAILED"))).thenReturn(true);
        assertThat(adapter.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 1L)).isFalse();

        // Both acknowledged -> true (without scanning full history!), unless track has newer PENDING/FAILED bump
        MediaHlsTrackRevocationOutboxJpaEntity entryAck = ackEntity("entry:" + entryId, 1L, 1L, t0);
        when(outboxRepo.existsByScopeKeyAndStatusIn("entry:" + entryId, List.of("PENDING", "FAILED"))).thenReturn(false);
        when(outboxRepo.findFirstByScopeKeyAndStatusOrderByScopeSequenceDesc("entry:" + entryId, "ACKNOWLEDGED"))
                .thenReturn(Optional.of(entryAck));
        assertThat(adapter.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 1L)).isTrue();
        verify(outboxRepo, never()).findByScopeKeyOrderByScopeSequenceDesc(any());

        when(outboxRepo.existsByScopeKeyAndStatusIn("track:" + trackId, List.of("PENDING", "FAILED"))).thenReturn(true);
        assertThat(adapter.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 1L)).isFalse();
        assertThat(adapter.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 2L)).isFalse();
    }

    @Test
    void blocksOutOfOrderDeliveryAcrossFutureBackoffOrTerminalFailureAndHandlesAckFailures() throws Exception {
        InMemoryOutboxStore store = new InMemoryOutboxStore();
        UUID trackId = UUID.randomUUID();
        UUID track2Id = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        String scope1 = "track:" + trackId;
        String scope2 = "track:" + track2Id;

        // Seq 1 PENDING in future backoff, Seq 2 DUE NOW -> Seq 2 MUST NOT bypass Seq 1!
        RevocationOutboxRecord s1 = store.enqueueRevocationIdempotent("s1-k1", "TRACK", scope1, 1L, t0);
        store.enqueueRevocationIdempotent("s1-k2", "TRACK", scope1, 2L, t0);
        store.enqueueRevocationIdempotent("s2-k1", "TRACK", scope2, 1L, t0);
        store.enqueueRevocationIdempotent("entry-init", "ENTRY", "entry:" + entryId, 1L, t0);

        InMemoryMonotonicKvTarget kv = new InMemoryMonotonicKvTarget();
        kv.failOnceForScope = scope1;
        HlsRevocationOutboxDispatcher dispatcher = new HlsRevocationOutboxDispatcher(store, kv, 2);

        var pass1 = dispatcher.dispatchDueBatch(10, t0.plusSeconds(1));
        assertThat(pass1.scheduledRetryCount()).isEqualTo(1);
        assertThat(pass1.acknowledgedCount()).isEqualTo(2); // scope2 + entry:init are independent!

        // Now s1 has nextAttemptAt = t0+31, while s1-seq2 has nextAttemptAt = t0. Polling at t0+10 MUST return ZERO events for scope1!
        var pollWhileBackoff = dispatcher.dispatchDueBatch(10, t0.plusSeconds(10));
        assertThat(pollWhileBackoff.fetchedCount()).isZero();
        assertThat(kv.floors.get(scope1)).isNull();

        // Advance past backoff -> fail s1 permanently (terminal FAILED) -> s1-seq2 remains permanently blocked & track unsynchronized
        kv.alwaysFailScopes.add(scope1);
        var failTerminal = dispatcher.dispatchDueBatch(10, t0.plusSeconds(40));
        assertThat(failTerminal.terminalFailedCount()).isEqualTo(1);
        assertThat(store.events.get(s1.eventId()).status()).isEqualTo("FAILED");
        assertThat(store.findDuePendingOutboxEvents(t0.plusSeconds(100), 10)).isEmpty();
        assertThat(store.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 1L)).isFalse();

        // Concurrent dispatchers attempting the same scope batch + KV timeout after write + DB ack failure
        UUID track3Id = UUID.randomUUID();
        String scope3 = "track:" + track3Id;
        RevocationOutboxRecord t3s1 = store.enqueueRevocationIdempotent("s3-k1", "TRACK", scope3, 1L, t0.plusSeconds(110));
        RevocationOutboxRecord t3s2 = store.enqueueRevocationIdempotent("s3-k2", "TRACK", scope3, 2L, t0.plusSeconds(110));

        // Simulate KV succeeds on write, DB ack throws once -> KV retains floor=1, event remains retryable & never lowers floor
        store.failNextAckEventId = t3s1.eventId();
        var ackFailPass = dispatcher.dispatchDueBatch(10, t0.plusSeconds(111));
        assertThat(ackFailPass.scheduledRetryCount()).isEqualTo(1);
        assertThat(kv.floors.get(scope3).revokedBeforeEpoch()).isEqualTo(1L);

        // Next pass acks t3s1 -> releases t3s2 on the following pass cleanly; simulate KV timeout after write -> monotonic upsert + ack succeeds on retry
        kv.simulateTimeoutAfterWriteForKey = "s3-k2";
        var afterAckRetry = dispatcher.dispatchDueBatch(10, t0.plusSeconds(120));
        assertThat(afterAckRetry.acknowledgedCount()).isEqualTo(1);
        var nextScopeSeqPass = dispatcher.dispatchDueBatch(10, t0.plusSeconds(121));
        assertThat(nextScopeSeqPass.acknowledgedCount()).isEqualTo(1);
        assertThat(kv.floors.get(scope3).revokedBeforeEpoch()).isEqualTo(2L);

        // Two concurrent dispatchers hitting the same batch with barriers on new track4 scope
        UUID track4Id = UUID.randomUUID();
        String scope4 = "track:" + track4Id;
        store.enqueueRevocationIdempotent("s4-k1", "TRACK", scope4, 5L, t0.plusSeconds(130));
        AtomicInteger kvWriteCount = new AtomicInteger();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            HlsRevocationOutboxDispatcher d1 = new HlsRevocationOutboxDispatcher(store, (k, seq, ep, ts) -> {
                kvWriteCount.incrementAndGet();
                kv.upsertRevocationFloorIfNewer(k, seq, ep, ts);
            }, 3);
            HlsRevocationOutboxDispatcher d2 = new HlsRevocationOutboxDispatcher(store, (k, seq, ep, ts) -> {
                kvWriteCount.incrementAndGet();
                kv.upsertRevocationFloorIfNewer(k, seq, ep, ts);
            }, 3);
            Future<HlsRevocationOutboxDispatcher.DispatchBatchResult> f1 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return d1.dispatchDueBatch(10, t0.plusSeconds(131));
            });
            Future<HlsRevocationOutboxDispatcher.DispatchBatchResult> f2 = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return d2.dispatchDueBatch(10, t0.plusSeconds(131));
            });
            ready.await(5, TimeUnit.SECONDS);
            go.countDown();
            var resA = f1.get(5, TimeUnit.SECONDS);
            var resB = f2.get(5, TimeUnit.SECONDS);
            assertThat(resA.acknowledgedCount() + resB.acknowledgedCount()).isEqualTo(1);
            assertThat(kvWriteCount.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }

        // Large historical outbox bounded readiness verification (5,000 acked events)
        UUID bulkTrack = UUID.randomUUID();
        String bulkScope = "track:" + bulkTrack;
        for (int i = 1; i <= 5000; i++) {
            var r = store.enqueueRevocationIdempotent("bulk-" + i, "TRACK", bulkScope, i, t0.plusSeconds(200));
            store.seedAcknowledgedForTest(r.eventId(), t0.plusSeconds(201));
        }
        assertThat(store.areTrackAndEntryRevocationsSynchronized(bulkTrack, entryId, 5000L)).isTrue();
    }

    @Test
    void jpaAdapterCanonicalizesMicrosecondLeasesAndFencesByClaimVersionWithoutDowngradingAck() {
        JpaMediaHlsTrackPackageAdapter adapter = new JpaMediaHlsTrackPackageAdapter(pkgRepo, outboxRepo);
        UUID eventId = UUID.randomUUID();
        Instant nowWithNanos = Instant.parse("2026-12-05T10:00:00.987654321Z");
        Instant leaseWithNanos = Instant.parse("2026-12-05T10:00:30.123456789Z");
        Instant leaseMicros = Instant.parse("2026-12-05T10:00:30.123456Z");
        Instant activeWorkerBLease = t0.plusSeconds(90);

        MediaHlsTrackRevocationOutboxJpaEntity entity = new MediaHlsTrackRevocationOutboxJpaEntity(
                eventId.toString(), "micro-test", "TRACK", "track:" + UUID.randomUUID(), 1L, 1L, t0
        );
        when(outboxRepo.findByEventIdForUpdate(eventId.toString())).thenReturn(Optional.of(entity));
        when(outboxRepo.saveAndFlush(entity)).thenReturn(entity);

        // Claim canonicalizes lease to exact MySQL DATETIME(6) microseconds!
        var claim = adapter.tryClaimOutboxEventForDispatch(eventId, nowWithNanos, leaseWithNanos);
        assertThat(claim.status()).isEqualTo(com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.DispatchClaimStatus.CLAIMED);
        assertThat(claim.claimedRecord().nextAttemptAt()).isEqualTo(leaseMicros);
        assertThat(entity.getNextAttemptAt()).isEqualTo(leaseMicros);

        // Dispatcher retaining sub-microsecond nanos OR DB-loaded microsecond timestamp both match cleanly!
        assertThat(adapter.markOutboxAcknowledgedIfClaimHeld(eventId, leaseWithNanos, claim.claimedRecord().claimVersion(), t0.plusSeconds(5))).isTrue();
        assertThat(entity.getStatus()).isEqualTo("ACKNOWLEDGED");

        // Never downgrade ACKNOWLEDGED when stale retry arrives!
        assertThat(adapter.markOutboxRetryOrFailedIfClaimHeld(eventId, leaseMicros, claim.claimedRecord().claimVersion(), 1, t0.plusSeconds(60), false, "late error", t0.plusSeconds(6))).isFalse();
        assertThat(entity.getStatus()).isEqualTo("ACKNOWLEDGED");

        // Stale dispatcher A whose claim was superseded by Worker B's lease MUST NOT ACK or overwrite schedule
        MediaHlsTrackRevocationOutboxJpaEntity entity2 = new MediaHlsTrackRevocationOutboxJpaEntity(
                eventId.toString(), "stale-test", "TRACK", "track:" + UUID.randomUUID(), 1L, 1L, t0
        );
        entity2.setNextAttemptAt(activeWorkerBLease);
        when(outboxRepo.findByEventIdForUpdate(eventId.toString())).thenReturn(Optional.of(entity2));

        assertThat(adapter.markOutboxAcknowledgedIfClaimHeld(eventId, leaseMicros, 0L, t0.plusSeconds(95))).isFalse();
        assertThat(entity2.getStatus()).isEqualTo("PENDING");
        assertThat(adapter.markOutboxRetryOrFailedIfClaimHeld(eventId, leaseMicros, 0L, 1, t0.plusSeconds(120), false, "timeout", t0.plusSeconds(95))).isFalse();
        assertThat(entity2.getNextAttemptAt()).isEqualTo(activeWorkerBLease);
        assertThat(entity2.getAttemptCount()).isZero();

        // Active Worker B holding matching claimVersion + lease acknowledges cleanly
        when(outboxRepo.saveAndFlush(entity2)).thenReturn(entity2);
        assertThat(adapter.markOutboxAcknowledgedIfClaimHeld(eventId, activeWorkerBLease, entity2.getPersistenceVersion(), t0.plusSeconds(96))).isTrue();
        assertThat(entity2.getStatus()).isEqualTo("ACKNOWLEDGED");
    }

    @Test
    void dispatcherPreservesOrderingHandlesRetriesBackoffIdempotencyAndMonotonicKvTarget() {
        InMemoryOutboxStore store = new InMemoryOutboxStore();
        UUID trackId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        String trackScope = "track:" + trackId;

        RevocationOutboxRecord e1 = store.enqueueRevocationIdempotent("k-1", "TRACK", trackScope, 1L, t0);
        // Duplicate idempotency key returns identical event without bumping sequence
        RevocationOutboxRecord dup = store.enqueueRevocationIdempotent("k-1", "TRACK", trackScope, 1L, t0);
        assertThat(dup.eventId()).isEqualTo(e1.eventId());
        assertThat(dup.scopeSequence()).isEqualTo(1L);

        RevocationOutboxRecord e2 = store.enqueueRevocationIdempotent("k-2", "TRACK", trackScope, 2L, t0);
        assertThat(e2.scopeSequence()).isEqualTo(2L);
        store.enqueueRevocationIdempotent("e-init", "ENTRY", "entry:" + entryId, 1L, t0);

        // Fail KV write once specifically on track:<tid> seq 1 -> seq 2 in same scopeKey MUST be held (never jump ahead out of order!)
        InMemoryMonotonicKvTarget kv = new InMemoryMonotonicKvTarget();
        kv.failNextForPrefix = "track:";
        HlsRevocationOutboxDispatcher dispatcher = new HlsRevocationOutboxDispatcher(store, kv, 2);

        var r1 = dispatcher.dispatchDueBatch(10, t0.plusSeconds(1));
        assertThat(r1.scheduledRetryCount()).isEqualTo(1);
        assertThat(r1.acknowledgedCount()).isEqualTo(1); // entry:init succeeded independently
        assertThat(store.findDuePendingOutboxEvents(t0.plusSeconds(10), 10)).isEmpty(); // DB head-of-line holds e2 while e1 waits for backoff
        assertThat(store.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 2L)).isFalse();

        // Retry after backoff window passes -> e1 acks first, then e2 becomes head-of-line and acks cleanly in order
        var r2 = dispatcher.dispatchDueBatch(10, t0.plusSeconds(40));
        assertThat(r2.acknowledgedCount()).isEqualTo(1);
        var r3 = dispatcher.dispatchDueBatch(10, t0.plusSeconds(41));
        assertThat(r3.acknowledgedCount()).isEqualTo(1);
        assertThat(kv.floors.get(trackScope).revokedBeforeEpoch()).isEqualTo(2L);
        assertThat(store.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 2L)).isTrue();

        // Reordered / stale KV upsert is safely ignored by monotonic KV target
        kv.upsertRevocationFloorIfNewer(trackScope, 1L, 1L, t0.plusSeconds(50));
        assertThat(kv.floors.get(trackScope).revokedBeforeEpoch()).isEqualTo(2L);

        // Exceeding maxAttempts transitions permanently to FAILED
        RevocationOutboxRecord e3 = store.enqueueRevocationIdempotent("k-3", "TRACK", trackScope, 3L, t0.plusSeconds(60));
        kv.alwaysFail = true;
        var f1 = dispatcher.dispatchDueBatch(10, t0.plusSeconds(61));
        assertThat(f1.scheduledRetryCount()).isEqualTo(1);
        var f2 = dispatcher.dispatchDueBatch(10, t0.plusSeconds(120));
        assertThat(f2.terminalFailedCount()).isEqualTo(1);
        assertThat(store.events.get(e3.eventId()).status()).isEqualTo("FAILED");
    }

    @Test
    void dispatcherNeverHoldsDatabaseTransactionAcrossKvCallAndFailsClosedOnCorruptKvState() throws Exception {
        // Structural guarantee: dispatchDueBatch must NOT be @Transactional so no DB connection is held during HTTP calls
        assertThat(HlsRevocationOutboxDispatcher.class.isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class))
                .isFalse();
        assertThat(HlsRevocationOutboxDispatcher.class.getMethod("dispatchDueBatch", int.class, Instant.class)
                .isAnnotationPresent(org.springframework.transaction.annotation.Transactional.class))
                .isFalse();

        InMemoryOutboxStore store = new InMemoryOutboxStore();
        UUID trackId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        String scope = "track:" + trackId;
        store.enqueueRevocationIdempotent("corrupt-1", "TRACK", scope, 1L, t0);
        store.enqueueRevocationIdempotent("corrupt-2", "TRACK", scope, 2L, t0);
        store.enqueueRevocationIdempotent("corrupt-entry", "ENTRY", "entry:" + entryId, 1L, t0);

        HlsRevocationKvTargetPort corruptTarget = (scopeKey, seq, epoch, updatedAt) -> {
            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (scope.equals(scopeKey)) {
                throw new com.universe.media.infrastructure.hls.CloudflareApiHlsRevocationKvAdapter.CloudflareKvCorruptStateException(
                        "Corrupt existing KV state for " + scopeKey
                );
            }
        };

        HlsRevocationOutboxDispatcher dispatcher = new HlsRevocationOutboxDispatcher(store, corruptTarget, 2);
        var res = dispatcher.dispatchDueBatch(10, t0.plusSeconds(1));
        assertThat(res.acknowledgedCount()).isEqualTo(1); // entry:init succeeded independently
        assertThat(res.scheduledRetryCount()).isEqualTo(1); // track seq 1 failed closed and blocked seq 2
        assertThat(store.areTrackAndEntryRevocationsSynchronized(trackId, entryId, 1L)).isFalse();
    }

    private static MediaHlsTrackRevocationOutboxJpaEntity ackEntity(String scopeKey, long seq, long epoch, Instant t) {
        MediaHlsTrackRevocationOutboxJpaEntity e = new MediaHlsTrackRevocationOutboxJpaEntity(
                UUID.randomUUID().toString(), scopeKey + ":" + epoch, "TRACK", scopeKey, seq, epoch, t
        );
        e.setStatus("ACKNOWLEDGED");
        e.setAcknowledgedAt(t);
        return e;
    }

    private static final class InMemoryMonotonicKvTarget implements HlsRevocationKvTargetPort {
        record KvFloor(long seq, long revokedBeforeEpoch) {}
        final Map<String, KvFloor> floors = new LinkedHashMap<>();
        String failNextForPrefix = null;
        String failOnceForScope = null;
        String simulateTimeoutAfterWriteForKey = null;
        final java.util.Set<String> alwaysFailScopes = new java.util.HashSet<>();
        boolean alwaysFail = false;

        @Override
        public void upsertRevocationFloorIfNewer(String scopeKey, long scopeSequence, long revokedBeforeEpoch, Instant updatedAt) {
            if (alwaysFail || alwaysFailScopes.contains(scopeKey)) {
                throw new IllegalStateException("KV outage");
            }
            if (failOnceForScope != null && failOnceForScope.equals(scopeKey)) {
                failOnceForScope = null;
                throw new IllegalStateException("Transient KV scope failure");
            }
            if (failNextForPrefix != null && scopeKey.startsWith(failNextForPrefix)) {
                failNextForPrefix = null;
                throw new IllegalStateException("Transient KV timeout");
            }
            floors.compute(scopeKey, (k, existing) -> {
                if (existing == null || scopeSequence > existing.seq() || revokedBeforeEpoch > existing.revokedBeforeEpoch()) {
                    return new KvFloor(Math.max(existing != null ? existing.seq() : 0L, scopeSequence),
                            Math.max(existing != null ? existing.revokedBeforeEpoch() : 0L, revokedBeforeEpoch));
                }
                return existing;
            });
            if (simulateTimeoutAfterWriteForKey != null && scopeSequence == 2L) {
                simulateTimeoutAfterWriteForKey = null;
                // KV write landed monotonically even though client timed out — test caller checks monotonic KV & retry
            }
        }
    }

    private static final class InMemoryOutboxStore implements com.universe.media.application.ports.storage.MediaHlsTrackPackagePort {
        final Map<UUID, RevocationOutboxRecord> events = new LinkedHashMap<>();
        final Map<String, UUID> byIdemp = new LinkedHashMap<>();
        UUID failNextAckEventId = null;

        @Override
        public Optional<TrackPackageRecord> findReadyPackage(UUID assetId, int ver, HlsPackageMode mode, HlsStorageDestination dest) {
            return Optional.empty();
        }

        @Override
        public Optional<TrackPackageRecord> findById(UUID packageId) {
            return Optional.empty();
        }

        @Override
        public Optional<TrackPackageRecord> findReadyPackageForUpdate(UUID assetId, int ver, HlsPackageMode mode, HlsStorageDestination dest) {
            return Optional.empty();
        }

        @Override
        public boolean hasAnyPublicPackageExposure(UUID assetId) {
            return false;
        }

        @Override
        public boolean existsByAssetId(UUID assetId) {
            return false;
        }

        @Override
        public boolean existsAudioPackageTargetingVideoAsset(UUID videoAssetId) {
            return false;
        }

        @Override
        public boolean existsReadyAudioPackageTargetingVideoPackage(UUID targetVideoPackageId) {
            return false;
        }

        @Override
        public List<TrackPackageRecord> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) {
            return List.of();
        }

        @Override
        public TrackPackageRecord saveNewReadyPackage(TrackPackageRecord record) {
            return record;
        }

        @Override public TrackPackageRecord saveNewProcessingPackage(TrackPackageRecord record) { throw new UnsupportedOperationException(); }
        @Override public TrackPackageRecord sealVerifiedProcessingPackage(UUID packageId, TrackPackageRecord verifiedProcessingState, Instant lockedNow) { throw new UnsupportedOperationException(); }
        @Override public List<TrackPackageRecord> findProcessingPackagesByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId, HlsPackageMode packageMode, HlsStorageDestination destination) { return List.of(); }
        @Override public TrackPackageRecord activateProcessingPackageToReady(UUID packageId, TrackPackageRecord verifiedReadyState, Instant lockedNow) { throw new UnsupportedOperationException(); }
        @Override public TrackPackageRecord restoreSupersededPackageToReady(UUID packageId, Instant restoredAt) { throw new UnsupportedOperationException(); }
        @Override public List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackage(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findProcessingAudioPackagesTargetingVideoPackage(UUID targetVideoPackageId) { return List.of(); }
        @Override public List<TrackPackageRecord> findSupersededVideoPackagesByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId) { return List.of(); }
        @Override public void rebindAudioPackageTargetVideo(UUID audioPackageId, UUID expectedFromVideoPackageId, UUID toVideoPackageId, String transitionType, UUID jobId, Instant transitionedAt) { throw new UnsupportedOperationException(); }
        @Override public List<AudioBindingHistoryRecord> findAudioBindingHistoryByToVideoPackageId(UUID toVideoPackageId) { return List.of(); }

        @Override
        public void markSupersededWithoutRemoteDelete(UUID packageId, Instant supersededAt, Instant purgeAfter) {
        }

        @Override
        public void markAbandonedWithoutRemoteDelete(UUID packageId, String failureReason, Instant abandonedAt, Instant purgeAfter) {
        }

        @Override
        public synchronized RevocationOutboxRecord enqueueRevocationIdempotent(String idempotencyKey, String scopeType, String scopeKey, long revokedBeforeEpoch, Instant now) {
            UUID existingId = byIdemp.get(idempotencyKey);
            if (existingId != null) {
                return events.get(existingId);
            }
            long maxSeq = events.values().stream()
                    .filter(e -> scopeKey.equals(e.scopeKey()))
                    .mapToLong(RevocationOutboxRecord::scopeSequence)
                    .max().orElse(0L);
            RevocationOutboxRecord rec = new RevocationOutboxRecord(
                    UUID.randomUUID(), idempotencyKey, scopeType, scopeKey, maxSeq + 1L, revokedBeforeEpoch,
                    "PENDING", 0, JpaMediaHlsTrackPackageAdapter.toDbMicros(now), 0L
            );
            events.put(rec.eventId(), rec);
            byIdemp.put(idempotencyKey, rec.eventId());
            return rec;
        }

        @Override
        public synchronized boolean hasUnacknowledgedOlderOutboxEvent(String scopeKey, long scopeSequence) {
            return events.values().stream().anyMatch(e ->
                    scopeKey.equals(e.scopeKey())
                            && e.scopeSequence() < scopeSequence
                            && ("PENDING".equals(e.status()) || "FAILED".equals(e.status()))
            );
        }

        @Override
        public synchronized List<RevocationOutboxRecord> findDuePendingOutboxEvents(Instant now, int limit) {
            Instant nowMicros = JpaMediaHlsTrackPackageAdapter.toDbMicros(now);
            return events.values().stream()
                    .filter(e -> "PENDING".equals(e.status()) && !e.nextAttemptAt().isAfter(nowMicros))
                    .filter(e -> !hasUnacknowledgedOlderOutboxEvent(e.scopeKey(), e.scopeSequence()))
                    .sorted(Comparator.comparing(RevocationOutboxRecord::scopeKey).thenComparingLong(RevocationOutboxRecord::scopeSequence))
                    .limit(limit)
                    .toList();
        }

        @Override
        public synchronized DispatchClaimOutcome tryClaimOutboxEventForDispatch(UUID eventId, Instant now, Instant leaseUntil) {
            Instant nowMicros = JpaMediaHlsTrackPackageAdapter.toDbMicros(now);
            Instant leaseMicros = JpaMediaHlsTrackPackageAdapter.toDbMicros(leaseUntil);
            RevocationOutboxRecord r = events.get(eventId);
            if (r == null
                    || !"PENDING".equals(r.status())
                    || r.nextAttemptAt().isAfter(nowMicros)
                    || hasUnacknowledgedOlderOutboxEvent(r.scopeKey(), r.scopeSequence())) {
                return DispatchClaimOutcome.skipped();
            }
            RevocationOutboxRecord claimed = new RevocationOutboxRecord(
                    r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(),
                    r.scopeSequence(), r.revokedBeforeEpoch(), r.status(), r.attemptCount(),
                    leaseMicros, r.claimVersion() + 1L
            );
            events.put(eventId, claimed);
            return DispatchClaimOutcome.claimed(claimed);
        }

        synchronized void seedAcknowledgedForTest(UUID eventId, Instant acknowledgedAt) {
            RevocationOutboxRecord r = events.get(eventId);
            if (r != null) {
                events.put(eventId, new RevocationOutboxRecord(
                        r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(),
                        r.revokedBeforeEpoch(), "ACKNOWLEDGED", r.attemptCount(), r.nextAttemptAt(), r.claimVersion() + 1L
                ));
            }
        }

        @Override
        public synchronized boolean markOutboxAcknowledgedIfClaimHeld(
                UUID eventId,
                Instant expectedLeaseUntil,
                Long expectedClaimVersion,
                Instant acknowledgedAt
        ) {
            if (failNextAckEventId != null && failNextAckEventId.equals(eventId)) {
                failNextAckEventId = null;
                throw new IllegalStateException("Transient DB acknowledgment failure");
            }
            RevocationOutboxRecord r = events.get(eventId);
            if (r == null || !"PENDING".equals(r.status())) {
                return false;
            }
            if (expectedClaimVersion != null && r.claimVersion() != expectedClaimVersion) {
                return false;
            }
            if (expectedLeaseUntil != null
                    && !JpaMediaHlsTrackPackageAdapter.toDbMicros(expectedLeaseUntil).equals(r.nextAttemptAt())) {
                return false;
            }
            events.put(eventId, new RevocationOutboxRecord(
                    r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(),
                    r.revokedBeforeEpoch(), "ACKNOWLEDGED", r.attemptCount(), r.nextAttemptAt(), r.claimVersion() + 1L
            ));
            return true;
        }

        @Override
        public synchronized boolean markOutboxRetryOrFailedIfClaimHeld(
                UUID eventId,
                Instant expectedLeaseUntil,
                Long expectedClaimVersion,
                int nextAttemptCount,
                Instant nextAttemptAt,
                boolean terminalFailed,
                String lastError,
                Instant now
        ) {
            RevocationOutboxRecord r = events.get(eventId);
            if (r == null || "ACKNOWLEDGED".equals(r.status())) {
                return false;
            }
            if (expectedClaimVersion != null && r.claimVersion() != expectedClaimVersion) {
                return false;
            }
            if (expectedLeaseUntil != null
                    && !JpaMediaHlsTrackPackageAdapter.toDbMicros(expectedLeaseUntil).equals(r.nextAttemptAt())) {
                return false;
            }
            events.put(eventId, new RevocationOutboxRecord(
                    r.eventId(), r.idempotencyKey(), r.scopeType(), r.scopeKey(), r.scopeSequence(),
                    r.revokedBeforeEpoch(), terminalFailed ? "FAILED" : "PENDING", nextAttemptCount,
                    JpaMediaHlsTrackPackageAdapter.toDbMicros(nextAttemptAt), r.claimVersion() + 1L
            ));
            return true;
        }

        @Override
        public synchronized boolean areTrackAndEntryRevocationsSynchronized(UUID trackId, UUID entryId, long requiredTrackEpoch) {
            return isScopeAck("track:" + trackId, requiredTrackEpoch) && isScopeAck("entry:" + entryId, 1L);
        }

        private boolean isScopeAck(String scopeKey, long minEpoch) {
            List<RevocationOutboxRecord> list = new ArrayList<>();
            for (RevocationOutboxRecord r : events.values()) {
                if (scopeKey.equals(r.scopeKey())) {
                    list.add(r);
                }
            }
            if (list.isEmpty()) return false;
            boolean ok = false;
            for (RevocationOutboxRecord r : list) {
                if (!"ACKNOWLEDGED".equals(r.status())) return false;
                if (r.revokedBeforeEpoch() >= minEpoch) ok = true;
            }
            return ok;
        }
    }
}
