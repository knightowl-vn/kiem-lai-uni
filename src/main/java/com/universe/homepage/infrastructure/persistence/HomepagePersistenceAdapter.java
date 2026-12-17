package com.universe.homepage.infrastructure.persistence;

import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.homepage.domain.HomepageAssetVersionRef;
import com.universe.homepage.domain.HomepageConfigState;
import com.universe.homepage.domain.HomepageRevision;
import com.universe.homepage.domain.HomepageRevisionStatus;
import com.universe.homepage.domain.exception.HomepageOptimisticLockException;
import com.universe.shared.time.ClockPort;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.OptimisticLockException;
import jakarta.persistence.PersistenceContext;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

@Component
public class HomepagePersistenceAdapter implements HomepageConfigurationRepositoryPort {

    private final SpringDataHomepageConfigStateJpaRepository stateRepo;
    private final SpringDataHomepageRevisionJpaRepository revisionRepo;
    private final SpringDataHomepageRevisionAssetRefJpaRepository assetRefRepo;
    private final HomepagePayloadJsonCodec payloadCodec;
    private final ClockPort clockPort;
    @PersistenceContext
    private EntityManager entityManager;

    public HomepagePersistenceAdapter(
            SpringDataHomepageConfigStateJpaRepository stateRepo,
            SpringDataHomepageRevisionJpaRepository revisionRepo,
            SpringDataHomepageRevisionAssetRefJpaRepository assetRefRepo,
            HomepagePayloadJsonCodec payloadCodec,
            ClockPort clockPort
    ) {
        this.stateRepo = Objects.requireNonNull(stateRepo, "stateRepo must not be null");
        this.revisionRepo = Objects.requireNonNull(revisionRepo, "revisionRepo must not be null");
        this.assetRefRepo = Objects.requireNonNull(assetRefRepo, "assetRefRepo must not be null");
        this.payloadCodec = Objects.requireNonNull(payloadCodec, "payloadCodec must not be null");
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort must not be null");
    }

    @Override
    public Optional<HomepageConfigState> findState() {
        return stateRepo.findById(HomepageConfigState.DEFAULT_KEY).map(this::toDomainState);
    }

    @Override
    public Optional<HomepageConfigState> findStateForUpdate() {
        try {
            return stateRepo.findByConfigKeyForUpdate(HomepageConfigState.DEFAULT_KEY).map(this::toDomainState);
        } catch (ObjectOptimisticLockingFailureException | OptimisticLockException ex) {
            throw new HomepageOptimisticLockException(
                    "Cấu hình trang chủ đã bị thay đổi đồng thời bởi phiên khác. Vui lòng tải lại trước khi lưu hoặc xuất bản."
            );
        }
    }

    @Override
    public HomepageConfigState saveState(HomepageConfigState state) {
        Objects.requireNonNull(state, "state must not be null");
        try {
            Optional<HomepageConfigStateJpaEntity> existingOpt = stateRepo.findById(state.configKey());
            if (existingOpt.isEmpty()) {
                if (state.version() != 0L) {
                    throw new HomepageOptimisticLockException(
                            "Cấu hình trang chủ đã được quản trị viên khác cập nhật. Vui lòng tải lại trước khi lưu hoặc xuất bản."
                    );
                }
                HomepageConfigStateJpaEntity created = new HomepageConfigStateJpaEntity();
                created.setConfigKey(state.configKey());
                created.setUpdatedAt(state.updatedAt());
                HomepageConfigStateJpaEntity inserted = stateRepo.saveAndFlush(created);
                inserted.setPublishedRevisionId(uuidToStr(state.publishedRevisionId()));
                inserted.setDraftRevisionId(uuidToStr(state.draftRevisionId()));
                inserted.setUpdatedByUserId(uuidToStr(state.updatedByUserId()));
                if (inserted.getPublishedRevisionId() == null && inserted.getDraftRevisionId() == null) {
                    inserted.setUpdatedAt(state.updatedAt().plusNanos(1_000_000L));
                }
                HomepageConfigStateJpaEntity saved = stateRepo.saveAndFlush(inserted);
                return toDomainState(saved);
            }

            HomepageConfigStateJpaEntity entity = existingOpt.get();
            if (entity.getVersion() != state.version()) {
                throw new HomepageOptimisticLockException(
                        "Cấu hình trang chủ đã được quản trị viên khác cập nhật. Vui lòng tải lại trước khi lưu hoặc xuất bản."
                );
            }
            entity.setPublishedRevisionId(uuidToStr(state.publishedRevisionId()));
            entity.setDraftRevisionId(uuidToStr(state.draftRevisionId()));
            entity.setUpdatedAt(state.updatedAt());
            entity.setUpdatedByUserId(uuidToStr(state.updatedByUserId()));
            HomepageConfigStateJpaEntity saved = stateRepo.saveAndFlush(entity);
            if (entityManager != null && saved.getVersion() == state.version()) {
                entityManager.lock(saved, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
                entityManager.flush();
            }
            return toDomainState(saved);
        } catch (ObjectOptimisticLockingFailureException | OptimisticLockException ex) {
            throw new HomepageOptimisticLockException(
                    "Cấu hình trang chủ đã bị thay đổi đồng thời bởi phiên khác. Vui lòng tải lại."
            );
        }
    }

    @Override
    public Optional<HomepageRevision> findRevisionById(UUID revisionId) {
        if (revisionId == null) {
            return Optional.empty();
        }
        return revisionRepo.findById(revisionId.toString()).map(this::toDomainRevision);
    }

    @Override
    public int findMaxRevisionNumber() {
        return revisionRepo.findMaxRevisionNumber();
    }

    @Override
    public HomepageRevision saveRevision(HomepageRevision revision) {
        Objects.requireNonNull(revision, "revision must not be null");
        try {
            HomepageRevisionJpaEntity entity = revisionRepo.findById(revision.id().toString())
                    .orElseGet(() -> {
                        HomepageRevisionJpaEntity created = new HomepageRevisionJpaEntity();
                        created.setId(revision.id().toString());
                        return created;
                    });
            entity.setRevisionNumber(revision.revisionNumber());
            entity.setStatus(revision.status().name());
            entity.setSchemaVersion(revision.payload().schemaVersion());
            entity.setPayloadJson(payloadCodec.serialize(revision.payload()));
            entity.setChangeNote(revision.changeNote());
            entity.setSourceRevisionId(uuidToStr(revision.sourceRevisionId()));
            entity.setCreatedAt(revision.createdAt());
            entity.setCreatedByUserId(uuidToStr(revision.createdByUserId()));
            entity.setPublishedAt(revision.publishedAt());
            entity.setPublishedByUserId(uuidToStr(revision.publishedByUserId()));
            HomepageRevisionJpaEntity saved = revisionRepo.saveAndFlush(entity);
            return toDomainRevision(saved);
        } catch (ObjectOptimisticLockingFailureException | OptimisticLockException ex) {
            throw new HomepageOptimisticLockException(
                    "Phiên bản trang chủ đã bị thay đổi đồng thời. Vui lòng tải lại."
            );
        }
    }

    @Override
    public void replaceRevisionAssetRefs(UUID revisionId, List<HomepageAssetVersionRef> refs) {
        Objects.requireNonNull(revisionId, "revisionId must not be null");
        String revIdStr = revisionId.toString();
        assetRefRepo.deleteByRevisionId(revIdStr);
        if (refs == null || refs.isEmpty()) {
            return;
        }
        Instant now = clockPort.now();
        List<HomepageRevisionAssetRefJpaEntity> entities = new ArrayList<>(refs.size());
        for (HomepageAssetVersionRef ref : refs) {
            HomepageRevisionAssetRefJpaEntity entity = new HomepageRevisionAssetRefJpaEntity();
            entity.setId(new HomepageRevisionAssetRefId(revIdStr, ref.sceneKey(), ref.slotKey().name()));
            entity.setMediaAssetId(ref.mediaAssetId().toString());
            entity.setMediaVersionId(uuidToStr(ref.mediaVersionId()));
            entity.setCreatedAt(now);
            entities.add(entity);
        }
        assetRefRepo.saveAllAndFlush(entities);
    }

    @Override
    public List<HomepageRevision> findPublishedAndRetainedHistory(int maxEntries) {
        int safeLimit = Math.max(1, Math.min(maxEntries, 50));
        List<HomepageRevisionJpaEntity> entities = revisionRepo.findByStatusesOrdered(
                List.of(HomepageRevisionStatus.PUBLISHED.name(), HomepageRevisionStatus.SUPERSEDED.name()),
                PageRequest.of(0, safeLimit)
        );
        return entities.stream().map(this::toDomainRevision).toList();
    }

    @Override
    public List<UUID> findProtectedReferencingRevisionIdsForUpdate(UUID mediaAssetId, int retainedSupersededLimit) {
        if (mediaAssetId == null) {
            return List.of();
        }
        List<HomepageRevisionAssetRefJpaEntity> lockedRefs = assetRefRepo.findByMediaAssetIdForUpdate(mediaAssetId.toString());
        return filterToProtectedRevisionIds(lockedRefs, retainedSupersededLimit);
    }

    @Override
    public List<UUID> findProtectedReferencingRevisionIds(UUID mediaAssetId, int retainedSupersededLimit) {
        if (mediaAssetId == null) {
            return List.of();
        }
        List<HomepageRevisionAssetRefJpaEntity> refs = assetRefRepo.findByMediaAssetId(mediaAssetId.toString());
        return filterToProtectedRevisionIds(refs, retainedSupersededLimit);
    }

    private List<UUID> filterToProtectedRevisionIds(
            List<HomepageRevisionAssetRefJpaEntity> refs,
            int retainedSupersededLimit
    ) {
        if (refs.isEmpty()) {
            return List.of();
        }
        Set<String> protectedIds = new HashSet<>(revisionRepo.findIdsByStatusIn(
                List.of(HomepageRevisionStatus.DRAFT.name(), HomepageRevisionStatus.PUBLISHED.name())
        ));
        if (retainedSupersededLimit > 0) {
            protectedIds.addAll(revisionRepo.findIdsByStatusOrdered(
                    HomepageRevisionStatus.SUPERSEDED.name(),
                    PageRequest.of(0, retainedSupersededLimit)
            ));
        }
        return refs.stream()
                .map(r -> r.getId().getRevisionId())
                .filter(protectedIds::contains)
                .distinct()
                .map(UUID::fromString)
                .toList();
    }

    private HomepageConfigState toDomainState(HomepageConfigStateJpaEntity e) {
        return new HomepageConfigState(
                e.getConfigKey(),
                strToUuid(e.getPublishedRevisionId()),
                strToUuid(e.getDraftRevisionId()),
                e.getVersion(),
                e.getUpdatedAt(),
                strToUuid(e.getUpdatedByUserId())
        );
    }

    private HomepageRevision toDomainRevision(HomepageRevisionJpaEntity e) {
        return new HomepageRevision(
                UUID.fromString(e.getId()),
                e.getRevisionNumber(),
                HomepageRevisionStatus.valueOf(e.getStatus()),
                payloadCodec.deserialize(e.getPayloadJson()),
                e.getChangeNote(),
                strToUuid(e.getSourceRevisionId()),
                e.getCreatedAt(),
                strToUuid(e.getCreatedByUserId()),
                e.getPublishedAt(),
                strToUuid(e.getPublishedByUserId())
        );
    }

    private static String uuidToStr(UUID id) {
        return id == null ? null : id.toString();
    }

    private static UUID strToUuid(String raw) {
        return (raw == null || raw.isBlank()) ? null : UUID.fromString(raw.trim());
    }
}
