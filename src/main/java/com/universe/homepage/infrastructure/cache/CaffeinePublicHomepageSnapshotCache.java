package com.universe.homepage.infrastructure.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Generation-fenced, single-flight Caffeine cache for the active published Homepage snapshot (ADM-F06).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>0 homepage SQL queries on warm cache hits.</li>
 *   <li>Strict generation fencing on BOTH cache insertion AND caller return: an in-flight load started under
 *       generation G1 is neither installed nor returned after generation advances to G2; callers re-evaluate
 *       under G2 (bounded retries, failing safely to built-in HOME04 defaults under sustained churn).</li>
 *   <li>Revocation-safe {@code lastKnownGood} fallback: explicitly cleared both on
 *       {@link #invalidateIncludingLastKnownGood()} AND whenever a successful load transitions to built-in
 *       safe defaults (e.g., no published config or revoked/ineligible media), ensuring ineligible snapshots
 *       can never reappear during a subsequent transient DB outage.</li>
 * </ul>
 */
@Component
public class CaffeinePublicHomepageSnapshotCache implements PublicHomepageSnapshotCachePort {

    private static final Logger log = LoggerFactory.getLogger(CaffeinePublicHomepageSnapshotCache.class);
    private static final String CANONICAL_KEY = "HOMEPAGE_PUBLISHED_SNAPSHOT";
    private static final int MAX_GENERATION_RETRIES = 4;

    private final AtomicLong generation = new AtomicLong(0L);
    private final AtomicReference<InFlightLoad> inFlightLoad = new AtomicReference<>();
    private final AtomicReference<VersionedSnapshot> lastKnownGood = new AtomicReference<>();
    private final Object populationLock = new Object();
    private final Cache<String, VersionedSnapshot> dataCache;

    public CaffeinePublicHomepageSnapshotCache(
            @Value("${homepage.cache.ttl:5m}") Duration ttl
    ) {
        Duration effectiveTtl = (ttl == null || ttl.isNegative() || ttl.isZero())
                ? Duration.ofMinutes(5)
                : ttl;
        this.dataCache = Caffeine.newBuilder()
                .maximumSize(1)
                .expireAfterWrite(effectiveTtl)
                .build();
    }

    @Override
    public PublicHomepageSnapshotDTO getOrLoad(Supplier<PublicHomepageSnapshotDTO> loader) {
        Objects.requireNonNull(loader, "loader must not be null");

        int generationRetries = 0;
        while (generationRetries < MAX_GENERATION_RETRIES) {
            long requestedGeneration = generation.get();

            VersionedSnapshot cached = dataCache.getIfPresent(CANONICAL_KEY);
            if (cached != null && cached.generation() == requestedGeneration) {
                return cached.snapshot();
            }

            InFlightLoad observed = inFlightLoad.get();
            if (observed != null && observed.generation() == requestedGeneration) {
                LoadOutcome awaited = awaitOutcome(observed.result(), requestedGeneration);
                if (!awaited.staleGeneration()) {
                    return awaited.snapshot();
                }
                generationRetries++;
                continue;
            }

            InFlightLoad newLoad = new InFlightLoad(requestedGeneration, new CompletableFuture<>());
            if (!inFlightLoad.compareAndSet(observed, newLoad)) {
                continue;
            }

            try {
                VersionedSnapshot cachedAfterCas = dataCache.getIfPresent(CANONICAL_KEY);
                if (cachedAfterCas != null && cachedAfterCas.generation() == requestedGeneration) {
                    newLoad.result().complete(LoadOutcome.accepted(cachedAfterCas.snapshot()));
                    return cachedAfterCas.snapshot();
                }

                PublicHomepageSnapshotDTO loaded = Objects.requireNonNull(
                        loader.get(),
                        "Homepage snapshot loader must not return null"
                );

                boolean accepted;
                synchronized (populationLock) {
                    if (generation.get() == requestedGeneration) {
                        VersionedSnapshot entry = new VersionedSnapshot(requestedGeneration, loaded);
                        dataCache.put(CANONICAL_KEY, entry);
                        if (loaded.usingBuiltInDefaults()) {
                            // ADM-F06: Safe-default transition clears stale lastKnownGood so a subsequent
                            // DB outage can never reintroduce a superseded or ineligible snapshot.
                            lastKnownGood.set(null);
                        } else {
                            lastKnownGood.set(entry);
                        }
                        accepted = true;
                    } else {
                        accepted = false;
                    }
                }

                if (accepted) {
                    newLoad.result().complete(LoadOutcome.accepted(loaded));
                    return loaded;
                }

                // Generation advanced while loader was in flight: neither install nor return stale G1 snapshot!
                newLoad.result().complete(LoadOutcome.stale());
                generationRetries++;
            } catch (RuntimeException failure) {
                VersionedSnapshot validLkg = null;
                boolean generationChanged = false;
                synchronized (populationLock) {
                    if (generation.get() != requestedGeneration) {
                        generationChanged = true;
                    } else {
                        validLkg = lastKnownGood.get();
                    }
                }
                if (generationChanged) {
                    newLoad.result().complete(LoadOutcome.stale());
                    generationRetries++;
                    continue;
                }
                if (validLkg != null) {
                    log.warn("Homepage snapshot load failed; serving valid lastKnownGood revision {}: {}",
                            validLkg.snapshot().revisionNumber(), failure.getMessage());
                    newLoad.result().complete(LoadOutcome.accepted(validLkg.snapshot()));
                    return validLkg.snapshot();
                }
                newLoad.result().completeExceptionally(failure);
                throw failure;
            } catch (Error err) {
                newLoad.result().completeExceptionally(err);
                throw err;
            } finally {
                inFlightLoad.compareAndSet(newLoad, null);
            }
        }

        // Bounded retry limit reached under sustained concurrent invalidation churn -> safe built-in defaults
        log.warn("Homepage snapshot cache exceeded {} generation retries; returning built-in safe defaults.",
                MAX_GENERATION_RETRIES);
        return PublicHomepageSnapshotMapper.builtInDefaultsSnapshot();
    }

    @Override
    public void invalidateAndAdvanceGeneration() {
        synchronized (populationLock) {
            generation.incrementAndGet();
            dataCache.invalidate(CANONICAL_KEY);
        }
    }

    @Override
    public void invalidateIncludingLastKnownGood() {
        synchronized (populationLock) {
            generation.incrementAndGet();
            dataCache.invalidate(CANONICAL_KEY);
            lastKnownGood.set(null);
        }
    }

    @Override
    public void refreshIfGenerationMatches(long expectedGeneration, Supplier<PublicHomepageSnapshotDTO> loader) {
        Objects.requireNonNull(loader, "loader must not be null");
        if (generation.get() != expectedGeneration) {
            return;
        }
        try {
            PublicHomepageSnapshotDTO loaded = Objects.requireNonNull(
                    loader.get(),
                    "Homepage snapshot loader must not return null"
            );
            synchronized (populationLock) {
                if (generation.get() == expectedGeneration) {
                    VersionedSnapshot entry = new VersionedSnapshot(expectedGeneration, loaded);
                    dataCache.put(CANONICAL_KEY, entry);
                    if (loaded.usingBuiltInDefaults()) {
                        lastKnownGood.set(null);
                    } else {
                        lastKnownGood.set(entry);
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.warn("Proactive homepage cache refresh failed for generation {}: {}", expectedGeneration, ex.getMessage());
        }
    }

    @Override
    public long currentGeneration() {
        return generation.get();
    }

    private LoadOutcome awaitOutcome(CompletableFuture<LoadOutcome> future, long requestedGeneration) {
        try {
            LoadOutcome outcome = future.join();
            if (!outcome.staleGeneration() && generation.get() != requestedGeneration) {
                // Generation advanced before caller observed result; re-evaluate under new generation
                return LoadOutcome.stale();
            }
            return outcome;
        } catch (CompletionException ex) {
            if (generation.get() != requestedGeneration) {
                return LoadOutcome.stale();
            }
            VersionedSnapshot lkg = lastKnownGood.get();
            if (lkg != null) {
                return LoadOutcome.accepted(lkg.snapshot());
            }
            if (ex.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (ex.getCause() instanceof Error err) {
                throw err;
            }
            throw ex;
        }
    }

    private record LoadOutcome(boolean staleGeneration, PublicHomepageSnapshotDTO snapshot) {
        static LoadOutcome accepted(PublicHomepageSnapshotDTO snapshot) {
            return new LoadOutcome(false, Objects.requireNonNull(snapshot, "snapshot must not be null"));
        }

        static LoadOutcome stale() {
            return new LoadOutcome(true, null);
        }
    }

    private record VersionedSnapshot(long generation, PublicHomepageSnapshotDTO snapshot) {
        VersionedSnapshot {
            Objects.requireNonNull(snapshot, "snapshot must not be null");
        }
    }

    private record InFlightLoad(long generation, CompletableFuture<LoadOutcome> result) {}
}
