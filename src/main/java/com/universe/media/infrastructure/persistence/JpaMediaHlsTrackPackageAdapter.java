package com.universe.media.infrastructure.persistence;

import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
@Transactional(readOnly = true)
public class JpaMediaHlsTrackPackageAdapter implements MediaHlsTrackPackagePort {

    private final SpringDataMediaHlsTrackPackageJpaRepository packageRepository;
    private final SpringDataMediaHlsTrackRevocationOutboxJpaRepository outboxRepository;

    public JpaMediaHlsTrackPackageAdapter(
            SpringDataMediaHlsTrackPackageJpaRepository packageRepository,
            SpringDataMediaHlsTrackRevocationOutboxJpaRepository outboxRepository
    ) {
        this.packageRepository = Objects.requireNonNull(packageRepository, "packageRepository cannot be null.");
        this.outboxRepository = Objects.requireNonNull(outboxRepository, "outboxRepository cannot be null.");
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
    public void markSupersededWithoutRemoteDelete(UUID packageId, Instant supersededAt, Instant purgeAfter) {
        Objects.requireNonNull(packageId, "packageId cannot be null.");
        Objects.requireNonNull(supersededAt, "supersededAt cannot be null.");
        Instant supersededMicros = toDbMicros(supersededAt);
        Instant purgeMicros = toDbMicros(purgeAfter);
        packageRepository.findByIdForUpdate(packageId.toString()).ifPresent(entity -> {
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

    /**
     * Serializes sequence allocation per {@code scopeKey} via pessimistic lock on the latest
     * existing row when present, falling back to {@code uq_hls_track_rev_scope_seq} for initial insertion.
     * Note: real MySQL concurrent-insert gap-locking behavior is unverified offline.
     */
    @Override
    @Transactional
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

        Optional<MediaHlsTrackRevocationOutboxJpaEntity> existing = outboxRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            return toOutboxRecord(existing.get());
        }

        List<MediaHlsTrackRevocationOutboxJpaEntity> latest =
                outboxRepository.findLatestByScopeKeyForUpdate(scopeKey, PageRequest.of(0, 1));
        long maxSeq = latest.isEmpty() ? 0L : latest.get(0).getScopeSequence();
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
                e.getReadyAt()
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
