package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.SaveHomepageDraftCommand;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageConfigurationValidator;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.HomepageSceneConfig;
import com.universe.homepage.domain.HomepageValidationResult;
import com.universe.homepage.domain.exception.HomepageOptimisticLockException;
import com.universe.homepage.domain.exception.HomepageValidationException;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class SaveHomepageDraftUseCase {

    private final HomepageConfigurationRepositoryPort repository;
    private final HomepageMediaGatewayPort mediaGateway;
    private final IdGeneratorPort idGenerator;
    private final ClockPort clock;

    public SaveHomepageDraftUseCase(
            HomepageConfigurationRepositoryPort repository,
            HomepageMediaGatewayPort mediaGateway,
            IdGeneratorPort idGenerator,
            ClockPort clock
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public HomepageConfigState execute(SaveHomepageDraftCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        Objects.requireNonNull(command.payload(), "payload must not be null");

        HomepageConfigurationValidator.validateChangeNote(command.changeNote());
        HomepageValidationResult structural = HomepageConfigurationValidator.validateForDraftSave(command.payload());
        if (!structural.isValid()) {
            throw new HomepageValidationException("Dữ liệu bản nháp không hợp lệ.", structural);
        }

        // Global Lock Order: lock referenced MediaAssets in ascending UUID order FIRST
        List<HomepageAssetVersionRef> refs = command.payload().extractAssetVersionRefs();
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> lockedByKey =
                mediaGateway.lockAndInspectPinnedRefsInOrder(refs);

        // ADM-F05: Preserve every explicitly pinned versionId strictly untouched.
        // Only fill in currentVersionId when a newly selected slot carries assetId != null and versionId == null.
        HomepageConfigurationPayload preservedPayload = pinUnpinnedNewSelectionsOnly(command.payload(), lockedByKey);

        // Lock singleton homepage_config_state SECOND
        HomepageConfigState existingState = repository.findStateForUpdate().orElse(null);
        long currentVersion = existingState != null ? existingState.version() : 0L;
        if (currentVersion != command.expectedStateVersion()) {
            throw new HomepageOptimisticLockException(
                    "Bản nháp trang chủ đã được quản trị viên khác cập nhật (phiên bản hệ thống: "
                            + currentVersion + "). Vui lòng tải lại trước khi lưu."
            );
        }

        Instant now = clock.now();
        UUID draftRevisionId = (existingState != null && existingState.draftRevisionId() != null)
                ? existingState.draftRevisionId()
                : idGenerator.generate();

        HomepageRevision existingDraft = (existingState != null && existingState.draftRevisionId() != null)
                ? repository.findRevisionById(existingState.draftRevisionId()).orElse(null)
                : null;

        HomepageRevision draftToSave = new HomepageRevision(
                draftRevisionId,
                existingDraft != null ? existingDraft.revisionNumber() : 0,
                HomepageRevisionStatus.DRAFT,
                preservedPayload,
                command.changeNote(),
                existingDraft != null ? existingDraft.sourceRevisionId() : null,
                existingDraft != null ? existingDraft.createdAt() : now,
                existingDraft != null ? existingDraft.createdByUserId() : command.actorUserId(),
                null,
                null
        );

        repository.saveRevision(draftToSave);
        repository.replaceRevisionAssetRefs(draftRevisionId, preservedPayload.extractAssetVersionRefs());

        HomepageConfigState updatedState = new HomepageConfigState(
                HomepageConfigState.DEFAULT_KEY,
                existingState != null ? existingState.publishedRevisionId() : null,
                draftRevisionId,
                currentVersion,
                now,
                command.actorUserId()
        );
        return repository.saveState(updatedState);
    }

    /**
     * Strictly preserves every existing non-null {@code versionId}. Only resolves {@code currentVersionId}
     * for newly selected slots whose {@code assetId != null} and {@code versionId == null}.
     */
    static HomepageConfigurationPayload pinUnpinnedNewSelectionsOnly(
            HomepageConfigurationPayload payload,
            Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByKey
    ) {
        List<HomepageSceneConfig> out = new ArrayList<>(payload.orderedScenes().size());
        for (HomepageSceneConfig s : payload.orderedScenes()) {
            out.add(new HomepageSceneConfig(
                    s.sceneIdKey(),
                    s.custom(),
                    s.enabled(),
                    s.adminName(),
                    s.navLabel(),
                    s.ctaDestination(),
                    s.desktopImageAssetId(),
                    preserveOrPinNew(s.desktopImageAssetId(), s.desktopImageVersionId(), mediaByKey),
                    s.mobileImageAssetId(),
                    preserveOrPinNew(s.mobileImageAssetId(), s.mobileImageVersionId(), mediaByKey),
                    s.desktopVideoEnabled(),
                    s.desktopVideoAssetId(),
                    preserveOrPinNew(s.desktopVideoAssetId(), s.desktopVideoVersionId(), mediaByKey),
                    s.mobileVideoEnabled(),
                    s.mobileVideoAssetId(),
                    preserveOrPinNew(s.mobileVideoAssetId(), s.mobileVideoVersionId(), mediaByKey),
                    s.focalDesktopX(),
                    s.focalDesktopY(),
                    s.focalMobileX(),
                    s.focalMobileY(),
                    s.contentDesktopX(),
                    s.contentDesktopY(),
                    s.contentMobileX(),
                    s.contentMobileY(),
                    s.heading(),
                    s.subtitle(),
                    s.tagline(),
                    s.description(),
                    s.ctaLabel(),
                    s.copyrightLine(),
                    s.altText(),
                    s.typographyDesktop() != null ? s.typographyDesktop().normalized() : null,
                    s.typographyMobile() != null ? s.typographyMobile().normalized() : null,
                    s.motionDesktop() != null ? s.motionDesktop().normalized() : null,
                    s.motionMobile() != null ? s.motionMobile().normalized() : null,
                    s.desktopPosterProvenance() != null ? s.desktopPosterProvenance().normalized() : null,
                    s.mobilePosterProvenance() != null ? s.mobilePosterProvenance().normalized() : null,
                    s.scrimDesktop() != null ? s.scrimDesktop().normalized() : null,
                    s.scrimMobile() != null ? s.scrimMobile().normalized() : null,
                    s.textBackdropDesktop() != null ? s.textBackdropDesktop().normalized() : null,
                    s.textBackdropMobile() != null ? s.textBackdropMobile().normalized() : null
            ));
        }
        return new HomepageConfigurationPayload(HomepageConfigurationPayload.CURRENT_SCHEMA_VERSION, out);
    }

    private static UUID preserveOrPinNew(
            UUID assetId,
            UUID existingVersionId,
            Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> mediaByKey
    ) {
        if (assetId == null) {
            return null;
        }
        if (existingVersionId != null) {
            // Unchanged or explicitly selected pinned version: NEVER silently replace!
            return existingVersionId;
        }
        HomepageMediaAssetInfo info = mediaByKey.get(HomepageAssetVersionKey.of(assetId, null));
        return info != null ? info.currentVersionId() : null;
    }
}
