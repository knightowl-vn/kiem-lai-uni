package com.universe.homepage.application.usecase;

import com.universe.homepage.application.PublicHomepageSnapshotMapper;
import com.universe.homepage.application.dto.AdminHomepageMediaCandidateDTO;
import com.universe.homepage.application.dto.AdminHomepageOverviewDTO;
import com.universe.homepage.application.dto.AdminHomepageRevisionSummaryDTO;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.contracts.dto.PublicHomepageSnapshotDTO;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageConfigurationValidator;
import com.universe.homepage.domain.HomepageDefaultsFactory;
import com.universe.homepage.domain.HomepageDestinationRegistry;
import com.universe.homepage.domain.HomepageMediaEligibilitySnapshot;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageValidationResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Service
public class GetAdminHomepageStateUseCase {

    private static final int HISTORY_LIMIT = HomepageConfigurationRepositoryPort.RETAINED_SUPERSEDED_WINDOW + 1;

    private final HomepageConfigurationRepositoryPort repository;
    private final HomepageMediaGatewayPort mediaGateway;
    private final HomepageMediaRightsRepositoryPort rightsRepository;

    public GetAdminHomepageStateUseCase(
            HomepageConfigurationRepositoryPort repository,
            HomepageMediaGatewayPort mediaGateway,
            HomepageMediaRightsRepositoryPort rightsRepository
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.rightsRepository = Objects.requireNonNull(rightsRepository, "rightsRepository must not be null");
    }

    @Transactional(readOnly = true)
    public AdminHomepageOverviewDTO execute() {
        Optional<HomepageConfigState> stateOpt = repository.findState();
        HomepageConfigState state = stateOpt.orElse(null);

        HomepageRevision publishedRev = (state != null && state.publishedRevisionId() != null)
                ? repository.findRevisionById(state.publishedRevisionId()).orElse(null)
                : null;
        HomepageRevision draftRev = (state != null && state.draftRevisionId() != null)
                ? repository.findRevisionById(state.draftRevisionId()).orElse(null)
                : null;

        HomepageConfigurationPayload publishedPayload = publishedRev != null
                ? publishedRev.payload()
                : HomepageDefaultsFactory.defaultPayload();
        HomepageConfigurationPayload draftPayload = draftRev != null
                ? draftRev.payload()
                : publishedPayload;

        List<HomepageAssetVersionRef> allRefs = new ArrayList<>();
        allRefs.addAll(draftPayload.extractAssetVersionRefs());
        allRefs.addAll(publishedPayload.extractAssetVersionRefs());

        Set<HomepageAssetVersionKey> allVersionKeys = new LinkedHashSet<>();
        for (HomepageAssetVersionRef ref : allRefs) {
            allVersionKeys.add(HomepageAssetVersionKey.of(ref));
        }

        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey = mediaGateway.inspectPinnedRefs(allRefs);
        Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByVersionKey =
                rightsRepository.findRightsByAssetVersionKeys(allVersionKeys);

        Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> eligibilityByKey = new HashMap<>();
        Map<UUID, AdminHomepageMediaCandidateDTO> referencedMedia = new LinkedHashMap<>();
        Map<String, AdminHomepageMediaCandidateDTO> referencedMediaByVersion = new LinkedHashMap<>();

        for (Map.Entry<HomepageAssetVersionKey, HomepageMediaAssetInfo> entry : mediaByVersionKey.entrySet()) {
            HomepageAssetVersionKey key = entry.getKey();
            HomepageMediaAssetInfo info = entry.getValue();
            HomepageRightsStatus rights = rightsByVersionKey.getOrDefault(key, HomepageRightsStatus.PENDING_RIGHTS);
            if (info != null) {
                HomepageMediaEligibilitySnapshot snap = info.toEligibilitySnapshot(rights);
                eligibilityByKey.put(key, snap);
                boolean publishEligible = snap.pinnedVersionExists()
                        && snap.active()
                        && snap.publicVisibility()
                        && !snap.protectedMediaSource()
                        && HomepageRightsStatus.isPermittedForHomepage(rights)
                        && snap.hasPublicDeliveryUrl();
                AdminHomepageMediaCandidateDTO dto = new AdminHomepageMediaCandidateDTO(
                        info.assetId(),
                        info.currentVersionId(),
                        info.currentVersionNumber(),
                        info.mediaType(),
                        info.visibility(),
                        info.status(),
                        info.originalFilename(),
                        info.mimeType(),
                        info.sizeBytes(),
                        info.publicDeliveryUrl(),
                        info.thumbnailUrl(),
                        info.protectedMediaSource(),
                        rights.name(),
                        publishEligible
                );
                referencedMedia.putIfAbsent(key.assetId(), dto);
                if (info.pinnedVersionExists() && info.currentVersionId() != null) {
                    referencedMediaByVersion.put(key.assetId() + ":" + info.currentVersionId(), dto);
                }
            }
        }

        HomepageValidationResult publishValidation =
                HomepageConfigurationValidator.validateForPublishByVersion(draftPayload, eligibilityByKey);

        List<AdminHomepageRevisionSummaryDTO> history = repository.findPublishedAndRetainedHistory(HISTORY_LIMIT)
                .stream()
                .map(r -> new AdminHomepageRevisionSummaryDTO(
                        r.id(),
                        r.revisionNumber(),
                        r.status().name(),
                        r.changeNote(),
                        r.sourceRevisionId(),
                        r.createdAt(),
                        r.createdByUserId(),
                        r.publishedAt(),
                        r.publishedByUserId()
                ))
                .toList();

        boolean hasDraftChanges = draftRev != null && (publishedRev == null
                || !draftPayload.orderedScenes().equals(publishedPayload.orderedScenes()));

        return new AdminHomepageOverviewDTO(
                state != null ? state.version() : 0L,
                publishedRev != null ? publishedRev.id() : null,
                publishedRev != null ? publishedRev.revisionNumber() : 0,
                publishedRev != null ? publishedRev.publishedAt() : null,
                draftRev != null ? draftRev.id() : null,
                draftRev != null ? draftRev.revisionNumber() : 0,
                state != null ? state.updatedAt() : null,
                publishedRev != null,
                hasDraftChanges,
                draftPayload,
                publishedPayload,
                publishValidation,
                referencedMedia,
                history,
                referencedMediaByVersion,
                HomepageDestinationRegistry.allowedOptions(),
                HomepageConfigurationPayload.MAX_CUSTOM_SCENES
        );
    }

    @Transactional(readOnly = true)
    public PublicHomepageSnapshotDTO loadPreviewSnapshot(String source, UUID revisionId) {
        Optional<HomepageConfigState> stateOpt = repository.findState();
        HomepageRevision target = null;
        if (revisionId != null) {
            target = repository.findRevisionById(revisionId).orElse(null);
        } else if ("published".equalsIgnoreCase(source) && stateOpt.isPresent() && stateOpt.get().publishedRevisionId() != null) {
            target = repository.findRevisionById(stateOpt.get().publishedRevisionId()).orElse(null);
        } else if (stateOpt.isPresent() && stateOpt.get().draftRevisionId() != null) {
            target = repository.findRevisionById(stateOpt.get().draftRevisionId()).orElse(null);
        } else if (stateOpt.isPresent() && stateOpt.get().publishedRevisionId() != null) {
            target = repository.findRevisionById(stateOpt.get().publishedRevisionId()).orElse(null);
        }

        if (target == null) {
            return PublicHomepageSnapshotMapper.builtInDefaultsSnapshot();
        }
        return buildPreviewSnapshotFromPayload(target.id(), target.revisionNumber(), target.payload());
    }

    /**
     * Read-only preview builder for an unsaved working payload submitted via authorized CSRF-protected POST
     * (ADM-F08). Zero database writes, zero draft mutation, zero public cache side effects.
     */
    @Transactional(readOnly = true)
    public PublicHomepageSnapshotDTO buildPreviewSnapshotFromPayload(
            UUID revisionId,
            int revisionNumber,
            HomepageConfigurationPayload payload
    ) {
        HomepageConfigurationPayload effective = payload != null ? payload : HomepageDefaultsFactory.defaultPayload();
        List<HomepageAssetVersionRef> refs = effective.extractAssetVersionRefs();
        List<HomepageAssetVersionKey> versionKeys = refs.stream()
                .map(HomepageAssetVersionKey::of)
                .distinct()
                .toList();
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByVersionKey = mediaGateway.inspectPinnedRefs(refs);
        Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByVersionKey =
                rightsRepository.findRightsByAssetVersionKeys(versionKeys);
        return PublicHomepageSnapshotMapper.toAdminPreviewSnapshotByVersion(
                revisionId,
                revisionNumber,
                effective,
                mediaByVersionKey,
                rightsByVersionKey
        );
    }
}
