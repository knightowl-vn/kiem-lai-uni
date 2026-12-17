package com.universe.homepage.infrastructure.cache;

import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.application.usecase.GetActivePublishedHomepageSnapshotUseCase;
import com.universe.homepage.application.usecase.HomepagePublishedSnapshotLoader;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * ADM-F06 deterministic concurrency & revocation safety tests for {@link CaffeinePublicHomepageSnapshotCache}.
 * Uses explicit {@link CountDownLatch} synchronization (zero sleep-based flakiness).
 */
class HomepageCacheGenerationAndRevocationConcurrencyTest {

    @Test
    void inFlightLoadInvalidatedBeforeCompletionIsNeitherInstalledNorReturnedToLeaderOrFollower() throws Exception {
        CaffeinePublicHomepageSnapshotCache cache = new CaffeinePublicHomepageSnapshotCache(Duration.ofMinutes(5));
        PublicHomepageSnapshotDTO staleRev1 = snapshotForRev(1);
        PublicHomepageSnapshotDTO freshRev2 = snapshotForRev(2);

        CountDownLatch g1LoaderEntered = new CountDownLatch(1);
        CountDownLatch allowG1LoaderFinish = new CountDownLatch(1);
        AtomicInteger callCount = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<PublicHomepageSnapshotDTO> leaderFuture = pool.submit(() -> cache.getOrLoad(() -> {
                int n = callCount.incrementAndGet();
                if (n == 1) {
                    g1LoaderEntered.countDown();
                    awaitLatch(allowG1LoaderFinish);
                    return staleRev1;
                }
                return freshRev2;
            }));

            assertThat(g1LoaderEntered.await(5, TimeUnit.SECONDS)).isTrue();

            // Start a second concurrent caller that joins the G1 in-flight single-flight future
            Future<PublicHomepageSnapshotDTO> followerFuture = pool.submit(() -> cache.getOrLoad(() -> {
                int n = callCount.incrementAndGet();
                return n == 1 ? staleRev1 : freshRev2;
            }));

            // Invalidate generation (G1 -> G2) WHILE G1 loader is still in flight
            cache.invalidateIncludingLastKnownGood();

            // Release G1 loader
            allowG1LoaderFinish.countDown();

            PublicHomepageSnapshotDTO leaderResult = leaderFuture.get(5, TimeUnit.SECONDS);
            PublicHomepageSnapshotDTO followerResult = followerFuture.get(5, TimeUnit.SECONDS);

            // Neither leader nor follower may receive staleRev1; both observe freshRev2!
            assertThat(leaderResult.revisionNumber()).isEqualTo(2);
            assertThat(followerResult.revisionNumber()).isEqualTo(2);

            // Warm cache now holds freshRev2 with 0 further loader calls
            int loadsAfterConvergence = callCount.get();
            assertThat(cache.getOrLoad(() -> snapshotForRev(999)).revisionNumber()).isEqualTo(2);
            assertThat(callCount.get()).isEqualTo(loadsAfterConvergence);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void safeDefaultTransitionClearsLastKnownGoodSoSubsequentDbFailureNeverServesOldPublishedSnapshot() {
        CaffeinePublicHomepageSnapshotCache cache = new CaffeinePublicHomepageSnapshotCache(Duration.ofMinutes(5));
        HomepagePublishedSnapshotLoader loader = mock(HomepagePublishedSnapshotLoader.class);
        GetActivePublishedHomepageSnapshotUseCase useCase = new GetActivePublishedHomepageSnapshotUseCase(cache, loader);

        // 1. Load valid published revision #1 -> populates both active cache and lastKnownGood
        when(loader.loadPublishedFromDatabase()).thenReturn(snapshotForRev(1));
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(1);

        // 2. Generation invalidated; next load succeeds with safe built-in defaults (e.g. media became ineligible)
        cache.invalidateAndAdvanceGeneration();
        when(loader.loadPublishedFromDatabase()).thenReturn(PublicHomepageSnapshotMapper.builtInDefaultsSnapshot());
        PublicHomepageSnapshotDTO defaultResult = useCase.getActivePublishedSnapshot();
        assertThat(defaultResult.usingBuiltInDefaults()).isTrue();
        assertThat(defaultResult.revisionNumber()).isEqualTo(0);

        // 3. Subsequent invalidation + transient DB outage MUST NOT resurrect old revision #1 from lastKnownGood!
        cache.invalidateAndAdvanceGeneration();
        when(loader.loadPublishedFromDatabase()).thenThrow(new RuntimeException("DB connection timeout"));
        PublicHomepageSnapshotDTO afterOutage = useCase.getActivePublishedSnapshot();
        assertThat(afterOutage.usingBuiltInDefaults()).isTrue();
        assertThat(afterOutage.revisionNumber()).isEqualTo(0);
    }

    @Test
    void concurrentColdLoadsAreBoundedBySingleFlight() throws Exception {
        CaffeinePublicHomepageSnapshotCache cache = new CaffeinePublicHomepageSnapshotCache(Duration.ofMinutes(5));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger(0);

        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            Future<PublicHomepageSnapshotDTO> f1 = pool.submit(() -> cache.getOrLoad(() -> {
                loads.incrementAndGet();
                entered.countDown();
                awaitLatch(release);
                return snapshotForRev(7);
            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            Future<PublicHomepageSnapshotDTO> f2 = pool.submit(() -> cache.getOrLoad(() -> {
                loads.incrementAndGet();
                return snapshotForRev(7);
            }));
            Future<PublicHomepageSnapshotDTO> f3 = pool.submit(() -> cache.getOrLoad(() -> {
                loads.incrementAndGet();
                return snapshotForRev(7);
            }));

            release.countDown();
            assertThat(f1.get(5, TimeUnit.SECONDS).revisionNumber()).isEqualTo(7);
            assertThat(f2.get(5, TimeUnit.SECONDS).revisionNumber()).isEqualTo(7);
            assertThat(f3.get(5, TimeUnit.SECONDS).revisionNumber()).isEqualTo(7);
            assertThat(loads.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void boundedLastKnownGoodServesWithinWindowNeverExtendsOnReadAndExpiresToBuiltInDefaults() {
        Instant t0 = Instant.parse("2026-12-16T08:00:00Z");
        AtomicReference<Instant> now = new AtomicReference<>(t0);
        CaffeinePublicHomepageSnapshotCache cache = new CaffeinePublicHomepageSnapshotCache(
                Duration.ofMinutes(5),
                Duration.ofMinutes(10),
                now::get
        );
        HomepagePublishedSnapshotLoader loader = mock(HomepagePublishedSnapshotLoader.class);
        AtomicInteger loaderCalls = new AtomicInteger(0);
        when(loader.loadPublishedFromDatabase()).thenAnswer(inv -> {
            loaderCalls.incrementAndGet();
            return snapshotForRev(4);
        });

        GetActivePublishedHomepageSnapshotUseCase useCase = new GetActivePublishedHomepageSnapshotUseCase(cache, loader);

        // 1. Cold load at t0 -> populates cache + lastKnownGood(validatedAt = t0)
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(4);
        assertThat(loaderCalls.get()).isEqualTo(1);

        // 2. Warm reads within active TTL (t0 + 2m) execute 0 DB loads
        now.set(t0.plus(Duration.ofMinutes(2)));
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(4);
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(4);
        assertThat(loaderCalls.get()).isEqualTo(1);

        // 3. Active TTL expires at t0 + 6m; DB outage starts -> serves bounded lastKnownGood within 10m window
        now.set(t0.plus(Duration.ofMinutes(6)));
        when(loader.loadPublishedFromDatabase()).thenThrow(new RuntimeException("DB outage"));
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(4);

        // 4. Repeated fallback reads at t0 + 8m and t0 + 9m30s DO NOT extend lastKnownGood lifetime!
        now.set(t0.plus(Duration.ofMinutes(8)));
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(4);
        now.set(t0.plus(Duration.ofMinutes(9)).plusSeconds(30));
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(4);

        // 5. At t0 + 10m00s, age since authoritative validatedAt == 10m >= maxAge -> EXPIRED -> safe built-in defaults!
        now.set(t0.plus(Duration.ofMinutes(10)));
        PublicHomepageSnapshotDTO expiredFallback = useCase.getActivePublishedSnapshot();
        assertThat(expiredFallback.usingBuiltInDefaults()).isTrue();
        assertThat(expiredFallback.revisionNumber()).isEqualTo(0);

        // 6. Even if clock stayed at boundary or moved forward, expired lastKnownGood was cleared and stays safe defaults
        now.set(t0.plus(Duration.ofMinutes(11)));
        assertThat(useCase.getActivePublishedSnapshot().usingBuiltInDefaults()).isTrue();
    }

    @Test
    void localRevocationImmediatelyClearsBoundedLastKnownGoodEvenInsideFreshnessWindow() {
        Instant t0 = Instant.parse("2026-12-16T08:00:00Z");
        AtomicReference<Instant> now = new AtomicReference<>(t0);
        CaffeinePublicHomepageSnapshotCache cache = new CaffeinePublicHomepageSnapshotCache(
                Duration.ofMinutes(5),
                Duration.ofMinutes(10),
                now::get
        );
        HomepagePublishedSnapshotLoader loader = mock(HomepagePublishedSnapshotLoader.class);
        when(loader.loadPublishedFromDatabase()).thenReturn(snapshotForRev(9));

        GetActivePublishedHomepageSnapshotUseCase useCase = new GetActivePublishedHomepageSnapshotUseCase(cache, loader);
        assertThat(useCase.getActivePublishedSnapshot().revisionNumber()).isEqualTo(9);

        // Revoke at t0 + 1m (well inside 10m LKG window), then DB fails -> MUST NOT serve rev 9!
        now.set(t0.plus(Duration.ofMinutes(1)));
        cache.invalidateIncludingLastKnownGood();
        when(loader.loadPublishedFromDatabase()).thenThrow(new RuntimeException("DB unavailable after revoke"));

        PublicHomepageSnapshotDTO afterRevoke = useCase.getActivePublishedSnapshot();
        assertThat(afterRevoke.usingBuiltInDefaults()).isTrue();
        assertThat(afterRevoke.revisionNumber()).isEqualTo(0);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for latch");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static PublicHomepageSnapshotDTO snapshotForRev(int revNumber) {
        PublicHomepageSnapshotDTO def = PublicHomepageSnapshotMapper.builtInDefaultsSnapshot();
        return new PublicHomepageSnapshotDTO(
                UUID.randomUUID(), revNumber, false,
                def.hero(), def.novel(), def.screen(), def.wiki(), def.community(), def.footer()
        );
    }
}
