package com.universe.homepage.application.usecase;

import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.util.Objects;

/**
 * Public Homepage read use case backed by the generation-fenced Caffeine snapshot cache.
 *
 * <p>Warm cache hits execute 0 homepage SQL queries and open 0 database transactions.
 */
@Service
public class GetActivePublishedHomepageSnapshotUseCase implements PublicHomepageReadContract {

    private static final Logger log = LoggerFactory.getLogger(GetActivePublishedHomepageSnapshotUseCase.class);

    private final PublicHomepageSnapshotCachePort cachePort;
    private final HomepagePublishedSnapshotLoader snapshotLoader;
    private final boolean startupHydrationEnabled;

    public GetActivePublishedHomepageSnapshotUseCase(
            PublicHomepageSnapshotCachePort cachePort,
            HomepagePublishedSnapshotLoader snapshotLoader
    ) {
        this(cachePort, snapshotLoader, true);
    }

    @Autowired
    public GetActivePublishedHomepageSnapshotUseCase(
            PublicHomepageSnapshotCachePort cachePort,
            HomepagePublishedSnapshotLoader snapshotLoader,
            @Value("${homepage.cache.startup-hydration.enabled:true}") boolean startupHydrationEnabled
    ) {
        this.cachePort = Objects.requireNonNull(cachePort, "cachePort must not be null");
        this.snapshotLoader = Objects.requireNonNull(snapshotLoader, "snapshotLoader must not be null");
        this.startupHydrationEnabled = startupHydrationEnabled;
    }

    @Override
    public PublicHomepageSnapshotDTO getActivePublishedSnapshot() {
        try {
            return cachePort.getOrLoad(snapshotLoader::loadPublishedFromDatabase);
        } catch (RuntimeException ex) {
            log.warn("Homepage snapshot read failed with no valid lastKnownGood; falling back to built-in HOME04 defaults: {}",
                    ex.getMessage());
            return PublicHomepageSnapshotMapper.builtInDefaultsSnapshot();
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void hydrateOnStartup() {
        if (!startupHydrationEnabled) {
            return;
        }
        long gen = cachePort.currentGeneration();
        try {
            cachePort.refreshIfGenerationMatches(gen, snapshotLoader::loadPublishedFromDatabase);
        } catch (RuntimeException ex) {
            log.warn("Non-fatal startup hydration failure for homepage cache: {}", ex.getMessage());
        }
    }
}
