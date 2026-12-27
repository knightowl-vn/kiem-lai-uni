package com.universe.media.infrastructure.persistence;

import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackageBatchReadPort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

@Component
@Transactional(readOnly = true)
public class JpaMediaHlsTrackPackageAdapter implements MediaHlsTrackPackagePort, MediaHlsTrackPackageBatchReadPort {

    public static final int MAX_ENQUEUE_CONCURRENCY_ATTEMPTS = 5;

    private final SpringDataMediaHlsTrackPackageJpaRepository packageRepository;
    private final SpringDataMediaHlsTrackRevocationOutboxJpaRepository outboxRepository;
    private final SpringDataMediaHlsAudioBindingHistoryJpaRepository audioBindingHistoryRepository;
    private final TransactionTemplate writeTransactionTemplate;

    @PersistenceContext
    private EntityManager entityManager;

    public JpaMediaHlsTrackPackageAdapter(
            SpringDataMediaHlsTrackPackageJpaRepository packageRepository,
            SpringDataMediaHlsTrackRevocationOutboxJpaRepository outboxRepository
    ) {
        this(packageRepository, outboxRepository, null, (PlatformTransactionManager) null);
    }

    @Autowired
    public JpaMediaHlsTrackPackageAdapter(
            SpringDataMediaHlsTrackPackageJpaRepository packageRepository,
            SpringDataMediaHlsTrackRevocationOutboxJpaRepository outboxRepository,
            ObjectProvider<SpringDataMediaHlsAudioBindingHistoryJpaRepository> audioBindingHistoryRepositoryProvider,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        this(
                packageRepository,
                outboxRepository,
                audioBindingHistoryRepositoryProvider != null ? audioBindingHistoryRepositoryProvider.getIfAvailable() : null,
                transactionManagerProvider != null ? transactionManagerProvider.getIfAvailable() : null
        );
    }

    public JpaMediaHlsTrackPackageAdapter(
            SpringDataMediaHlsTrackPackageJpaRepository packageRepository,
            SpringDataMediaHlsTrackRevocationOutboxJpaRepository outboxRepository,
            PlatformTransactionManager transactionManager
    ) {
        this(packageRepository, outboxRepository, null, transactionManager);
    }

    public JpaMediaHlsTrackPackageAdapter(
            SpringDataMediaHlsTrackPackageJpaRepository packageRepository,
            SpringDataMediaHlsTrackRevocationOutboxJpaRepository outboxRepository,
            SpringDataMediaHlsAudioBindingHistoryJpaRepository audioBindingHistoryRepository,
            PlatformTransactionManager transactionManager
    ) {
        this.packageRepository = Objects.requireNonNull(packageRepository, "packageRepository cannot be null.");
        this.outboxRepository = Objects.requireNonNull(outboxRepository, "outboxRepository cannot be null.");
        this.audioBindingHistoryRepository = audioBindingHistoryRepository;
        if (transactionManager != null) {
            TransactionTemplate tt = new TransactionTemplate(transactionManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            this.writeTransactionTemplate = tt;
        } else {
            this.writeTransactionTemplate = null;
        }
    }

    /**
     * Canonicalizes timestamps to MySQL {@code DATETIME(6)} microsecond resolution prior to persistence
     * and equality comparison, preventing cross-transaction nanosecond truncation/rounding drift.
     * Note: actual multi-instance MySQL 8.x round-trip concurrency remains an owner DB integration gate.
     */
    public static Instant toDbMicros(Instant instant) {
        return instant == null ? null : instant.truncatedTo(ChronoUnit.MICROS);
    }

    @Override
    public Optional<TrackPackageRecord> findReadyPackage(
            UUID assetId,
            int sourceVersionNumber,
            HlsPackageMode packageMode,
            HlsStorageDestination destination
    ) {
        if (assetId == null || packageMode == null || destination == null) {
            return Optional.empty();
        }
        if (sourceVersionNumber <= 0) {
            throw new IllegalArgumentException(
                    "sourceVersionNumber must be explicitly pinned (>= 1); got: " + sourceVersionNumber
            );
        }
        return packageRepository.findReadyPackageMetadata(
                        assetId.toString(),
                        sourceVersionNumber,
                        packageMode.name(),
                        destination.name()
                ).stream()
                .findFirst()
                .map(JpaMediaHlsTrackPackageAdapter::toMetadataRecord);
    }

    @Override
    public List<TrackPackageRecord> findReadyPackagesByAssetIds(
            java.util.Collection<UUID> assetIds,
            HlsPackageMode packageMode,
            HlsStorageDestination destination
    ) {
        if (assetIds == null || assetIds.isEmpty() || packageMode == null || destination == null) {
            return List.of();
        }
        List<String> idStrings = assetIds.stream()
                .filter(Objects::nonNull)
                .map(UUID::toString)
                .distinct()
                .toList();
        if (idStrings.isEmpty()) {
            return List.of();
        }
        return packageRepository.findReadyPackageMetadataByAssetIds(
                        idStrings,
                        packageMode.name(),
                        destination.name()
                ).stream()
                .map(JpaMediaHlsTrackPackageAdapter::toMetadataRecord)
                .toList();
    }

    /**
     * Full read of a pinned READY track package INCLUDING {@code artifacts_manifest_json},
     * reserved for verification, lifecycle copy, and cleanup callers that require the manifest payload.
     */
    public Optional<TrackPackageRecord> findReadyPackageWithArtifactsManifest(
            UUID assetId,
            int sourceVersionNumber,
            HlsPackageMode packageMode,
            HlsStorageDestination destination
    ) {
        if (assetId == null || packageMode == null || destination == null) {
            return Optional.empty();
        }
        if (sourceVersionNumber <= 0) {
            throw new IllegalArgumentException(
                    "sourceVersionNumber must be explicitly pinned (>= 1); got: " + sourceVersionNumber
            );
        }
        return packageRepository.findReadyPackages(
                        assetId.toString(),
                        packageMode.name(),
                        destination.name()
                ).stream()
                .filter(e -> e.getSourceVersionNumber() == sourceVersionNumber)
                .findFirst()
                .map(JpaMediaHlsTrackPackageAdapter::toRecord);
    }

    @Override
    public Optional<TrackPackageRecord> findById(UUID packageId) {
        if (packageId == null) {
            return Optional.empty();
        }
        return packageRepository.findById(packageId.toString())
                .map(JpaMediaHlsTrackPackageAdapter::toRecord);
    }

    @Override
    @Transactional
    public Optional<TrackPackageRecord> findReadyPackageForUpdate(
            UUID assetId,
            int sourceVersionNumber,
            HlsPackageMode packageMode,
            HlsStorageDestination destination
    ) {
        if (assetId == null || packageMode == null || destination == null) {
            return Optional.empty();
        }
        if (sourceVersionNumber <= 0) {
            throw new IllegalArgumentException(
                    "sourceVersionNumber must be explicitly pinned (>= 1); got: " + sourceVersionNumber
            );
        }
        evictTrackPackagesFromL1BeforeCurrentRead();
        return packageRepository.findReadyPackagesForUpdate(
                        assetId.toString(),
                        sourceVersionNumber,
                        packageMode.name(),
                        destination.name()
                ).stream()
                .findFirst()
                .map(JpaMediaHlsTrackPackageAdapter::toRecord);
    }

    @Override
    public boolean hasAnyPublicPackageExposure(UUID assetId) {
        if (assetId == null) {
            return false;
        }
        return packageRepository.existsByAssetIdAndPackageModeAndStorageDestinationAndStatusIn(
                assetId.toString(),
                HlsPackageMode.AUDIO_ONLY.name(),
                HlsStorageDestination.PUBLIC_HLS.name(),
                List.of("READY", "SUPERSEDED", "PURGING")
        );
    }

    @Override
    public boolean existsByAssetId(UUID assetId) {
        if (assetId == null) {
            return false;
        }
        return packageRepository.existsByAssetId(assetId.toString());
    }

    @Override
    public boolean existsAudioPackageTargetingVideoAsset(UUID videoAssetId) {
        if (videoAssetId == null) {
            return false;
        }
        return packageRepository.existsAudioPackageTargetingVideoAsset(videoAssetId.toString());
    }

    @Override
    public boolean existsReadyAudioPackageTargetingVideoPackage(UUID targetVideoPackageId) {
        if (targetVideoPackageId == null) {
            return false;
        }
        return packageRepository.existsByTargetVideoPackageIdAndPackageModeAndStatus(
                targetVideoPackageId.toString(),
                HlsPackageMode.AUDIO_ONLY.name(),
                "READY"
        );
    }

    @Override
    @Transactional
    public List<TrackPackageRecord> findByAssetIdForUpdateOrderByIdAsc(UUID assetId) {
        if (assetId == null) {
            return List.of();
        }
        evictTrackPackagesFromL1BeforeCurrentRead();
        return packageRepository.findByAssetIdForUpdateOrderByIdAsc(assetId.toString()).stream()
                .map(JpaMediaHlsTrackPackageAdapter::toRecord)
                .toList();
    }

    @Override
    @Transactional
    public TrackPackageRecord saveNewReadyPackage(TrackPackageRecord record) {
        Objects.requireNonNull(record, "record cannot be null.");
        Instant createdAt = toDbMicros(record.createdAt());
        Instant verifiedAt = toDbMicros(record.verifiedAt());
        Instant readyAt = toDbMicros(record.readyAt());
        MediaHlsTrackPackageJpaEntity entity = new MediaHlsTrackPackageJpaEntity(
                record.id().toString(),
                record.assetId().toString(),
                record.sourceVersionId().toString(),
                record.sourceVersionNumber(),
                record.packageUuid().toString(),
                record.packageMode().name(),
                record.destination().name(),
                record.storageProviderId(),
                record.storageBucketName(),
                record.basePrefix(),
                record.entryManifestKey(),
                record.targetVideoPackageId() != null ? record.targetVideoPackageId().toString() : null,
                record.segmentDurationSeconds(),
                "READY",
                createdAt
        );
        entity.setEntryManifestSha256(record.entryManifestSha256());
        entity.setEncodingProfile(record.encodingProfile());
        entity.setEffectiveX264Preset(record.effectiveX264Preset());
        entity.setStorageLayout(record.storageLayout() != null ? record.storageLayout().name() : null);
        entity.setDurationSeconds(record.durationSeconds());
        entity.setSampleRateHz(record.sampleRateHz());
        entity.setChannels(record.channels());
        entity.setRenditionsJson(record.renditionsJson());
        entity.setArtifactsManifestJson(record.artifactsManifestJson());
        entity.setTotalSizeBytes(record.totalSizeBytes());
        entity.setObjectCount(record.objectCount());
        entity.setVerifiedAt(verifiedAt);
        entity.setReadyAt(readyAt);
        entity.setUpdatedAt(readyAt != null ? readyAt : createdAt);
        return toRecord(packageRepository.saveAndFlush(entity));
    }

    @Override
    @Transactional
    public TrackPackageRecord saveNewProcessingPackage(TrackPackageRecord record) {
        Objects.requireNonNull(record, "record cannot be null.");
        Instant createdAt = toDbMicros(record.createdAt());
        MediaHlsTrackPackageJpaEntity entity = new MediaHlsTrackPackageJpaEntity(
                record.id().toString(),
                record.assetId().toString(),
                record.sourceVersionId().toString(),
                record.sourceVersionNumber(),
                record.packageUuid().toString(),
                record.packageMode().name(),
                record.destination().name(),
                record.storageProviderId(),
                record.storageBucketName(),
                record.basePrefix(),
                record.entryManifestKey(),
                record.targetVideoPackageId() != null ? record.targetVideoPackageId().toString() : null,
                record.segmentDurationSeconds(),
                "PROCESSING",
                createdAt
        );
        entity.setEntryManifestSha256(record.entryManifestSha256());
        entity.setEncodingProfile(record.encodingProfile());
        entity.setEffectiveX264Preset(record.effectiveX264Preset());
        entity.setStorageLayout(record.storageLayout() != null ? record.storageLayout().name() : null);
        entity.setDurationSeconds(record.durationSeconds());
        entity.setSampleRateHz(record.sampleRateHz());
        entity.setChannels(record.channels());
        entity.setRenditionsJson(record.renditionsJson());
        entity.setArtifactsManifestJson(record.artifactsManifestJson());
        if (record.totalSizeBytes() > 0L) {
            entity.setTotalSizeBytes(record.totalSizeBytes());
        }
        if (record.objectCount() > 0) {
            entity.setObjectCount(record.objectCount());
        }
        entity.setVerifiedAt(toDbMicros(record.verifiedAt()));
        entity.setUpdatedAt(createdAt);
        return toRecord(packageRepository.saveAndFlush(entity));
    }

    @Override
    @Transactional
    public TrackPackageRecord sealVerifiedProcessingPackage(
            UUID packageId,
            TrackPackageRecord verifiedProcessingState,
            Instant lockedNow
    ) {
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(verifiedProcessingState, "verifiedProcessingState cannot be null.");
        Objects.requireNonNull(lockedNow, "lockedNow cannot be null.");
        Instant nowMicros = toDbMicros(lockedNow);
        Instant verifiedMicros = toDbMicros(
                verifiedProcessingState.verifiedAt() != null ? verifiedProcessingState.verifiedAt() : lockedNow
        );

        String idStr = packageId.toString();
        evictSingleTrackPackageFromL1BeforeCurrentRead(idStr);
        MediaHlsTrackPackageJpaEntity entity = packageRepository.findByIdForUpdate(idStr)
                .orElseThrow(() -> new IllegalStateException("Track package not found for verified staging: " + packageId));
        if (!"PROCESSING".equals(entity.getStatus())) {
            throw new IllegalStateException(
                    "Only PROCESSING track package may be sealed as verified candidate; package [" + packageId
                            + "] has status=" + entity.getStatus() + "."
            );
        }
        entity.setEntryManifestSha256(verifiedProcessingState.entryManifestSha256());
        entity.setDurationSeconds(verifiedProcessingState.durationSeconds());
        if (verifiedProcessingState.sampleRateHz() != null) {
            entity.setSampleRateHz(verifiedProcessingState.sampleRateHz());
        }
        if (verifiedProcessingState.channels() != null) {
            entity.setChannels(verifiedProcessingState.channels());
        }
        entity.setRenditionsJson(verifiedProcessingState.renditionsJson());
        entity.setArtifactsManifestJson(verifiedProcessingState.artifactsManifestJson());
        entity.setTotalSizeBytes(verifiedProcessingState.totalSizeBytes());
        entity.setObjectCount(verifiedProcessingState.objectCount());
        entity.setVerifiedAt(verifiedMicros);
        entity.setFailureReason(null);
        entity.setUpdatedAt(nowMicros);
        return toRecord(packageRepository.saveAndFlush(entity));
    }

    @Override
    public List<TrackPackageRecord> findProcessingPackagesByAssetAndSourceVersion(
            UUID assetId,
            UUID sourceVersionId,
            HlsPackageMode packageMode,
            HlsStorageDestination destination
    ) {
        if (assetId == null || sourceVersionId == null || packageMode == null || destination == null) {
            return List.of();
        }
        return packageRepository.findProcessingPackagesByAssetAndSourceVersion(
                        assetId.toString(),
                        sourceVersionId.toString(),
                        packageMode.name(),
                        destination.name()
                ).stream()
                .map(JpaMediaHlsTrackPackageAdapter::toRecord)
                .toList();
    }

    @Override
    @Transactional
    public TrackPackageRecord activateProcessingPackageToReady(
            UUID packageId,
            TrackPackageRecord verifiedReadyState,
            Instant lockedNow
    ) {
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(verifiedReadyState, "verifiedReadyState cannot be null.");
        Objects.requireNonNull(lockedNow, "lockedNow cannot be null.");
        Instant nowMicros = toDbMicros(lockedNow);
        Instant verifiedMicros = toDbMicros(verifiedReadyState.verifiedAt() != null ? verifiedReadyState.verifiedAt() : lockedNow);

        String idStr = packageId.toString();
        evictSingleTrackPackageFromL1BeforeCurrentRead(idStr);
        MediaHlsTrackPackageJpaEntity entity = packageRepository.findByIdForUpdate(idStr)
                .orElseThrow(() -> new IllegalStateException("Track package not found for activation: " + packageId));
        if (!"PROCESSING".equals(entity.getStatus())) {
            throw new IllegalStateException(
                    "Only PROCESSING track package may activate to READY; package [" + packageId
                            + "] has status=" + entity.getStatus() + "."
            );
        }
        entity.setEntryManifestSha256(verifiedReadyState.entryManifestSha256());
        entity.setDurationSeconds(verifiedReadyState.durationSeconds());
        if (verifiedReadyState.sampleRateHz() != null) {
            entity.setSampleRateHz(verifiedReadyState.sampleRateHz());
        }
        if (verifiedReadyState.channels() != null) {
            entity.setChannels(verifiedReadyState.channels());
        }
        entity.setRenditionsJson(verifiedReadyState.renditionsJson());
        entity.setArtifactsManifestJson(verifiedReadyState.artifactsManifestJson());
        entity.setTotalSizeBytes(verifiedReadyState.totalSizeBytes());
        entity.setObjectCount(verifiedReadyState.objectCount());
        entity.setVerifiedAt(verifiedMicros);
        entity.setReadyAt(nowMicros);
        entity.setSupersededAt(null);
        entity.setPurgeAfter(null);
        entity.setFailureReason(null);
        entity.setStatus("READY");
        entity.setUpdatedAt(nowMicros);
        return toRecord(packageRepository.saveAndFlush(entity));
    }

    @Override
    @Transactional
    public TrackPackageRecord restoreSupersededPackageToReady(UUID packageId, Instant restoredAt) {
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(restoredAt, "restoredAt cannot be null.");
        Instant restoredMicros = toDbMicros(restoredAt);

        String idStr = packageId.toString();
        evictSingleTrackPackageFromL1BeforeCurrentRead(idStr);
        MediaHlsTrackPackageJpaEntity entity = packageRepository.findByIdForUpdate(idStr)
                .orElseThrow(() -> new IllegalStateException("Track package not found for rollback restore: " + packageId));
        if (!"SUPERSEDED".equals(entity.getStatus())) {
            throw new IllegalStateException(
                    "Only SUPERSEDED track package may be restored to READY; package [" + packageId
                            + "] has status=" + entity.getStatus() + "."
            );
        }
        entity.setStatus("READY");
        entity.setSupersededAt(null);
        entity.setPurgeAfter(null);
        if (entity.getReadyAt() == null) {
            entity.setReadyAt(restoredMicros);
        }
        entity.setUpdatedAt(restoredMicros);
        return toRecord(packageRepository.saveAndFlush(entity));
    }

    @Override
    @Transactional
    public List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(
            UUID targetVideoPackageId
    ) {
        if (targetVideoPackageId == null) {
            return List.of();
        }
        evictTrackPackagesFromL1BeforeCurrentRead();
        return packageRepository
                .findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(targetVideoPackageId.toString())
                .stream()
                .map(JpaMediaHlsTrackPackageAdapter::toRecord)
                .toList();
    }

    @Override
    public List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackage(UUID targetVideoPackageId) {
        if (targetVideoPackageId == null) {
            return List.of();
        }
        return packageRepository
                .findReadyAudioPackagesTargetingVideoPackageOrderByIdAsc(targetVideoPackageId.toString())
                .stream()
                .map(JpaMediaHlsTrackPackageAdapter::toRecord)
                .toList();
    }

    @Override
    public List<TrackPackageRecord> findProcessingAudioPackagesTargetingVideoPackage(UUID targetVideoPackageId) {
        if (targetVideoPackageId == null) {
            return List.of();
        }
        return packageRepository
                .findProcessingAudioPackagesTargetingVideoPackageOrderByIdAsc(targetVideoPackageId.toString())
                .stream()
                .map(JpaMediaHlsTrackPackageAdapter::toRecord)
                .toList();
    }

    @Override
    public List<TrackPackageRecord> findSupersededVideoPackagesByAssetAndSourceVersion(
            UUID assetId,
            UUID sourceVersionId
    ) {
        if (assetId == null || sourceVersionId == null) {
            return List.of();
        }
        return packageRepository
                .findSupersededVideoPackagesByAssetAndSourceVersion(assetId.toString(), sourceVersionId.toString())
                .stream()
                .map(JpaMediaHlsTrackPackageAdapter::toRecord)
                .toList();
    }

    @Override
    @Transactional
    public void rebindAudioPackageTargetVideo(
            UUID audioPackageId,
            UUID expectedFromVideoPackageId,
            UUID toVideoPackageId,
            String transitionType,
            UUID jobId,
            Instant transitionedAt
    ) {
        Objects.requireNonNull(audioPackageId, "audioPackageId cannot be null.");
        Objects.requireNonNull(expectedFromVideoPackageId, "expectedFromVideoPackageId cannot be null.");
        Objects.requireNonNull(toVideoPackageId, "toVideoPackageId cannot be null.");
        if (expectedFromVideoPackageId.equals(toVideoPackageId)) {
            throw new IllegalArgumentException("No-op audio target video rebinding rejected.");
        }
        if (!"INCREMENTAL_ACTIVATION".equals(transitionType) && !"ROLLBACK_RESTORE".equals(transitionType)) {
            throw new IllegalArgumentException("Unsupported audio binding transitionType: " + transitionType);
        }
        Objects.requireNonNull(transitionedAt, "transitionedAt cannot be null.");
        Instant transitionedMicros = toDbMicros(transitionedAt);

        if (audioBindingHistoryRepository == null) {
            throw new IllegalStateException(
                    "audioBindingHistoryRepository is required for transactional audio binding history persistence."
            );
        }
        String audioIdStr = audioPackageId.toString();
        evictSingleTrackPackageFromL1BeforeCurrentRead(audioIdStr);
        MediaHlsTrackPackageJpaEntity audioEntity = packageRepository.findByIdForUpdate(audioIdStr)
                .orElseThrow(() -> new IllegalStateException("Audio track package not found for rebind: " + audioPackageId));
        if (!HlsPackageMode.AUDIO_ONLY.name().equals(audioEntity.getPackageMode())
                || !"READY".equals(audioEntity.getStatus())) {
            throw new IllegalStateException(
                    "Only READY AUDIO_ONLY packages may rebind target video package; package [" + audioPackageId
                            + "] has mode=" + audioEntity.getPackageMode() + ", status=" + audioEntity.getStatus() + "."
            );
        }
        if (!expectedFromVideoPackageId.toString().equals(audioEntity.getTargetVideoPackageId())) {
            throw new IllegalStateException(
                    "Audio package [" + audioPackageId + "] target_video_package_id mismatch: expected="
                            + expectedFromVideoPackageId + ", actual=" + audioEntity.getTargetVideoPackageId() + "."
            );
        }
        audioEntity.setTargetVideoPackageId(toVideoPackageId.toString());
        audioEntity.setUpdatedAt(transitionedMicros);
        packageRepository.saveAndFlush(audioEntity);

        MediaHlsAudioBindingHistoryJpaEntity history = new MediaHlsAudioBindingHistoryJpaEntity(
                UUID.randomUUID().toString(),
                audioPackageId.toString(),
                expectedFromVideoPackageId.toString(),
                toVideoPackageId.toString(),
                transitionType,
                jobId != null ? jobId.toString() : null,
                transitionedMicros
        );
        audioBindingHistoryRepository.saveAndFlush(history);
    }

    @Override
    public List<AudioBindingHistoryRecord> findAudioBindingHistoryByToVideoPackageId(UUID toVideoPackageId) {
        if (toVideoPackageId == null || audioBindingHistoryRepository == null) {
            return List.of();
        }
        return audioBindingHistoryRepository
                .findByToVideoPackageIdOrderByTransitionedAtAsc(toVideoPackageId.toString())
                .stream()
                .map(h -> new AudioBindingHistoryRecord(
                        UUID.fromString(h.getId()),
                        UUID.fromString(h.getAudioPackageId()),
                        UUID.fromString(h.getFromVideoPackageId()),
                        UUID.fromString(h.getToVideoPackageId()),
                        h.getTransitionType(),
                        h.getJobId() != null ? UUID.fromString(h.getJobId()) : null,
                        h.getTransitionedAt()
                ))
                .toList();
    }

    @Override
    @Transactional
    public void markSupersededWithoutRemoteDelete(UUID packageId, Instant supersededAt, Instant purgeAfter) {
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(supersededAt, "supersededAt cannot be null.");
        Instant supersededMicros = toDbMicros(supersededAt);
        Instant purgeMicros = toDbMicros(purgeAfter);
        String idStr = packageId.toString();
        evictSingleTrackPackageFromL1BeforeCurrentRead(idStr);
        packageRepository.findByIdForUpdate(idStr).ifPresent(entity -> {
            if ("SUPERSEDED".equals(entity.getStatus())) {
                return;
            }
            if (!"READY".equals(entity.getStatus())) {
                return;
            }
            entity.setStatus("SUPERSEDED");
            entity.setSupersededAt(supersededMicros);
            entity.setPurgeAfter(purgeMicros);
            entity.setUpdatedAt(supersededMicros);
            packageRepository.saveAndFlush(entity);
        });
    }

    @Override
    @Transactional
    public void markAbandonedWithoutRemoteDelete(
            UUID packageId,
            String failureReason,
            Instant abandonedAt,
            Instant purgeAfter
    ) {
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(abandonedAt, "abandonedAt cannot be null.");
        Instant abandonedMicros = toDbMicros(abandonedAt);
        Instant purgeMicros = toDbMicros(purgeAfter);
        String boundedReason = failureReason != null && failureReason.length() > 1000
                ? failureReason.substring(0, 1000)
                : failureReason;
        String idStr = packageId.toString();
        evictSingleTrackPackageFromL1BeforeCurrentRead(idStr);
        packageRepository.findByIdForUpdate(idStr).ifPresent(entity -> {
            if ("ABANDONED".equals(entity.getStatus())) {
                return;
            }
            if (!"PROCESSING".equals(entity.getStatus())) {
                return;
            }
            entity.setStatus("ABANDONED");
            entity.setFailureReason(boundedReason);
            entity.setPurgeAfter(purgeMicros);
            entity.setUpdatedAt(abandonedMicros);
            packageRepository.saveAndFlush(entity);
        });
    }

    private void flushPendingChangesIfInWriteTransaction() {
        if (entityManager != null
                && TransactionSynchronizationManager.isActualTransactionActive()
                && !TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            entityManager.flush();
        }
    }

    private void evictSingleTrackPackageFromL1BeforeCurrentRead(String id) {
        if (entityManager != null && id != null) {
            flushPendingChangesIfInWriteTransaction();
            MediaHlsTrackPackageJpaEntity ref = entityManager.getReference(MediaHlsTrackPackageJpaEntity.class, id);
            entityManager.detach(ref);
        }
    }

    private void evictTrackPackagesFromL1BeforeCurrentRead() {
        if (entityManager == null) {
            return;
        }
        flushPendingChangesIfInWriteTransaction();
        try {
            SessionImplementor session = entityManager.unwrap(SessionImplementor.class);
            if (session != null && session.getPersistenceContextInternal() != null) {
                List<Object> toDetach = new ArrayList<>();
                for (Object managed : session.getPersistenceContextInternal().getEntitiesByKey().values()) {
                    if (managed instanceof MediaHlsTrackPackageJpaEntity) {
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

    /**
     * Enqueues a revocation outbox event idempotently without empty-range InnoDB gap locking.
     *
     * <p>Uses a non-locking covering-index {@code MAX(scope_sequence)} read paired with database
     * uniqueness enforcement ({@code uq_hls_track_rev_idemp}, {@code uq_hls_track_rev_scope_seq}):
     * <ul>
     *     <li>When called inside an active ambient transaction, participates directly in that
     *     transaction to preserve strict business-mutation + outbox atomicity (never switches to
     *     {@code REQUIRES_NEW} or retries inside a failed/rollback-only transaction).</li>
     *     <li>When called standalone without an ambient transaction, executes a bounded whole-transaction
     *     retry loop (up to {@link #MAX_ENQUEUE_CONCURRENCY_ATTEMPTS} fresh transactions) on transient
     *     outbox concurrency conflicts ({@code 1062} on outbox unique keys or {@code 1213}/{@code 1205}
     *     lock conflicts).</li>
     * </ul>
     */
    @Override
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = false)
    public RevocationOutboxRecord enqueueRevocationIdempotent(
            String idempotencyKey,
            String scopeType,
            String scopeKey,
            long revokedBeforeEpoch,
            Instant now
    ) {
        Objects.requireNonNull(idempotencyKey, "idempotencyKey cannot be null.");
        Objects.requireNonNull(scopeType, "scopeType cannot be null.");
        Objects.requireNonNull(scopeKey, "scopeKey cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        if (revokedBeforeEpoch < 1L) {
            throw new IllegalArgumentException("revokedBeforeEpoch must be >= 1, got: " + revokedBeforeEpoch);
        }
        Instant nowMicros = toDbMicros(now);

        if (TransactionSynchronizationManager.isActualTransactionActive() || writeTransactionTemplate == null) {
            return enqueueRevocationSingleAttempt(idempotencyKey, scopeType, scopeKey, revokedBeforeEpoch, nowMicros);
        }

        for (int attempt = 1; attempt <= MAX_ENQUEUE_CONCURRENCY_ATTEMPTS; attempt++) {
            try {
                RevocationOutboxRecord result = writeTransactionTemplate.execute(status ->
                        enqueueRevocationSingleAttempt(idempotencyKey, scopeType, scopeKey, revokedBeforeEpoch, nowMicros));
                if (result == null) {
                    throw new IllegalStateException("Revocation outbox enqueue transaction returned null.");
                }
                return result;
            } catch (RuntimeException ex) {
                if (!isRetryableOutboxConflict(ex) || attempt >= MAX_ENQUEUE_CONCURRENCY_ATTEMPTS) {
                    throw ex;
                }
                pauseBeforeRetry(attempt);
            }
        }
        throw new IllegalStateException("Revocation outbox enqueue retry loop exhausted unexpectedly.");
    }

    private RevocationOutboxRecord enqueueRevocationSingleAttempt(
            String idempotencyKey,
            String scopeType,
            String scopeKey,
            long revokedBeforeEpoch,
            Instant nowMicros
    ) {
        Optional<MediaHlsTrackRevocationOutboxJpaEntity> existing = outboxRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return toOutboxRecord(existing.get());
        }

        long maxSeq = outboxRepository.findMaxScopeSequenceByScopeKey(scopeKey);
        long nextSeq = maxSeq + 1L;

        MediaHlsTrackRevocationOutboxJpaEntity created = new MediaHlsTrackRevocationOutboxJpaEntity(
                UUID.randomUUID().toString(),
                idempotencyKey,
                scopeType,
                scopeKey,
                nextSeq,
                revokedBeforeEpoch,
                nowMicros
        );
        return toOutboxRecord(outboxRepository.saveAndFlush(created));
    }

    public static boolean isRetryableOutboxConflict(Throwable ex) {
        Throwable cursor = ex;
        while (cursor != null) {
            if (cursor instanceof ConcurrencyFailureException) {
                return true;
            }
            if (cursor instanceof SQLException sqlEx) {
                int code = sqlEx.getErrorCode();
                if (code == 1213 || code == 1205) {
                    return true;
                }
                if (code == 1062 && isOutboxUniqueConstraintMessage(sqlEx.getMessage())) {
                    return true;
                }
            }
            if (cursor instanceof DataIntegrityViolationException && isOutboxUniqueConstraintMessage(cursor.getMessage())) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static boolean isOutboxUniqueConstraintMessage(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("uq_hls_track_rev_scope_seq") || lower.contains("uq_hls_track_rev_idemp");
    }

    private static void pauseBeforeRetry(int attempt) {
        if (Thread.currentThread().isInterrupted()) {
            return;
        }
        long baseMillis = Math.min(40L, 5L * attempt);
        long jitterMillis = ThreadLocalRandom.current().nextLong(0L, 6L);
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(baseMillis + jitterMillis));
    }

    @Override
    public List<RevocationOutboxRecord> findDuePendingOutboxEvents(Instant now, int limit) {
        Objects.requireNonNull(now, "now cannot be null.");
        int boundedLimit = Math.max(1, Math.min(limit, 100));
        return outboxRepository.findPendingDueOrdered(toDbMicros(now), PageRequest.of(0, boundedLimit)).stream()
                .map(JpaMediaHlsTrackPackageAdapter::toOutboxRecord)
                .toList();
    }

    @Override
    public boolean hasUnacknowledgedOlderOutboxEvent(String scopeKey, long scopeSequence) {
        if (scopeKey == null || scopeSequence <= 1L) {
            return false;
        }
        return outboxRepository.existsByScopeKeyAndScopeSequenceLessThanAndStatusIn(
                scopeKey,
                scopeSequence,
                List.of("PENDING", "FAILED")
        );
    }

    @Override
    @Transactional
    public DispatchClaimOutcome tryClaimOutboxEventForDispatch(UUID eventId, Instant now, Instant leaseUntil) {
        Objects.requireNonNull(eventId, "eventId cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        Objects.requireNonNull(leaseUntil, "leaseUntil cannot be null.");
        Instant nowMicros = toDbMicros(now);
        Instant leaseMicros = toDbMicros(leaseUntil);
        if (leaseMicros.isBefore(nowMicros)) {
            throw new IllegalArgumentException("leaseUntil cannot precede now.");
        }
        Optional<MediaHlsTrackRevocationOutboxJpaEntity> opt = outboxRepository.findByEventIdForUpdate(eventId.toString());
        if (opt.isEmpty()) {
            return DispatchClaimOutcome.skipped();
        }
        MediaHlsTrackRevocationOutboxJpaEntity entity = opt.get();
        Instant currentNextAttempt = toDbMicros(entity.getNextAttemptAt());
        if (!"PENDING".equals(entity.getStatus())
                || (currentNextAttempt != null && currentNextAttempt.isAfter(nowMicros))
                || hasUnacknowledgedOlderOutboxEvent(entity.getScopeKey(), entity.getScopeSequence())) {
            return DispatchClaimOutcome.skipped();
        }
        entity.setNextAttemptAt(leaseMicros);
        entity.setUpdatedAt(nowMicros);
        MediaHlsTrackRevocationOutboxJpaEntity saved = outboxRepository.saveAndFlush(entity);
        return DispatchClaimOutcome.claimed(toOutboxRecord(saved));
    }

    @Override
    @Transactional
    public boolean markOutboxAcknowledgedIfClaimHeld(
            UUID eventId,
            Instant expectedLeaseUntil,
            Long expectedClaimVersion,
            Instant acknowledgedAt
    ) {
        Objects.requireNonNull(eventId, "eventId cannot be null.");
        Objects.requireNonNull(expectedLeaseUntil, "expectedLeaseUntil cannot be null for fenced ACK.");
        Objects.requireNonNull(expectedClaimVersion, "expectedClaimVersion cannot be null for fenced ACK.");
        Objects.requireNonNull(acknowledgedAt, "acknowledgedAt cannot be null.");
        Instant expectedLeaseMicros = toDbMicros(expectedLeaseUntil);
        Instant ackMicros = toDbMicros(acknowledgedAt);

        var opt = outboxRepository.findByEventIdForUpdate(eventId.toString());
        if (opt.isEmpty()) {
            return false;
        }
        MediaHlsTrackRevocationOutboxJpaEntity entity = opt.get();
        if (!"PENDING".equals(entity.getStatus())) {
            return false;
        }
        if (entity.getPersistenceVersion() != expectedClaimVersion
                || !expectedLeaseMicros.equals(toDbMicros(entity.getNextAttemptAt()))) {
            return false;
        }
        entity.setStatus("ACKNOWLEDGED");
        entity.setAcknowledgedAt(ackMicros);
        entity.setLastError(null);
        entity.setUpdatedAt(ackMicros);
        outboxRepository.saveAndFlush(entity);
        return true;
    }

    @Override
    @Transactional
    public boolean markOutboxRetryOrFailedIfClaimHeld(
            UUID eventId,
            Instant expectedLeaseUntil,
            Long expectedClaimVersion,
            int nextAttemptCount,
            Instant nextAttemptAt,
            boolean terminalFailed,
            String lastError,
            Instant now
    ) {
        Objects.requireNonNull(eventId, "eventId cannot be null.");
        Objects.requireNonNull(expectedLeaseUntil, "expectedLeaseUntil cannot be null for fenced retry.");
        Objects.requireNonNull(expectedClaimVersion, "expectedClaimVersion cannot be null for fenced retry.");
        Objects.requireNonNull(nextAttemptAt, "nextAttemptAt cannot be null.");
        Objects.requireNonNull(now, "now cannot be null.");
        Instant expectedLeaseMicros = toDbMicros(expectedLeaseUntil);
        Instant nextAttemptMicros = toDbMicros(nextAttemptAt);
        Instant nowMicros = toDbMicros(now);

        var opt = outboxRepository.findByEventIdForUpdate(eventId.toString());
        if (opt.isEmpty()) {
            return false;
        }
        MediaHlsTrackRevocationOutboxJpaEntity entity = opt.get();
        if ("ACKNOWLEDGED".equals(entity.getStatus())) {
            return false;
        }
        if (entity.getPersistenceVersion() != expectedClaimVersion
                || !expectedLeaseMicros.equals(toDbMicros(entity.getNextAttemptAt()))) {
            return false;
        }
        entity.setAttemptCount(nextAttemptCount);
        entity.setNextAttemptAt(nextAttemptMicros);
        entity.setStatus(terminalFailed ? "FAILED" : "PENDING");
        if (lastError != null && lastError.length() > 1000) {
            entity.setLastError(lastError.substring(0, 1000));
        } else {
            entity.setLastError(lastError);
        }
        entity.setUpdatedAt(nowMicros);
        outboxRepository.saveAndFlush(entity);
        return true;
    }

    @Override
    public boolean areTrackAndEntryRevocationsSynchronized(UUID trackId, UUID entryId, long requiredTrackEpoch) {
        if (trackId == null || entryId == null || requiredTrackEpoch < 1L) {
            return false;
        }
        return isScopeSynchronized("track:" + trackId, requiredTrackEpoch)
                && isScopeSynchronized("entry:" + entryId, 1L);
    }

    private boolean isScopeSynchronized(String scopeKey, long requiredEpoch) {
        if (outboxRepository.existsByScopeKeyAndStatusIn(scopeKey, List.of("PENDING", "FAILED"))) {
            return false;
        }
        return outboxRepository.findFirstByScopeKeyAndStatusOrderByScopeSequenceDesc(scopeKey, "ACKNOWLEDGED")
                .map(latestAck -> latestAck.getRevokedBeforeEpoch() >= requiredEpoch)
                .orElse(false);
    }

    private static TrackPackageRecord toMetadataRecord(
            SpringDataMediaHlsTrackPackageJpaRepository.MediaHlsTrackPackageMetadataProjection p
    ) {
        return new TrackPackageRecord(
                UUID.fromString(p.getId()),
                UUID.fromString(p.getAssetId()),
                UUID.fromString(p.getSourceVersionId()),
                p.getSourceVersionNumber(),
                UUID.fromString(p.getPackageUuid()),
                HlsPackageMode.valueOf(p.getPackageMode()),
                HlsStorageDestination.valueOf(p.getStorageDestination()),
                p.getStorageProviderId(),
                p.getStorageBucketName(),
                p.getBasePrefix(),
                p.getEntryManifestKey(),
                p.getEntryManifestSha256(),
                p.getTargetVideoPackageId() != null ? UUID.fromString(p.getTargetVideoPackageId()) : null,
                p.getSegmentDurationSeconds(),
                p.getDurationSeconds(),
                p.getSampleRateHz(),
                p.getChannels(),
                p.getRenditionsJson(),
                null,
                p.getTotalSizeBytes() != null ? p.getTotalSizeBytes() : 0L,
                p.getObjectCount() != null ? p.getObjectCount() : 0,
                p.getStatus(),
                p.getCreatedAt(),
                p.getVerifiedAt(),
                p.getReadyAt(),
                p.getEncodingProfile(),
                p.getEffectiveX264Preset(),
                HlsTrackPackageStorageLayout.fromNameOrNull(p.getStorageLayout()),
                p.getPersistenceVersion()
        );
    }

    private static TrackPackageRecord toRecord(MediaHlsTrackPackageJpaEntity e) {
        return new TrackPackageRecord(
                UUID.fromString(e.getId()),
                UUID.fromString(e.getAssetId()),
                UUID.fromString(e.getSourceVersionId()),
                e.getSourceVersionNumber(),
                UUID.fromString(e.getPackageUuid()),
                HlsPackageMode.valueOf(e.getPackageMode()),
                HlsStorageDestination.valueOf(e.getStorageDestination()),
                e.getStorageProviderId(),
                e.getStorageBucketName(),
                e.getBasePrefix(),
                e.getEntryManifestKey(),
                e.getEntryManifestSha256(),
                e.getTargetVideoPackageId() != null ? UUID.fromString(e.getTargetVideoPackageId()) : null,
                e.getSegmentDurationSeconds(),
                e.getDurationSeconds(),
                e.getSampleRateHz(),
                e.getChannels(),
                e.getRenditionsJson(),
                e.getArtifactsManifestJson(),
                e.getTotalSizeBytes() != null ? e.getTotalSizeBytes() : 0L,
                e.getObjectCount() != null ? e.getObjectCount() : 0,
                e.getStatus(),
                e.getCreatedAt(),
                e.getVerifiedAt(),
                e.getReadyAt(),
                e.getEncodingProfile(),
                e.getEffectiveX264Preset(),
                HlsTrackPackageStorageLayout.fromNameOrNull(e.getStorageLayout()),
                e.getPersistenceVersion()
        );
    }

    private static RevocationOutboxRecord toOutboxRecord(MediaHlsTrackRevocationOutboxJpaEntity e) {
        return new RevocationOutboxRecord(
                UUID.fromString(e.getEventId()),
                e.getIdempotencyKey(),
                e.getScopeType(),
                e.getScopeKey(),
                e.getScopeSequence(),
                e.getRevokedBeforeEpoch(),
                e.getStatus(),
                e.getAttemptCount(),
                e.getNextAttemptAt(),
                e.getPersistenceVersion()
        );
    }
}
