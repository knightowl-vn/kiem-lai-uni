package com.universe.homepage.application.usecase;

import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageConfigurationValidator;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageMediaEligibilitySnapshot;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageValidationResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
public class ValidateHomepageDraftUseCase {

    private final HomepageConfigurationRepositoryPort repository;
    private final HomepageMediaGatewayPort mediaGateway;
    private final HomepageMediaRightsRepositoryPort rightsRepository;

    public ValidateHomepageDraftUseCase(
            HomepageConfigurationRepositoryPort repository,
            HomepageMediaGatewayPort mediaGateway,
            HomepageMediaRightsRepositoryPort rightsRepository
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.rightsRepository = Objects.requireNonNull(rightsRepository, "rightsRepository must not be null");
    }

    @Transactional(readOnly = true)
    public HomepageValidationResult execute() {
        Optional<HomepageConfigState> stateOpt = repository.findState();
        HomepageConfigurationPayload payload = stateOpt
                .map(HomepageConfigState::draftRevisionId)
                .flatMap(repository::findRevisionById)
                .map(r -> r.payload())
                .orElseGet(HomepageDefaultsFactory::defaultPayload);

        return validatePayload(payload);
    }

    public HomepageValidationResult validatePayload(HomepageConfigurationPayload payload) {
        List<HomepageAssetVersionRef> refs = payload.extractAssetVersionRefs();
        List<HomepageAssetVersionKey> versionKeys = refs.stream()
                .map(HomepageAssetVersionKey::of)
                .distinct()
                .toList();
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey = mediaGateway.inspectPinnedRefs(refs);
        Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByVersionKey =
                rightsRepository.findRightsByAssetVersionKeys(versionKeys);

        Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> eligibilityByKey = new HashMap<>();
        for (Map.Entry<HomepageAssetVersionKey, HomepageMediaAssetInfo> entry : mediaByVersionKey.entrySet()) {
            HomepageAssetVersionKey key = entry.getKey();
            HomepageMediaAssetInfo info = entry.getValue();
            if (info != null) {
                eligibilityByKey.put(
                        key,
                        info.toEligibilitySnapshot(rightsByVersionKey.getOrDefault(key, HomepageRightsStatus.PENDING_RIGHTS))
                );
            }
        }
        return HomepageConfigurationValidator.validateForPublishByVersion(payload, eligibilityByKey);
    }
}
