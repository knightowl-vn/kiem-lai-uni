package com.universe.homepage.application.ports;

import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageRevision;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface HomepageConfigurationRepositoryPort {

    int RETAINED_SUPERSEDED_WINDOW = 10;

    Optional<HomepageConfigState> findState();

    Optional<HomepageConfigState> findStateForUpdate();

    HomepageConfigState saveState(HomepageConfigState state);

    Optional<HomepageRevision> findRevisionById(UUID revisionId);

    int findMaxRevisionNumber();

    HomepageRevision saveRevision(HomepageRevision revision);

    void replaceRevisionAssetRefs(UUID revisionId, List<HomepageAssetVersionRef> refs);

    /**
     * Returns published + retained superseded revisions ordered by revisionNumber DESC (bounded).
     */
    List<HomepageRevision> findPublishedAndRetainedHistory(int maxEntries);

    /**
     * Returns revision IDs of protected revisions (DRAFT, PUBLISHED, and last N SUPERSEDED)
     * that currently reference the given mediaAssetId, acquiring FOR UPDATE locks when in a transaction.
     */
    List<UUID> findProtectedReferencingRevisionIdsForUpdate(UUID mediaAssetId, int retainedSupersededLimit);

    /**
     * Non-locking read variant used outside active transactions.
     */
    List<UUID> findProtectedReferencingRevisionIds(UUID mediaAssetId, int retainedSupersededLimit);
}
