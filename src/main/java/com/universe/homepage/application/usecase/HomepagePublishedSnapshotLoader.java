package com.universe.homepage.application.usecase;

import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRightsStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Short read-only transactional loader invoked exclusively on cold cache miss or AFTER_COMMIT refresh.
 *
 * <p>Resolves every published media slot by its exact pinned {@code (assetId, versionId)} identity (ADM-F05).
 */
@Service
public class HomepagePublishedSnapshotLoader {

    private final HomepageConfigurationRepositoryPort repository;
    private final HomepageMediaGatewayPort mediaGateway;
    private final HomepageMediaRightsRepositoryPort rightsRepository;

    public HomepagePublishedSnapshotLoader(
            HomepageConfigurationRepositoryPort repository,
            HomepageMediaGatewayPort mediaGateway,
            HomepageMediaRightsRepositoryPort rightsRepository
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.rightsRepository = Objects.requireNonNull(rightsRepository, "rightsRepository must not be null");
    }

    @Transactional(readOnly = true)
    public PublicHomepageSnapshotDTO loadPublishedFromDatabase() {
        Optional<HomepageConfigState> stateOpt = repository.findState();
        if (stateOpt.isEmpty() || stateOpt.get().publishedRevisionId() == null) {
            return PublicHomepageSnapshotMapper.builtInDefaultsSnapshot();
        }
        Optional<HomepageRevision> revOpt = repository.findRevisionById(stateOpt.get().publishedRevisionId());
        if (revOpt.isEmpty()) {
            return PublicHomepageSnapshotMapper.builtInDefaultsSnapshot();
        }
        HomepageRevision rev = revOpt.get();
        List<HomepageAssetVersionRef> refs = rev.payload().extractAssetVersionRefs();
        List<UUID> assetIds = rev.payload().sortedDistinctAssetIds();
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey = mediaGateway.inspectPinnedRefs(refs);
        Map<UUID, HomepageRightsStatus> rightsById = rightsRepository.findRightsByAssetIds(assetIds);
        return PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(rev, mediaByVersionKey, rightsById);
    }
}
