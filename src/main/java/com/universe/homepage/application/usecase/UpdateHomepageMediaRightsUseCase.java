package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.UpdateHomepageMediaRightsCommand;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.shared.time.ClockPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Objects;

/**
 * Updates explicit public usage-rights clearance for a Media asset used by Homepage.
 *
 * <p>When rights are revoked or downgraded away from {@link HomepageRightsStatus#PUBLIC_RIGHTS_APPROVED},
 * clears BOTH active cache AND {@code lastKnownGood} on {@code AFTER_COMMIT} so revoked media
 * can never be served from fallback cache.
 */
@Service
public class UpdateHomepageMediaRightsUseCase {

    private final HomepageMediaRightsRepositoryPort rightsRepository;
    private final PublicHomepageSnapshotCachePort cachePort;
    private final ClockPort clock;

    public UpdateHomepageMediaRightsUseCase(
            HomepageMediaRightsRepositoryPort rightsRepository,
            PublicHomepageSnapshotCachePort cachePort,
            ClockPort clock
    ) {
        this.rightsRepository = Objects.requireNonNull(rightsRepository, "rightsRepository must not be null");
        this.cachePort = Objects.requireNonNull(cachePort, "cachePort must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public void execute(UpdateHomepageMediaRightsCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(command.mediaAssetId(), "mediaAssetId must not be null");
        Objects.requireNonNull(command.rightsStatus(), "rightsStatus must not be null");

        rightsRepository.upsertRights(
                command.mediaAssetId(),
                command.rightsStatus(),
                command.rightsNote(),
                clock.now(),
                command.actorUserId()
        );

        if (command.rightsStatus() != HomepageRightsStatus.PUBLIC_RIGHTS_APPROVED) {
            Runnable revokeCache = cachePort::invalidateIncludingLastKnownGood;
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        revokeCache.run();
                    }
                });
            } else {
                revokeCache.run();
            }
        }
    }
}
