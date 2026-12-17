package com.universe.homepage.application.usecase;

import com.universe.homepage.application.dto.PublishHomepageDraftCommand;
import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.application.ports.HomepageMediaAssetInfo;
import com.universe.homepage.application.ports.HomepageMediaGatewayPort;
import com.universe.homepage.application.ports.HomepageMediaRightsRepositoryPort;
import com.universe.homepage.application.ports.PublicHomepageSnapshotCachePort;
import com.universe.homepage.domain.HomepageAssetVersionKey;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageConfigurationPayload;
import com.universe.homepage.domain.HomepageConfigurationValidator;
import com.universe.homepage.domain.HomepageMediaEligibilitySnapshot;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.HomepageRightsStatus;
import com.universe.homepage.domain.HomepageValidationIssue;
import com.universe.homepage.domain.HomepageValidationResult;
import com.universe.homepage.domain.exception.HomepageOptimisticLockException;
import com.universe.homepage.domain.exception.HomepagePublishBlockedException;
import com.universe.shared.id.IdGeneratorPort;
import com.universe.shared.time.ClockPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
public class PublishHomepageDraftUseCase {

    private final HomepageConfigurationRepositoryPort repository;
    private final HomepageMediaGatewayPort mediaGateway;
    private final HomepageMediaRightsRepositoryPort rightsRepository;
    private final PublicHomepageSnapshotCachePort cachePort;
    private final HomepagePublishedSnapshotLoader snapshotLoader;
    private final IdGeneratorPort idGenerator;
    private final ClockPort clock;

    public PublishHomepageDraftUseCase(
            HomepageConfigurationRepositoryPort repository,
            HomepageMediaGatewayPort mediaGateway,
            HomepageMediaRightsRepositoryPort rightsRepository,
            PublicHomepageSnapshotCachePort cachePort,
            HomepagePublishedSnapshotLoader snapshotLoader,
            IdGeneratorPort idGenerator,
            ClockPort clock
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.mediaGateway = Objects.requireNonNull(mediaGateway, "mediaGateway must not be null");
        this.rightsRepository = Objects.requireNonNull(rightsRepository, "rightsRepository must not be null");
        this.cachePort = Objects.requireNonNull(cachePort, "cachePort must not be null");
        this.snapshotLoader = Objects.requireNonNull(snapshotLoader, "snapshotLoader must not be null");
        this.idGenerator = Objects.requireNonNull(idGenerator, "idGenerator must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional
    public HomepageRevision execute(PublishHomepageDraftCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        HomepageConfigurationValidator.validateChangeNote(command.changeNote());

        // Step 1: Pre-read active draft refs to acquire Global Lock Order (MediaAsset FIRST -> Homepage state SECOND)
        Optional<HomepageConfigState> preReadState = repository.findState();
        if (preReadState.isEmpty() || preReadState.get().draftRevisionId() == null) {
            throw new HomepagePublishBlockedException(
                    "Chưa có bản nháp hợp lệ để xuất bản.",
                    new HomepageValidationResult(
                            List.of(new HomepageValidationIssue(
                                    HomepageValidationIssue.Severity.BLOCKER,
                                    null,
                                    "draft",
                                    "DRAFT_MISSING",
                                    "Vui lòng lưu bản nháp với đầy đủ ảnh hợp lệ trước khi xuất bản."
                            )),
                            List.of()
                    )
            );
        }

        HomepageRevision preReadDraft = repository.findRevisionById(preReadState.get().draftRevisionId())
                .orElseThrow(() -> new HomepagePublishBlockedException(
                        "Không tìm thấy bản nháp hiện tại.",
                        new HomepageValidationResult(
                                List.of(new HomepageValidationIssue(
                                        HomepageValidationIssue.Severity.BLOCKER,
                                        null,
                                        "draft",
                                        "DRAFT_NOT_FOUND",
                                        "Không tìm thấy dữ liệu bản nháp để xuất bản."
                                )),
                                List.of()
                        )
                ));

        List<HomepageAssetVersionRef> preReadRefs = preReadDraft.payload().extractAssetVersionRefs();
        Map<HomepageAssetVersionKey, HomepageMediaAssetInfo> lockedMediaByKey =
                mediaGateway.lockAndInspectPinnedRefsInOrder(preReadRefs);

        // Step 2: Acquire FOR UPDATE on homepage_config_state SECOND and verify optimistic version
        HomepageConfigState lockedState = repository.findStateForUpdate()
                .orElseThrow(() -> new HomepageOptimisticLockException("Trạng thái trang chủ đã bị thay đổi. Vui lòng tải lại."));

        if (lockedState.version() != command.expectedStateVersion()) {
            throw new HomepageOptimisticLockException(
                    "Cấu hình trang chủ đã được quản trị viên khác cập nhật (phiên bản hệ thống: "
                            + lockedState.version() + "). Vui lòng tải lại trước khi xuất bản."
            );
        }
        if (lockedState.draftRevisionId() == null) {
            throw new HomepageOptimisticLockException("Bản nháp hiện tại đã thay đổi. Vui lòng tải lại.");
        }

        HomepageRevision activeDraft = lockedState.draftRevisionId().equals(preReadDraft.id())
                ? preReadDraft
                : repository.findRevisionById(lockedState.draftRevisionId())
                .orElseThrow(() -> new HomepageOptimisticLockException("Bản nháp hiện tại không còn tồn tại. Vui lòng tải lại."));

        // ADM-F05 / INT-F02: Never silently replace pinned versions during publish; validate exact pinned versions & version-scoped rights!
        HomepageConfigurationPayload exactPayload = activeDraft.payload();
        List<HomepageAssetVersionKey> pinnedKeys = exactPayload.extractAssetVersionRefs().stream()
                .map(HomepageAssetVersionKey::of)
                .distinct()
                .toList();
        Map<HomepageAssetVersionKey, HomepageRightsStatus> rightsByVersionKey =
                rightsRepository.findRightsByAssetVersionKeys(pinnedKeys);

        Map<HomepageAssetVersionKey, HomepageMediaEligibilitySnapshot> eligibilityByKey = new HashMap<>();
        for (Map.Entry<HomepageAssetVersionKey, HomepageMediaAssetInfo> entry : lockedMediaByKey.entrySet()) {
            HomepageAssetVersionKey key = entry.getKey();
            HomepageMediaAssetInfo info = entry.getValue();
            if (info != null) {
                HomepageRightsStatus rights = rightsByVersionKey.getOrDefault(key, HomepageRightsStatus.PENDING_RIGHTS);
                eligibilityByKey.put(key, info.toEligibilitySnapshot(rights));
            }
        }

        HomepageValidationResult validation = HomepageConfigurationValidator.validateForPublishByVersion(
                exactPayload,
                eligibilityByKey
        );
        if (!validation.isValid()) {
            throw new HomepagePublishBlockedException("Bản nháp chưa đủ điều kiện xuất bản.", validation);
        }

        Instant now = clock.now();

        // Step 3: Supersede previous PUBLISHED revision (if any)
        if (lockedState.publishedRevisionId() != null) {
            repository.findRevisionById(lockedState.publishedRevisionId()).ifPresent(prevPublished -> {
                HomepageRevision superseded = new HomepageRevision(
                        prevPublished.id(),
                        prevPublished.revisionNumber(),
                        HomepageRevisionStatus.SUPERSEDED,
                        prevPublished.payload(),
                        prevPublished.changeNote(),
                        prevPublished.sourceRevisionId(),
                        prevPublished.createdAt(),
                        prevPublished.createdByUserId(),
                        prevPublished.publishedAt(),
                        prevPublished.publishedByUserId()
                );
                repository.saveRevision(superseded);
            });
        }

        // Step 4: Promote active DRAFT -> immutable PUBLISHED snapshot with monotonic revision number
        int nextRevNumber = repository.findMaxRevisionNumber() + 1;
        String effectiveNote = (command.changeNote() != null && !command.changeNote().isBlank())
                ? command.changeNote().trim()
                : activeDraft.changeNote();

        HomepageRevision publishedRevision = new HomepageRevision(
                activeDraft.id(),
                nextRevNumber,
                HomepageRevisionStatus.PUBLISHED,
                exactPayload,
                effectiveNote,
                activeDraft.sourceRevisionId(),
                activeDraft.createdAt(),
                activeDraft.createdByUserId(),
                now,
                command.actorUserId()
        );
        repository.saveRevision(publishedRevision);
        repository.replaceRevisionAssetRefs(publishedRevision.id(), exactPayload.extractAssetVersionRefs());

        // Step 5: Create a fresh independent working DRAFT preserving exact pinned versions
        UUID nextDraftId = idGenerator.generate();
        HomepageRevision nextDraft = new HomepageRevision(
                nextDraftId,
                0,
                HomepageRevisionStatus.DRAFT,
                exactPayload,
                null,
                publishedRevision.id(),
                now,
                command.actorUserId(),
                null,
                null
        );
        repository.saveRevision(nextDraft);
        repository.replaceRevisionAssetRefs(nextDraftId, exactPayload.extractAssetVersionRefs());

        // Step 6: Atomically advance singleton pointer
        HomepageConfigState nextState = new HomepageConfigState(
                HomepageConfigState.DEFAULT_KEY,
                publishedRevision.id(),
                nextDraftId,
                lockedState.version(),
                now,
                command.actorUserId()
        );
        repository.saveState(nextState);

        // Step 7: AFTER_COMMIT generation-safe cache invalidation & proactive refresh
        scheduleAfterCommitCacheRefresh();

        return publishedRevision;
    }

    private void scheduleAfterCommitCacheRefresh() {
        Runnable refreshTask = () -> {
            cachePort.invalidateAndAdvanceGeneration();
            long gen = cachePort.currentGeneration();
            cachePort.refreshIfGenerationMatches(gen, snapshotLoader::loadPublishedFromDatabase);
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    refreshTask.run();
                }
            });
        } else {
            refreshTask.run();
        }
    }
}
