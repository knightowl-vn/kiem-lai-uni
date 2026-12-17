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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Short read-only transactional loader invoked exclusively on cold cache miss or AFTER_COMMIT refresh.
 *
 * <p>Uses {@link Propagation#REQUIRES_NEW} so invocations triggered inside Spring {@code TransactionSynchronization.afterCommit()}
 * always execute in a fresh read-only transaction seeing committed database state (INT-F01).
 *
 * <p>Resolves every published media slot and usage-rights check by its exact pinned
 * {@code (assetId, versionId)} identity (ADM-F05 / INT-F02).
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

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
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
        List<HomepageAssetVersionKey> versionKeys = refs.stream()
                .map(HomepageAssetVersionKey::of)
                .distinct()
                .toList();
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey = mediaGateway.inspectPinnedRefs(refs);
        Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByVersionKey =
                rightsRepository.findRightsByAssetVersionKeys(versionKeys);
        return PublicHomepageSnapshotMapper.toPublishedSnapshotOrSafeDefaultByVersion(
                rev,
                mediaByVersionKey,
                rightsByVersionKey
        );
    }
}
