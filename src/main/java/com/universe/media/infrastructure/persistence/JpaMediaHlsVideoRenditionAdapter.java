package com.universe.media.infrastructure.persistence;

import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * JPA persistence adapter for immutable HLS video renditions and package-to-rendition ownership
 * references.
 *
 * <p>Hardening guarantees (MS08-VIDEO-OPTIMIZATION04A-MYSQL-ACCEPTANCE01):
 * <ul>
 *     <li>Enforces canonical physical ownership ({@link HlsPackageKeyValidator#validateRenditionOwnership})
 *     before every persistence write.</li>
 *     <li>Enforces strict persistence immutability on existing rows: rejects missing/stale
 *     {@code persistenceVersion}, immutable identity mutation, verified evidence mutation, illegal
 *     lifecycle resurrection (e.g., {@code MISSING_UNVERIFIED}/{@code PURGED} -> {@code VERIFIED_AVAILABLE}),
 *     and projection saves that would erase non-null {@code objectsManifestJson}.</li>
 *     <li>Excludes {@code MEDIUMTEXT objects_manifest_json} from discovery queries and executes
 *     5 bounded indexed aggregate queries for database-recorded storage accounting (zero N+1,
 *     zero playback hot-path queries).</li>
 * </ul>
 */
@Component
@Transactional(readOnly = true)
public class JpaMediaHlsVideoRenditionAdapter implements MediaHlsVideoRenditionPort {

    private final SpringDataMediaHlsVideoRenditionJpaRepository renditionRepository;
    private final SpringDataMediaHlsPackageRenditionRefJpaRepository refRepository;
    private final SpringDataMediaHlsTrackPackageJpaRepository trackPackageRepository;
    private final SpringDataMediaVideoHlsPackageJpaRepository legacyCombinedPackageRepository;

    @PersistenceContext
    private EntityManager entityManager;

    public JpaMediaHlsVideoRenditionAdapter(
            SpringDataMediaHlsVideoRenditionJpaRepository renditionRepository,
            SpringDataMediaHlsPackageRenditionRefJpaRepository refRepository,
            SpringDataMediaHlsTrackPackageJpaRepository trackPackageRepository
    ) {
        this(renditionRepository, refRepository, trackPackageRepository, null);
    }

    @Autowired
    public JpaMediaHlsVideoRenditionAdapter(
            SpringDataMediaHlsVideoRenditionJpaRepository renditionRepository,
            SpringDataMediaHlsPackageRenditionRefJpaRepository refRepository,
            SpringDataMediaHlsTrackPackageJpaRepository trackPackageRepository,
            SpringDataMediaVideoHlsPackageJpaRepository legacyCombinedPackageRepository
    ) {
        this.renditionRepository = Objects.requireNonNull(renditionRepository, "renditionRepository cannot be null.");
        this.refRepository = Objects.requireNonNull(refRepository, "refRepository cannot be null.");
        this.trackPackageRepository = Objects.requireNonNull(trackPackageRepository, "trackPackageRepository cannot be null.");
        this.legacyCombinedPackageRepository = legacyCombinedPackageRepository;
    }

    @Override
    @Transactional
    public MediaHlsVideoRendition save(MediaHlsVideoRendition rendition) {
        Objects.requireNonNull(rendition, "rendition cannot be null.");

        // Authoritative trust boundary: verify canonical physical ownership before any persistence write
        HlsPackageKeyValidator.validateRenditionOwnership(
                rendition.getAssetId(),
                rendition.getSourceVersionNumber(),
                rendition.getRenditionUuid(),
                rendition.getStorageProviderId(),
                rendition.getStorageBucketName(),
                rendition.getRenditionPrefix(),
                rendition.getPlaylistKey(),
                rendition.getInitSegmentKey()
        );

        // Authoritative InnoDB current-read lookup (FOR UPDATE) so immutability and optimistic version
        // checks never read a stale REPEATABLE READ snapshot or stale Hibernate L1 cache inside a write transaction.
        String idStr = rendition.getId().toString();
        evictFromL1BeforeCurrentRead(MediaHlsVideoRenditionJpaEntity.class, idStr);
        Optional<MediaHlsVideoRenditionJpaEntity> existingOpt = renditionRepository.findByIdForUpdate(idStr);
        MediaHlsVideoRenditionJpaEntity entity;
        if (existingOpt.isPresent()) {
            entity = existingOpt.get();
            enforceExistingRowImmutabilityAndTransition(entity, rendition);
            applyAllowedUpdateFields(entity, rendition);
        } else {
            entity = new MediaHlsVideoRenditionJpaEntity(
                    idStr,
                    rendition.getRenditionUuid().toString(),
                    rendition.getAssetId().toString(),
                    rendition.getSourceVersionId().toString(),
                    rendition.getSourceVersionNumber(),
                    rendition.getSourceContentSha256().value(),
                    rendition.getQualityTier(),
                    rendition.getEncodingProfile().id(),
                    rendition.getEffectiveX264Preset(),
                    rendition.getEffectiveSegmentDurationSeconds(),
                    rendition.getVisibilityScope().name(),
                    rendition.getStorageProviderId().value(),
                    rendition.getStorageBucketName(),
                    rendition.getRenditionPrefix().value(),
                    rendition.getPlaylistKey().value(),
                    rendition.getInitSegmentKey().value(),
                    rendition.getAttemptFenceToken(),
                    rendition.getStatus().name(),
                    JpaMediaHlsTrackPackageAdapter.toDbMicros(rendition.getCreatedAt()),
                    JpaMediaHlsTrackPackageAdapter.toDbMicros(rendition.getUpdatedAt())
            );
            applyInitialEvidenceAndLifecycleFields(entity, rendition);
        }
        return toDomain(renditionRepository.saveAndFlush(entity));
    }

    @Override
    public Optional<MediaHlsVideoRendition> findById(UUID renditionId) {
        if (renditionId == null) {
            return Optional.empty();
        }
        return renditionRepository.findById(renditionId.toString())
                .map(JpaMediaHlsVideoRenditionAdapter::toDomain);
    }

    @Override
    @Transactional
    public Optional<MediaHlsVideoRendition> findByIdForUpdate(UUID renditionId) {
        if (renditionId == null) {
            return Optional.empty();
        }
        String idStr = renditionId.toString();
        evictFromL1BeforeCurrentRead(MediaHlsVideoRenditionJpaEntity.class, idStr);
        return renditionRepository.findByIdForUpdate(idStr)
                .map(JpaMediaHlsVideoRenditionAdapter::toDomain);
    }

    @Override
    @Transactional
    public List<MediaHlsVideoRendition> findByIdsForUpdateOrderByIdAsc(List<UUID> renditionIds) {
        if (renditionIds == null || renditionIds.isEmpty()) {
            return List.of();
        }
        List<String> sortedIds = renditionIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .sorted()
                .toList();
        if (sortedIds.isEmpty()) {
            return List.of();
        }
        for (String id : sortedIds) {
            evictFromL1BeforeCurrentRead(MediaHlsVideoRenditionJpaEntity.class, id);
        }
        return renditionRepository.findByIdsForUpdateOrderByIdAsc(sortedIds).stream()
                .map(JpaMediaHlsVideoRenditionAdapter::toDomain)
                .toList();
    }

    @Override
    public List<MediaHlsVideoRendition> findVerifiedByAssetAndSourceVersion(UUID assetId, UUID sourceVersionId) {
        if (assetId == null || sourceVersionId == null) {
            return List.of();
        }
        return renditionRepository.findVerifiedMetadataByAssetAndSourceVersion(
                        assetId.toString(),
                        sourceVersionId.toString()
                ).stream()
                .map(JpaMediaHlsVideoRenditionAdapter::toDomainFromProjection)
                .toList();
    }

    @Override
    public boolean existsByAssetId(UUID assetId) {
        return assetId != null && renditionRepository.existsByAssetId(assetId.toString());
    }

    @Override
    @Transactional
    public boolean existsByAssetIdForUpdate(UUID assetId) {
        if (assetId == null) {
            return false;
        }
        return !renditionRepository.findByAssetIdForUpdateOrderByIdAsc(
                assetId.toString(),
                PageRequest.of(0, 1)
        ).isEmpty();
    }

    @Override
    public boolean existsBySourceVersionId(UUID sourceVersionId) {
        return sourceVersionId != null && renditionRepository.existsBySourceVersionId(sourceVersionId.toString());
    }

    @Override
    @Transactional
    public MediaHlsPackageRenditionRef saveRef(MediaHlsPackageRenditionRef ref) {
        Objects.requireNonNull(ref, "ref cannot be null.");
        MediaHlsPackageRenditionRefJpaEntity entity = new MediaHlsPackageRenditionRefJpaEntity(
                ref.id().toString(),
                ref.packageId().toString(),
                ref.renditionId().toString(),
                ref.assetId().toString(),
                ref.sourceVersionId().toString(),
                ref.sourceVersionNumber(),
                ref.qualityTier(),
                ref.sortOrder(),
                ref.refRole().name(),
                ref.reservationToken(),
                JpaMediaHlsTrackPackageAdapter.toDbMicros(ref.createdAt())
        );
        return toDomainRef(refRepository.saveAndFlush(entity));
    }

    @Override
    public List<MediaHlsPackageRenditionRef> findRefsByPackageIdOrderBySortOrderAsc(UUID packageId) {
        if (packageId == null) {
            return List.of();
        }
        return refRepository.findByPackageIdOrderBySortOrderAsc(packageId.toString()).stream()
                .map(JpaMediaHlsVideoRenditionAdapter::toDomainRef)
                .toList();
    }

    @Override
    public java.util.Map<UUID, List<MediaHlsPackageRenditionRef>> findRefsByPackageIdsOrderBySortOrderAsc(
            java.util.Collection<UUID> packageIds
    ) {
        if (packageIds == null || packageIds.isEmpty()) {
            return java.util.Map.of();
        }
        List<String> idStrings = packageIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<UUID, List<MediaHlsPackageRenditionRef>> grouped = new java.util.LinkedHashMap<>();
        for (MediaHlsPackageRenditionRefJpaEntity entity :
                refRepository.findByPackageIdInOrderByPackageIdAscSortOrderAsc(idStrings)) {
            MediaHlsPackageRenditionRef domain = toDomainRef(entity);
            grouped.computeIfAbsent(domain.packageId(), k -> new java.util.ArrayList<>()).add(domain);
        }
        return grouped;
    }

    @Override
    @Transactional
    public List<MediaHlsPackageRenditionRef> findRefsByPackageIdForUpdateOrderBySortOrderAsc(UUID packageId) {
        if (packageId == null) {
            return List.of();
        }
        return refRepository.findByPackageIdForUpdateOrderBySortOrderAsc(packageId.toString()).stream()
                .map(e -> reloadLockedCurrentRead(e, MediaHlsPackageRenditionRefJpaEntity.class, e.getId()))
                .map(JpaMediaHlsVideoRenditionAdapter::toDomainRef)
                .toList();
    }

    @Override
    public List<MediaHlsPackageRenditionRef> findRefsByRenditionId(UUID renditionId) {
        if (renditionId == null) {
            return List.of();
        }
        return refRepository.findByRenditionIdOrderByCreatedAtAsc(renditionId.toString()).stream()
                .map(JpaMediaHlsVideoRenditionAdapter::toDomainRef)
                .toList();
    }

    @Override
    @Transactional
    public List<MediaHlsPackageRenditionRef> findRefsByRenditionIdForUpdateOrderByIdAsc(UUID renditionId) {
        if (renditionId == null) {
            return List.of();
        }
        return refRepository.findByRenditionIdForUpdateOrderByIdAsc(renditionId.toString()).stream()
                .map(e -> reloadLockedCurrentRead(e, MediaHlsPackageRenditionRefJpaEntity.class, e.getId()))
                .map(JpaMediaHlsVideoRenditionAdapter::toDomainRef)
                .toList();
    }

    /**
     * Flushes any pending unflushed dirty entity state belonging to the enclosing write transaction
     * BEFORE detaching a managed L1 entry for an authoritative InnoDB {@code FOR UPDATE} current read.
     *
     * <p>Guarantees two critical invariants simultaneously:
     * <ol>
     *     <li>Unflushed mutations made earlier in an enclosing atomic activation transaction are
     *     flushed into the current uncommitted MySQL transaction (never silently discarded by
     *     {@code detach}), and remain fully rollback-safe if the enclosing transaction aborts.</li>
     *     <li>Unmodified (clean) stale L1 entries loaded before a concurrent transaction committed a
     *     version bump trigger zero SQL during {@code flush()}, are then detached, and rehydrate
     *     freshly from InnoDB's current read without spurious {@code ObjectOptimisticLockingFailureException}.</li>
     * </ol>
     */
    private void flushPendingChangesIfInWriteTransaction() {
        if (entityManager != null
                && TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            entityManager.flush();
        }
    }

    private <T> void evictFromL1BeforeCurrentRead(Class<T> entityClass, String id) {
        if (entityManager != null && id != null) {
            flushPendingChangesIfInWriteTransaction();
            T ref = entityManager.getReference(entityClass, id);
            entityManager.detach(ref);
        }
    }

    /**
     * Flushes any pending write-transaction mutations, then detaches any pre-existing Hibernate L1
     * entry for an unversioned reference row and reloads it with {@link LockModeType#PESSIMISTIC_WRITE}
     * so stale L1 fields cannot survive a current read while pending changes are preserved.
     */
    private <T> T reloadLockedCurrentRead(T entity, Class<T> entityClass, String id) {
        if (entityManager != null && entity != null && entityManager.contains(entity)) {
            flushPendingChangesIfInWriteTransaction();
            entityManager.detach(entity);
            T reloaded = entityManager.find(entityClass, id, LockModeType.PESSIMISTIC_WRITE);
            return reloaded != null ? reloaded : entity;
        }
        return entity;
    }

    @Override
    public long countRefsByRenditionId(UUID renditionId) {
        if (renditionId == null) {
            return 0L;
        }
        return refRepository.countByRenditionId(renditionId.toString());
    }

    @Override
    @Transactional
    public int updateRefRoleForPackage(
            UUID packageId,
            HlsPackageRenditionRefRole newRole,
            String newReservationToken
    ) {
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(newRole, "newRole cannot be null.");
        int updated = refRepository.updateRoleForPackage(packageId.toString(), newRole.name(), newReservationToken);
        evictPackageRefsFromL1AfterBulkDml(packageId.toString());
        return updated;
    }

    @Override
    @Transactional
    public int deleteRefsByPackageId(UUID packageId) {
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        int deleted = refRepository.deleteByPackageId(packageId.toString());
        evictPackageRefsFromL1AfterBulkDml(packageId.toString());
        return deleted;
    }

    @Override
    @Transactional
    public int deleteRef(UUID packageId, UUID renditionId) {
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(renditionId, "renditionId cannot be null.");
        int deleted = refRepository.deleteByPackageIdAndRenditionId(packageId.toString(), renditionId.toString());
        evictPackageRefsFromL1AfterBulkDml(packageId.toString());
        return deleted;
    }

    /**
     * Detaches ONLY {@link MediaHlsPackageRenditionRefJpaEntity} rows for {@code packageId} from
     * Hibernate's L1 cache after a bulk JPQL {@code @Modifying(flushAutomatically = true)} DML
     * statement, preventing stale L1 {@code refRole} reads in the same transaction without clearing
     * unrelated managed entities.
     */
    private void evictPackageRefsFromL1AfterBulkDml(String packageId) {
        if (entityManager == null || packageId == null) {
            return;
        }
        try {
            SessionImplementor session = entityManager.unwrap(SessionImplementor.class);
            if (session != null && session.getPersistenceContextInternal() != null) {
                List<Object> toDetach = new ArrayList<>();
                for (Object managed : session.getPersistenceContextInternal().getEntitiesByKey().values()) {
                    if (managed instanceof MediaHlsPackageRenditionRefJpaEntity ref
                            && packageId.equals(ref.getPackageId())) {
                        toDetach.add(managed);
                    }
                }
                for (Object managed : toDetach) {
                    entityManager.detach(managed);
                }
            }
        } catch (RuntimeException ignored) {
            // Non-Hibernate or mock EntityManager: no-op.
        }
    }

    @Override
    public Optional<PackageRetentionSnapshot> findPackageRetentionMetadata(UUID packageId) {
        if (packageId == null) {
            return Optional.empty();
        }
        return trackPackageRepository.findRetentionMetadataById(packageId.toString())
                .map(p -> new PackageRetentionSnapshot(
                        UUID.fromString(p.getId()),
                        p.getStatus(),
                        p.getSupersededAt(),
                        p.getPurgeAfter()
                ));
    }

    @Override
    @Transactional
    public Optional<PackageRetentionSnapshot> findPackageRetentionMetadataForUpdate(UUID packageId) {
        if (packageId == null) {
            return Optional.empty();
        }
        String idStr = packageId.toString();
        evictFromL1BeforeCurrentRead(MediaHlsTrackPackageJpaEntity.class, idStr);
        return trackPackageRepository.findByIdForUpdate(idStr)
                .map(e -> new PackageRetentionSnapshot(
                        UUID.fromString(e.getId()),
                        e.getStatus(),
                        e.getSupersededAt(),
                        e.getPurgeAfter()
                ));
    }

    @Override
    public AssetRenditionStorageSnapshot summarizeStorageByAssetId(UUID assetId) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        String assetIdStr = assetId.toString();

        long verifiedUniqueBytes = 0L;
        long stagingKnownBytes = 0L;
        long stagingUnknownCount = 0L;
        long missingBytes = 0L;
        long missingCount = 0L;
        long pendingPurgeBytes = 0L;
        long purgedHistoricalBytes = 0L;
        long verifiedCount = 0L;

        // Query 1: Bounded rendition status aggregate
        for (var row : renditionRepository.summarizeByAssetIdGroupedByStatus(assetIdStr)) {
            HlsVideoRenditionStatus st = HlsVideoRenditionStatus.valueOf(row.getStatus());
            long bytes = row.getTotalBytes() != null ? row.getTotalBytes() : 0L;
            if (st == HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
                verifiedUniqueBytes += bytes;
                verifiedCount += row.getRenditionCount();
            } else if (st == HlsVideoRenditionStatus.STAGING) {
                stagingKnownBytes += bytes;
                stagingUnknownCount += row.getUnknownSizeCount();
            } else if (st == HlsVideoRenditionStatus.MISSING_UNVERIFIED) {
                missingBytes += bytes;
                missingCount += row.getRenditionCount();
            } else if (st == HlsVideoRenditionStatus.DELETION_RESERVED
                    || st == HlsVideoRenditionStatus.PURGING
                    || st == HlsVideoRenditionStatus.FAILED_ABANDONED) {
                pendingPurgeBytes += bytes;
            } else if (st == HlsVideoRenditionStatus.PURGED) {
                purgedHistoricalBytes += bytes;
            }
        }

        long logicalReferencedBytes = 0L;
        long activeRefCount = 0L;
        long rollbackRefCount = 0L;
        long inProgressRefCount = 0L;

        // Query 2: Bounded package-reference logical aggregate
        for (var refRow : refRepository.summarizeRefLogicalStorageByAssetId(assetIdStr)) {
            HlsPackageRenditionRefRole role = HlsPackageRenditionRefRole.valueOf(refRow.getRefRole());
            long bytes = refRow.getLogicalBytes() != null ? refRow.getLogicalBytes() : 0L;
            logicalReferencedBytes += bytes;
            if (role == HlsPackageRenditionRefRole.ACTIVE_PACKAGE) {
                activeRefCount += refRow.getRefCount();
            } else if (role == HlsPackageRenditionRefRole.ROLLBACK_RETAINED) {
                rollbackRefCount += refRow.getRefCount();
            } else if (role == HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION) {
                inProgressRefCount += refRow.getRefCount();
            }
        }

        // Query 3: Rollback-only unique subset of verified renditions
        Long rollbackOnlyRaw = renditionRepository.sumRollbackOnlyUniqueRenditionBytesByAssetId(assetIdStr);
        long rollbackOnlyBytes = rollbackOnlyRaw != null ? rollbackOnlyRaw : 0L;

        // Query 4: Hybrid track packages separated by mode and whether they reference shared renditions (ONLY_FULL_GROUP_BY-safe)
        long exclusiveLegacyVideoPackageBytes = 0L;
        long sharedRefVideoPackageManifestBytes = 0L;
        long audioOwnedBytes = 0L;
        for (var pkgRow : trackPackageRepository.summarizeNonPurgedBytesByAssetIdGroupedByMode(assetIdStr)) {
            long exclBytes = pkgRow.getExclusiveBytes() != null ? pkgRow.getExclusiveBytes() : 0L;
            long sharedBytes = pkgRow.getSharedRefBytes() != null ? pkgRow.getSharedRefBytes() : 0L;
            if ("VIDEO_ONLY".equals(pkgRow.getPackageMode())) {
                exclusiveLegacyVideoPackageBytes += exclBytes;
                sharedRefVideoPackageManifestBytes += sharedBytes;
            } else if ("AUDIO_ONLY".equals(pkgRow.getPackageMode())) {
                audioOwnedBytes += exclBytes + sharedBytes;
            }
        }

        // Query 5: Legacy combined HLS packages (media_video_hls_packages)
        long legacyCombinedBytes = 0L;
        if (legacyCombinedPackageRepository != null) {
            Long rawLegacy = legacyCombinedPackageRepository.sumNonPurgedBytesByAssetId(assetIdStr);
            legacyCombinedBytes = rawLegacy != null ? rawLegacy : 0L;
        }

        return new AssetRenditionStorageSnapshot(
                verifiedUniqueBytes,
                logicalReferencedBytes,
                rollbackOnlyBytes,
                stagingKnownBytes,
                stagingUnknownCount,
                missingBytes,
                missingCount,
                pendingPurgeBytes,
                purgedHistoricalBytes,
                exclusiveLegacyVideoPackageBytes,
                sharedRefVideoPackageManifestBytes,
                legacyCombinedBytes,
                audioOwnedBytes,
                verifiedCount,
                activeRefCount,
                rollbackRefCount,
                inProgressRefCount
        );
    }

    private static void enforceExistingRowImmutabilityAndTransition(
            MediaHlsVideoRenditionJpaEntity existing,
            MediaHlsVideoRendition incoming
    ) {
        if (incoming.getPersistenceVersion() == null
                || existing.getPersistenceVersion() != incoming.getPersistenceVersion().longValue()) {
            throw new OptimisticLockingFailureException(
                    "Stale or missing persistence version for MediaHlsVideoRendition [" + existing.getId()
                            + "]: expected " + incoming.getPersistenceVersion()
                            + ", actual " + existing.getPersistenceVersion() + "."
            );
        }

        // 1. Immutable identity columns MUST NEVER change
        if (!Objects.equals(existing.getRenditionUuid(), incoming.getRenditionUuid().toString())
                || !Objects.equals(existing.getAssetId(), incoming.getAssetId().toString())
                || !Objects.equals(existing.getSourceVersionId(), incoming.getSourceVersionId().toString())
                || existing.getSourceVersionNumber() != incoming.getSourceVersionNumber()
                || !Objects.equals(existing.getSourceContentSha256(), incoming.getSourceContentSha256().value())
                || !Objects.equals(existing.getQualityTier(), incoming.getQualityTier())
                || !Objects.equals(existing.getEncodingProfile(), incoming.getEncodingProfile().id())
                || !Objects.equals(existing.getEffectiveX264Preset(), incoming.getEffectiveX264Preset())
                || existing.getEffectiveSegmentDurationSeconds() != incoming.getEffectiveSegmentDurationSeconds()
                || !Objects.equals(existing.getVisibilityScope(), incoming.getVisibilityScope().name())
                || !Objects.equals(existing.getStorageProviderId(), incoming.getStorageProviderId().value())
                || !Objects.equals(existing.getStorageBucketName(), incoming.getStorageBucketName())
                || !Objects.equals(existing.getRenditionPrefix(), incoming.getRenditionPrefix().value())
                || !Objects.equals(existing.getPlaylistKey(), incoming.getPlaylistKey().value())
                || !Objects.equals(existing.getInitSegmentKey(), incoming.getInitSegmentKey().value())) {
            throw new IllegalStateException(
                    "Immutable identity fields cannot be modified on existing MediaHlsVideoRendition ["
                            + existing.getId() + "]."
            );
        }

        // 2. Projection without full inventory MUST NEVER overwrite existing authoritative inventory
        if (existing.getObjectsManifestJson() != null && incoming.getObjectsManifestJson() == null) {
            throw new IllegalStateException(
                    "Refusing to overwrite authoritative objectsManifestJson on MediaHlsVideoRendition ["
                            + existing.getId() + "] with a lightweight projection."
            );
        }

        // 3. Enforce legal lifecycle transitions (no resurrection of PURGED, MISSING_UNVERIFIED, etc.)
        HlsVideoRenditionStatus from = HlsVideoRenditionStatus.valueOf(existing.getStatus());
        HlsVideoRenditionStatus to = incoming.getStatus();
        if (!isPermittedPersistenceTransition(from, to)) {
            throw new IllegalStateException(
                    "Illegal persistence lifecycle transition for MediaHlsVideoRendition [" + existing.getId()
                            + "]: " + from + " -> " + to + "."
            );
        }

        // 3b. Permit fenced attemptFenceToken rotation ONLY for legitimate STAGING-to-STAGING ownership transfer
        if (!Objects.equals(existing.getAttemptFenceToken(), incoming.getAttemptFenceToken())) {
            if (from != HlsVideoRenditionStatus.STAGING || to != HlsVideoRenditionStatus.STAGING) {
                throw new IllegalStateException(
                        "Immutable attemptFenceToken cannot be modified outside STAGING-to-STAGING ownership transfer on MediaHlsVideoRendition ["
                                + existing.getId() + "] (" + from + " -> " + to + ")."
                );
            }
        }

        // 4. Once verified (or past STAGING), verified evidence columns are strictly immutable
        if (from != HlsVideoRenditionStatus.STAGING) {
            if (!Objects.equals(existing.getInitSegmentSha256(), hashOrNull(incoming.getInitSegmentSha256()))
                    || !Objects.equals(existing.getActualCodecString(), incoming.getActualCodecString())
                    || !Objects.equals(existing.getActualWidth(), incoming.getActualWidth())
                    || !Objects.equals(existing.getActualHeight(), incoming.getActualHeight())
                    || !Objects.equals(existing.getActualFrameRate(), incoming.getActualFrameRate())
                    || !Objects.equals(existing.getActualH264Profile(), incoming.getActualH264Profile())
                    || !Objects.equals(existing.getActualH264Level(), incoming.getActualH264Level())
                    || !Objects.equals(existing.getVerifiedMaxRefFrames(), incoming.getVerifiedMaxRefFrames())
                    || !Objects.equals(existing.getBitstreamProvenance(), enumNameOrNull(incoming.getBitstreamProvenance()))
                    || !Objects.equals(existing.getColorMetadataJson(), incoming.getColorMetadataJson())
                    || !Objects.equals(existing.getSegmentCount(), incoming.getSegmentCount())
                    || !Objects.equals(existing.getDurationSeconds(), incoming.getDurationSeconds())
                    || !Objects.equals(existing.getSegmentTimelineDigestSha256(), hashOrNull(incoming.getSegmentTimelineDigestSha256()))
                    || !Objects.equals(existing.getInventoryDigestSha256(), hashOrNull(incoming.getInventoryDigestSha256()))
                    || !Objects.equals(existing.getPeakBitrateBps(), incoming.getPeakBitrateBps())
                    || !Objects.equals(existing.getAverageBitrateBps(), incoming.getAverageBitrateBps())
                    || !Objects.equals(existing.getTotalSizeBytes(), incoming.getTotalSizeBytes())
                    || !Objects.equals(existing.getObjectCount(), incoming.getObjectCount())
                    || !Objects.equals(existing.getObjectsManifestJson(), incoming.getObjectsManifestJson())
                    || !Objects.equals(
                            JpaMediaHlsTrackPackageAdapter.toDbMicros(existing.getVerifiedAt()),
                            JpaMediaHlsTrackPackageAdapter.toDbMicros(incoming.getVerifiedAt()))) {
                throw new IllegalStateException(
                        "Verified evidence metadata is immutable after STAGING on MediaHlsVideoRendition ["
                                + existing.getId() + "]."
                );
            }
        }
    }

    private static boolean isPermittedPersistenceTransition(
            HlsVideoRenditionStatus from,
            HlsVideoRenditionStatus to
    ) {
        if (from == to) {
            return from != HlsVideoRenditionStatus.PURGED;
        }
        return switch (from) {
            case STAGING -> to == HlsVideoRenditionStatus.VERIFIED_AVAILABLE
                    || to == HlsVideoRenditionStatus.FAILED_ABANDONED
                    || to == HlsVideoRenditionStatus.MISSING_UNVERIFIED;
            case VERIFIED_AVAILABLE -> to == HlsVideoRenditionStatus.DELETION_RESERVED
                    || to == HlsVideoRenditionStatus.MISSING_UNVERIFIED;
            case FAILED_ABANDONED, MISSING_UNVERIFIED -> to == HlsVideoRenditionStatus.DELETION_RESERVED;
            case DELETION_RESERVED -> to == HlsVideoRenditionStatus.PURGING
                    || to == HlsVideoRenditionStatus.MISSING_UNVERIFIED;
            case PURGING -> to == HlsVideoRenditionStatus.PURGED
                    || to == HlsVideoRenditionStatus.DELETION_RESERVED
                    || to == HlsVideoRenditionStatus.MISSING_UNVERIFIED;
            case PURGED -> false;
        };
    }

    private static void applyAllowedUpdateFields(
            MediaHlsVideoRenditionJpaEntity entity,
            MediaHlsVideoRendition domain
    ) {
        HlsVideoRenditionStatus prior = HlsVideoRenditionStatus.valueOf(entity.getStatus());
        if (prior == HlsVideoRenditionStatus.STAGING) {
            applyInitialEvidenceAndLifecycleFields(entity, domain);
        } else {
            // Strictly lifecycle & deletion-fencing columns only; verified evidence untouched
            entity.setStatus(domain.getStatus().name());
            entity.setDeletionFenceToken(domain.getDeletionFenceToken());
            entity.setDeletionReservedAt(JpaMediaHlsTrackPackageAdapter.toDbMicros(domain.getDeletionReservedAt()));
            entity.setDeletionClaimExpiresAt(JpaMediaHlsTrackPackageAdapter.toDbMicros(domain.getDeletionClaimExpiresAt()));
            entity.setPurgedAt(JpaMediaHlsTrackPackageAdapter.toDbMicros(domain.getPurgedAt()));
            entity.setLastFailureReason(domain.getLastFailureReason());
            entity.setUpdatedAt(JpaMediaHlsTrackPackageAdapter.toDbMicros(domain.getUpdatedAt()));
        }
    }

    private static void applyInitialEvidenceAndLifecycleFields(
            MediaHlsVideoRenditionJpaEntity entity,
            MediaHlsVideoRendition domain
    ) {
        entity.setInitSegmentSha256(hashOrNull(domain.getInitSegmentSha256()));
        entity.setActualCodecString(domain.getActualCodecString());
        entity.setActualWidth(domain.getActualWidth());
        entity.setActualHeight(domain.getActualHeight());
        entity.setActualFrameRate(domain.getActualFrameRate());
        entity.setActualH264Profile(domain.getActualH264Profile());
        entity.setActualH264Level(domain.getActualH264Level());
        entity.setVerifiedMaxRefFrames(domain.getVerifiedMaxRefFrames());
        entity.setBitstreamProvenance(enumNameOrNull(domain.getBitstreamProvenance()));
        entity.setColorMetadataJson(domain.getColorMetadataJson());
        entity.setSegmentCount(domain.getSegmentCount());
        entity.setDurationSeconds(domain.getDurationSeconds());
        entity.setSegmentTimelineDigestSha256(hashOrNull(domain.getSegmentTimelineDigestSha256()));
        entity.setInventoryDigestSha256(hashOrNull(domain.getInventoryDigestSha256()));
        entity.setPeakBitrateBps(domain.getPeakBitrateBps());
        entity.setAverageBitrateBps(domain.getAverageBitrateBps());
        entity.setTotalSizeBytes(domain.getTotalSizeBytes());
        entity.setObjectCount(domain.getObjectCount());
        entity.setObjectsManifestJson(domain.getObjectsManifestJson());
        entity.setStatus(domain.getStatus().name());
        entity.setAttemptFenceToken(domain.getAttemptFenceToken());
        entity.setDeletionFenceToken(domain.getDeletionFenceToken());
        entity.setDeletionReservedAt(JpaMediaHlsTrackPackageAdapter.toDbMicros(domain.getDeletionReservedAt()));
        entity.setDeletionClaimExpiresAt(JpaMediaHlsTrackPackageAdapter.toDbMicros(domain.getDeletionClaimExpiresAt()));
        entity.setVerifiedAt(JpaMediaHlsTrackPackageAdapter.toDbMicros(domain.getVerifiedAt()));
        entity.setPurgedAt(JpaMediaHlsTrackPackageAdapter.toDbMicros(domain.getPurgedAt()));
        entity.setLastFailureReason(domain.getLastFailureReason());
        entity.setUpdatedAt(JpaMediaHlsTrackPackageAdapter.toDbMicros(domain.getUpdatedAt()));
    }

    private static String hashOrNull(ContentHash h) {
        return h != null ? h.value() : null;
    }

    private static String enumNameOrNull(Enum<?> e) {
        return e != null ? e.name() : null;
    }

    private static MediaHlsVideoRendition toDomain(MediaHlsVideoRenditionJpaEntity e) {
        return MediaHlsVideoRendition.reconstitute(
                UUID.fromString(e.getId()),
                UUID.fromString(e.getRenditionUuid()),
                UUID.fromString(e.getAssetId()),
                UUID.fromString(e.getSourceVersionId()),
                e.getSourceVersionNumber(),
                ContentHash.of(e.getSourceContentSha256()),
                e.getQualityTier(),
                HlsEncodingProfile.parseRequired(e.getEncodingProfile()),
                e.getEffectiveX264Preset(),
                e.getEffectiveSegmentDurationSeconds(),
                HlsRenditionVisibilityScope.valueOf(e.getVisibilityScope()),
                StorageProviderId.of(e.getStorageProviderId()),
                e.getStorageBucketName(),
                StorageKey.of(e.getRenditionPrefix()),
                StorageKey.of(e.getPlaylistKey()),
                StorageKey.of(e.getInitSegmentKey()),
                e.getAttemptFenceToken(),
                e.getInitSegmentSha256() != null ? ContentHash.of(e.getInitSegmentSha256()) : null,
                e.getActualCodecString(),
                e.getActualWidth(),
                e.getActualHeight(),
                e.getActualFrameRate(),
                e.getActualH264Profile(),
                e.getActualH264Level(),
                e.getVerifiedMaxRefFrames(),
                e.getBitstreamProvenance() != null ? HlsBitstreamProvenance.valueOf(e.getBitstreamProvenance()) : null,
                e.getColorMetadataJson(),
                e.getSegmentCount(),
                e.getDurationSeconds(),
                e.getSegmentTimelineDigestSha256() != null ? ContentHash.of(e.getSegmentTimelineDigestSha256()) : null,
                e.getInventoryDigestSha256() != null ? ContentHash.of(e.getInventoryDigestSha256()) : null,
                e.getPeakBitrateBps(),
                e.getAverageBitrateBps(),
                e.getTotalSizeBytes(),
                e.getObjectCount(),
                e.getObjectsManifestJson(),
                e.getVerifiedAt(),
                HlsVideoRenditionStatus.valueOf(e.getStatus()),
                e.getDeletionFenceToken(),
                e.getDeletionReservedAt(),
                e.getDeletionClaimExpiresAt(),
                e.getPurgedAt(),
                e.getLastFailureReason(),
                e.getCreatedAt(),
                e.getUpdatedAt(),
                e.getPersistenceVersion()
        );
    }

    private static MediaHlsVideoRendition toDomainFromProjection(
            SpringDataMediaHlsVideoRenditionJpaRepository.RenditionMetadataProjection p
    ) {
        return MediaHlsVideoRendition.reconstitute(
                UUID.fromString(p.getId()),
                UUID.fromString(p.getRenditionUuid()),
                UUID.fromString(p.getAssetId()),
                UUID.fromString(p.getSourceVersionId()),
                p.getSourceVersionNumber(),
                ContentHash.of(p.getSourceContentSha256()),
                p.getQualityTier(),
                HlsEncodingProfile.parseRequired(p.getEncodingProfile()),
                p.getEffectiveX264Preset(),
                p.getEffectiveSegmentDurationSeconds(),
                HlsRenditionVisibilityScope.valueOf(p.getVisibilityScope()),
                StorageProviderId.of(p.getStorageProviderId()),
                p.getStorageBucketName(),
                StorageKey.of(p.getRenditionPrefix()),
                StorageKey.of(p.getPlaylistKey()),
                StorageKey.of(p.getInitSegmentKey()),
                p.getAttemptFenceToken(),
                p.getInitSegmentSha256() != null ? ContentHash.of(p.getInitSegmentSha256()) : null,
                p.getActualCodecString(),
                p.getActualWidth(),
                p.getActualHeight(),
                p.getActualFrameRate(),
                p.getActualH264Profile(),
                p.getActualH264Level(),
                p.getVerifiedMaxRefFrames(),
                p.getBitstreamProvenance() != null ? HlsBitstreamProvenance.valueOf(p.getBitstreamProvenance()) : null,
                p.getColorMetadataJson(),
                p.getSegmentCount(),
                p.getDurationSeconds(),
                p.getSegmentTimelineDigestSha256() != null ? ContentHash.of(p.getSegmentTimelineDigestSha256()) : null,
                p.getInventoryDigestSha256() != null ? ContentHash.of(p.getInventoryDigestSha256()) : null,
                p.getPeakBitrateBps(),
                p.getAverageBitrateBps(),
                p.getTotalSizeBytes(),
                p.getObjectCount(),
                null,
                p.getVerifiedAt(),
                HlsVideoRenditionStatus.valueOf(p.getStatus()),
                p.getDeletionFenceToken(),
                p.getDeletionReservedAt(),
                p.getDeletionClaimExpiresAt(),
                p.getPurgedAt(),
                p.getLastFailureReason(),
                p.getCreatedAt(),
                p.getUpdatedAt(),
                p.getPersistenceVersion()
        );
    }

    private static MediaHlsPackageRenditionRef toDomainRef(MediaHlsPackageRenditionRefJpaEntity e) {
        return new MediaHlsPackageRenditionRef(
                UUID.fromString(e.getId()),
                UUID.fromString(e.getPackageId()),
                UUID.fromString(e.getRenditionId()),
                UUID.fromString(e.getAssetId()),
                UUID.fromString(e.getSourceVersionId()),
                e.getSourceVersionNumber(),
                e.getQualityTier(),
                e.getSortOrder(),
                HlsPackageRenditionRefRole.valueOf(e.getRefRole()),
                e.getReservationToken(),
                e.getCreatedAt()
        );
    }
}
