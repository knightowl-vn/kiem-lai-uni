package com.universe.identity.application.password;

import com.universe.identity.application.ports.PasswordResetTokenCleanupBatchResult;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.identity.domain.PasswordResetToken;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("CleanupPasswordResetTokensUseCase (AUTH-SEC02 / SEC-11)")
class CleanupPasswordResetTokensUseCaseTest {

    private static final Instant NOW = Instant.parse("2026-12-22T04:15:00Z");
    private static final Duration RETENTION = Duration.ofHours(24);
    private static final Instant CUTOFF = NOW.minus(RETENTION);

    @Test
    @DisplayName("deletes only expired, used, or revoked tokens strictly older than retention cutoff and never deletes active or boundary tokens")
    void deletesOnlyEligibleTokensStrictlyBeforeCutoff() {
        InMemoryTokenRepository repository = new InMemoryTokenRepository();
        UUID userId = UUID.randomUUID();

        // Eligible rows (strictly before cutoff = 2026-12-21T04:15:00Z)
        PasswordResetToken expiredOld = token(userId, CUTOFF.minusSeconds(3600), CUTOFF.minusSeconds(1), null, null);
        PasswordResetToken usedOld = token(userId, CUTOFF.minusSeconds(3600), NOW.plusSeconds(600), CUTOFF.minusSeconds(1), null);
        PasswordResetToken revokedOld = token(userId, CUTOFF.minusSeconds(3600), NOW.plusSeconds(600), null, CUTOFF.minusSeconds(1));

        // Protected rows (active, boundary == cutoff, or within retention grace window)
        PasswordResetToken activeValid = token(userId, NOW.minusSeconds(60), NOW.plusSeconds(840), null, null);
        PasswordResetToken expiredAtExactCutoff = token(userId, CUTOFF.minusSeconds(900), CUTOFF, null, null);
        PasswordResetToken expiredWithinRetention = token(userId, NOW.minusSeconds(1800), NOW.minusSeconds(900), null, null);
        PasswordResetToken usedAtExactCutoff = token(userId, CUTOFF.minusSeconds(900), NOW.plusSeconds(600), CUTOFF, null);
        PasswordResetToken usedWithinRetention = token(userId, NOW.minusSeconds(1800), NOW.plusSeconds(600), NOW.minusSeconds(60), null);
        PasswordResetToken revokedAtExactCutoff = token(userId, CUTOFF.minusSeconds(900), NOW.plusSeconds(600), null, CUTOFF);
        PasswordResetToken revokedWithinRetention = token(userId, NOW.minusSeconds(1800), NOW.plusSeconds(600), null, NOW.minusSeconds(30));

        repository.seed(
                expiredOld, usedOld, revokedOld,
                activeValid, expiredAtExactCutoff, expiredWithinRetention,
                usedAtExactCutoff, usedWithinRetention, revokedAtExactCutoff, revokedWithinRetention
        );

        CleanupPasswordResetTokensUseCase useCase = new CleanupPasswordResetTokensUseCase(() -> NOW, repository);

        PasswordResetTokenCleanupResult result = useCase.execute(RETENTION, 100, 10);

        assertThat(result.cutoff()).isEqualTo(CUTOFF);
        assertThat(result.batchesExecuted()).isEqualTo(1);
        assertThat(result.totalSelected()).isEqualTo(3);
        assertThat(result.totalDeleted()).isEqualTo(3);
        assertThat(result.reachedBatchCap()).isFalse();
        assertThat(result.interrupted()).isFalse();

        assertThat(repository.remainingIds()).containsExactlyInAnyOrder(
                activeValid.getId(),
                expiredAtExactCutoff.getId(),
                expiredWithinRetention.getId(),
                usedAtExactCutoff.getId(),
                usedWithinRetention.getId(),
                revokedAtExactCutoff.getId(),
                revokedWithinRetention.getId()
        );
    }

    @Test
    @DisplayName("bounds work per run using batchSize and maxBatchesPerRun and stops early once drained")
    void enforcesBatchAndMaxBatchBounds() {
        InMemoryTokenRepository repository = new InMemoryTokenRepository();
        UUID userId = UUID.randomUUID();
        for (int i = 0; i < 7; i++) {
            repository.seed(token(
                    userId,
                    CUTOFF.minusSeconds(3600 + i),
                    CUTOFF.minusSeconds(100 + i),
                    null,
                    null
            ));
        }

        CleanupPasswordResetTokensUseCase useCase = new CleanupPasswordResetTokensUseCase(() -> NOW, repository);

        // First run: cap at 2 batches of 2 => deletes 4 rows and reports reachedBatchCap=true
        PasswordResetTokenCleanupResult firstRun = useCase.execute(RETENTION, 2, 2);
        assertThat(firstRun.batchesExecuted()).isEqualTo(2);
        assertThat(firstRun.totalDeleted()).isEqualTo(4);
        assertThat(firstRun.reachedBatchCap()).isTrue();
        assertThat(repository.remainingIds()).hasSize(3);

        // Second run: 2 batches of 2 => deletes 2 then 1 (selectedCount=1 < batchSize=2) and stops early
        PasswordResetTokenCleanupResult secondRun = useCase.execute(RETENTION, 2, 10);
        assertThat(secondRun.batchesExecuted()).isEqualTo(2);
        assertThat(secondRun.totalDeleted()).isEqualTo(3);
        assertThat(secondRun.reachedBatchCap()).isFalse();
        assertThat(repository.remainingIds()).isEmpty();

        // Third run (repeated execution idempotency): 1 probe batch, 0 deleted
        PasswordResetTokenCleanupResult thirdRun = useCase.execute(RETENTION, 2, 10);
        assertThat(thirdRun.batchesExecuted()).isEqualTo(1);
        assertThat(thirdRun.totalSelected()).isZero();
        assertThat(thirdRun.totalDeleted()).isZero();
        assertThat(thirdRun.reachedBatchCap()).isFalse();
    }

    @Test
    @DisplayName("partial batch failure preserves committed earlier batches and succeeds on subsequent retry")
    void partialFailurePreservesCommittedBatchAndRetriesCleanly() {
        InMemoryTokenRepository delegate = new InMemoryTokenRepository();
        UUID userId = UUID.randomUUID();
        for (int i = 0; i < 5; i++) {
            delegate.seed(token(userId, CUTOFF.minusSeconds(2000 + i), CUTOFF.minusSeconds(500 + i), null, null));
        }

        AtomicInteger calls = new AtomicInteger();
        PasswordResetTokenRepositoryPort flakyPort = new PasswordResetTokenRepositoryPort() {
            @Override
            public Optional<PasswordResetToken> findActiveByTokenHash(String tokenHash) {
                return delegate.findActiveByTokenHash(tokenHash);
            }

            @Override
            public void save(PasswordResetToken token) {
                delegate.save(token);
            }

            @Override
            public void revokeAllActiveByUserId(UUID uid, Instant revokedAt) {
                delegate.revokeAllActiveByUserId(uid, revokedAt);
            }

            @Override
            public PasswordResetTokenCleanupBatchResult deleteExpiredOrInactiveBatch(Instant cutoff, int batchSize) {
                if (calls.incrementAndGet() == 2) {
                    throw new RuntimeException("Simulated MySQL query timeout on batch 2");
                }
                return delegate.deleteExpiredOrInactiveBatch(cutoff, batchSize);
            }
        };

        CleanupPasswordResetTokensUseCase useCase = new CleanupPasswordResetTokensUseCase(() -> NOW, flakyPort);

        assertThatThrownBy(() -> useCase.execute(RETENTION, 2, 5))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Simulated MySQL query timeout");

        // Batch 1 committed 2 deletes; 3 rows remain for next retry
        assertThat(delegate.remainingIds()).hasSize(3);

        // Retry completes remaining 3 rows cleanly
        PasswordResetTokenCleanupResult retryResult = useCase.execute(RETENTION, 2, 5);
        assertThat(retryResult.totalDeleted()).isEqualTo(3);
        assertThat(delegate.remainingIds()).isEmpty();
    }

    @Test
    @DisplayName("interruption between batches stops safely without starting extra DB work and preserves interrupt status")
    void interruptionStopsCleanlyBetweenBatches() {
        InMemoryTokenRepository delegate = new InMemoryTokenRepository();
        UUID userId = UUID.randomUUID();
        for (int i = 0; i < 6; i++) {
            delegate.seed(token(userId, CUTOFF.minusSeconds(2000 + i), CUTOFF.minusSeconds(500 + i), null, null));
        }

        PasswordResetTokenRepositoryPort interruptingPort = new PasswordResetTokenRepositoryPort() {
            @Override
            public Optional<PasswordResetToken> findActiveByTokenHash(String tokenHash) {
                return delegate.findActiveByTokenHash(tokenHash);
            }

            @Override
            public void save(PasswordResetToken token) {
                delegate.save(token);
            }

            @Override
            public void revokeAllActiveByUserId(UUID uid, Instant revokedAt) {
                delegate.revokeAllActiveByUserId(uid, revokedAt);
            }

            @Override
            public PasswordResetTokenCleanupBatchResult deleteExpiredOrInactiveBatch(Instant cutoff, int batchSize) {
                PasswordResetTokenCleanupBatchResult batchResult = delegate.deleteExpiredOrInactiveBatch(cutoff, batchSize);
                Thread.currentThread().interrupt();
                return batchResult;
            }
        };

        CleanupPasswordResetTokensUseCase useCase = new CleanupPasswordResetTokensUseCase(() -> NOW, interruptingPort);
        try {
            PasswordResetTokenCleanupResult result = useCase.execute(RETENTION, 2, 5);
            assertThat(result.batchesExecuted()).isEqualTo(1);
            assertThat(result.totalDeleted()).isEqualTo(2);
            assertThat(result.interrupted()).isTrue();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(delegate.remainingIds()).hasSize(4);
        } finally {
            Thread.interrupted(); // clear interrupt flag for JUnit runner thread
        }
    }

    @Test
    @DisplayName("concurrent cleanup racing with token verification and new token issuance never deletes active or newly revoked tokens")
    void concurrentCleanupRacingWithVerificationAndIssuance() throws Exception {
        InMemoryTokenRepository repository = new InMemoryTokenRepository();
        UUID userId = UUID.randomUUID();
        for (int i = 0; i < 20; i++) {
            repository.seed(token(userId, CUTOFF.minusSeconds(5000 + i), CUTOFF.minusSeconds(100 + i), null, null));
        }
        PasswordResetToken activeToken = token(userId, NOW.minusSeconds(30), NOW.plusSeconds(870), null, null);
        repository.seed(activeToken);

        CleanupPasswordResetTokensUseCase useCase = new CleanupPasswordResetTokensUseCase(() -> NOW, repository);
        CountDownLatch ready = new CountDownLatch(3);
        CountDownLatch go = new CountDownLatch(1);
        AtomicReference<UUID> newlyIssuedId = new AtomicReference<>();
        AtomicBoolean activeObservedDuringCleanup = new AtomicBoolean(false);

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<PasswordResetTokenCleanupResult> cleanupFuture = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                return useCase.execute(RETENTION, 5, 10);
            });
            Future<Boolean> verifyFuture = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                boolean active = repository.isTokenActive(activeToken.getId(), NOW);
                activeObservedDuringCleanup.set(active);
                return active;
            });
            Future<UUID> issueFuture = pool.submit(() -> {
                ready.countDown();
                go.await(5, TimeUnit.SECONDS);
                repository.revokeAllActiveByUserId(userId, NOW);
                PasswordResetToken fresh = token(userId, NOW, NOW.plusSeconds(900), null, null);
                repository.create(fresh);
                newlyIssuedId.set(fresh.getId());
                return fresh.getId();
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();

            PasswordResetTokenCleanupResult cleanupResult = cleanupFuture.get(5, TimeUnit.SECONDS);
            assertThat(cleanupResult.totalDeleted()).isEqualTo(20);
            assertThat(verifyFuture.get(5, TimeUnit.SECONDS)).isNotNull();
            UUID issued = issueFuture.get(5, TimeUnit.SECONDS);
            assertThat(issued).isEqualTo(newlyIssuedId.get());

            // Both the newly issued active token AND the freshly revoked previous token (within 24h retention) remain intact
            assertThat(repository.remainingIds()).containsExactlyInAnyOrder(activeToken.getId(), issued);
            assertThat(repository.isTokenActive(issued, NOW)).isTrue();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("rejects unsafe retention, batchSize, or maxBatchesPerRun configuration")
    void validatesInputBounds() {
        InMemoryTokenRepository repository = new InMemoryTokenRepository();
        ClockPort clock = () -> NOW;
        CleanupPasswordResetTokensUseCase useCase = new CleanupPasswordResetTokensUseCase(clock, repository);

        assertThatThrownBy(() -> useCase.execute(Duration.ZERO, 100, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> useCase.execute(Duration.ofMinutes(30), 100, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> useCase.execute(RETENTION, 0, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> useCase.execute(RETENTION, 1001, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> useCase.execute(RETENTION, 100, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> useCase.execute(RETENTION, 100, 101))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static PasswordResetToken token(
            UUID userId,
            Instant createdAt,
            Instant expiresAt,
            Instant usedAt,
            Instant revokedAt
    ) {
        UUID id = UUID.randomUUID();
        String hash = String.format("%064x", id.getMostSignificantBits() ^ id.getLeastSignificantBits()).replace('-', 'a');
        if (hash.length() > 64) {
            hash = hash.substring(0, 64);
        }
        return new PasswordResetToken(id, userId, hash, expiresAt, createdAt, "127.0.0.1", "TestAgent", usedAt, revokedAt);
    }

    private static final class InMemoryTokenRepository implements PasswordResetTokenRepositoryPort {
        private final Map<UUID, PasswordResetToken> store = new ConcurrentHashMap<>();

        void seed(PasswordResetToken... tokens) {
            for (PasswordResetToken t : tokens) {
                store.put(t.getId(), t);
            }
        }

        List<UUID> remainingIds() {
            return new ArrayList<>(store.keySet());
        }

        @Override
        public Optional<PasswordResetToken> findActiveByTokenHash(String tokenHash) {
            return store.values().stream()
                    .filter(t -> t.getTokenHash().equals(tokenHash) && t.isUsable(NOW))
                    .findFirst();
        }

        @Override
        public void save(PasswordResetToken token) {
            store.put(token.getId(), token);
        }

        @Override
        public boolean isTokenActive(UUID tokenId, Instant now) {
            PasswordResetToken token = store.get(tokenId);
            return token != null && token.isUsable(now);
        }

        @Override
        public void revokeAllActiveByUserId(UUID userId, Instant revokedAt) {
            store.values().stream()
                    .filter(t -> t.getUserId().equals(userId) && t.isUsable(revokedAt))
                    .forEach(t -> t.revoke(revokedAt));
        }

        @Override
        public synchronized PasswordResetTokenCleanupBatchResult deleteExpiredOrInactiveBatch(Instant cutoff, int batchSize) {
            List<PasswordResetToken> eligible = store.values().stream()
                    .filter(t -> isEligible(t, cutoff))
                    .sorted(Comparator.comparing(PasswordResetToken::getCreatedAt)
                            .thenComparing(t -> t.getId().toString()))
                    .limit(batchSize)
                    .toList();

            int deleted = 0;
            for (PasswordResetToken candidate : eligible) {
                PasswordResetToken current = store.get(candidate.getId());
                if (current != null && isEligible(current, cutoff) && store.remove(candidate.getId()) != null) {
                    deleted++;
                }
            }
            return new PasswordResetTokenCleanupBatchResult(eligible.size(), deleted);
        }

        private static boolean isEligible(PasswordResetToken token, Instant cutoff) {
            return token.getExpiresAt().isBefore(cutoff)
                    || (token.getUsedAt() != null && token.getUsedAt().isBefore(cutoff))
                    || (token.getRevokedAt() != null && token.getRevokedAt().isBefore(cutoff));
        }
    }
}
