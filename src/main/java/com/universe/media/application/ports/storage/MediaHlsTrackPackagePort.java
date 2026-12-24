package com.universe.media.application.ports.storage;

import com.universe.media.domain.HlsTrackPackageStorageLayout;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Application port for typed HLS track package metadata and revocation outbox persistence.
 * Security-critical operations are strictly required (no silent permissive defaults).
 */
public interface MediaHlsTrackPackagePort {

    /**
     * Lightweight read of a pinned READY track package for hot playback, status, and readiness paths.
     * Implementations exclude large {@code artifacts_manifest_json} payloads from SQL selection;
     * callers requiring {@code artifacts_manifest_json} hydrate explicitly via {@link #findById(UUID)}
     * or {@link #findReadyPackageForUpdate(UUID, int, HlsPackageMode, HlsStorageDestination)}.
     */
    Optional<TrackPackageRecord> findReadyPackage(
            UUID assetId,
            int sourceVersionNumber,
            HlsPackageMode packageMode,
            HlsStorageDestination destination
    );

    /**
     * Looks up a typed track package by primary key (read-only or within caller transaction),
     * including the full {@code artifacts_manifest_json} payload.
     */
    Optional<TrackPackageRecord> findById(UUID packageId);

    /**
     * Locking current-read lookup for a READY typed track package inside an active transaction
     * (Global Lock Order: MediaAsset -> MediaVideoPackagingJob -> media_hls_track_packages).
     */
    Optional<TrackPackageRecord> findReadyPackageForUpdate(
            UUID assetId,
            int sourceVersionNumber,
            HlsPackageMode packageMode,
            HlsStorageDestination destination
    );

    boolean hasAnyPublicPackageExposure(UUID assetId);

    /**
     * Returns {@code true} if any Hybrid HLS track package row exists for {@code assetId}
     * (in any lifecycle status). Used as a fail-closed guard prior to physical/metadata purge.
     */
    boolean existsByAssetId(UUID assetId);

    /**
     * Returns {@code true} if any {@code AUDIO_ONLY} track package targets a {@code VIDEO_ONLY}
     * track package owned by {@code videoAssetId}.
     */
    boolean existsAudioPackageTargetingVideoAsset(UUID videoAssetId);

    /**
     * Returns {@code true} if any {@code READY} {@code AUDIO_ONLY} track package currently depends on
     * {@code targetVideoPackageId}. Used fail-closed to prevent in-place VIDEO_ONLY supersession
     * from breaking active video+audio playback continuity (Corrective01 R4).
     */
    boolean existsReadyAudioPackageTargetingVideoPackage(UUID targetVideoPackageId);

    /**
     * Locking current-read of all Hybrid HLS track packages owned by {@code assetId},
     * ordered by {@code id ASC} (Global Lock Order: MediaAsset -> MediaVideoPackagingJob -> media_hls_track_packages).
     */
    List<TrackPackageRecord> findByAssetIdForUpdateOrderByIdAsc(UUID assetId);

    TrackPackageRecord saveNewReadyPackage(TrackPackageRecord record);

    /**
     * Persists a newly staged {@code PROCESSING} track package so {@code IN_PROGRESS_PUBLICATION}
     * rendition references can protect reused renditions prior to atomic activation.
     */
    default TrackPackageRecord saveNewProcessingPackage(TrackPackageRecord record) {
        throw new UnsupportedOperationException("saveNewProcessingPackage must be implemented.");
    }

    /**
     * Atomically promotes a locked {@code PROCESSING} track package to {@code READY} inside the
     * enclosing activation transaction.
     */
    default TrackPackageRecord activateProcessingPackageToReady(
            UUID packageId,
            TrackPackageRecord verifiedReadyState,
            Instant lockedNow
    ) {
        throw new UnsupportedOperationException("activateProcessingPackageToReady must be implemented.");
    }

    /**
     * Atomically restores a locked rollback-retained {@code SUPERSEDED} track package back to
     * {@code READY} inside the enclosing rollback transaction.
     */
    default TrackPackageRecord restoreSupersededPackageToReady(UUID packageId, Instant restoredAt) {
        throw new UnsupportedOperationException("restoreSupersededPackageToReady must be implemented.");
    }

    /**
     * Locking current-read lookup of all {@code READY AUDIO_ONLY} track packages currently bound
     * to {@code targetVideoPackageId}, ordered deterministically by {@code id ASC}.
     */
    default List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(
            UUID targetVideoPackageId
    ) {
        return List.of();
    }

    /**
     * Non-locking discovery of {@code READY AUDIO_ONLY} packages bound to {@code targetVideoPackageId},
     * used strictly to pre-collect audio {@code MediaAsset} IDs for deterministic T1 lock ordering.
     */
    default List<TrackPackageRecord> findReadyAudioPackagesTargetingVideoPackage(UUID targetVideoPackageId) {
        return List.of();
    }

    /**
     * Read-only lookup of {@code SUPERSEDED VIDEO_ONLY} packages for {@code (assetId, sourceVersionId)},
     * ordered most-recently superseded first, for rollback availability inspection.
     */
    default List<TrackPackageRecord> findSupersededVideoPackagesByAssetAndSourceVersion(
            UUID assetId,
            UUID sourceVersionId
    ) {
        return List.of();
    }

    /**
     * Atomically rebinds a locked {@code READY AUDIO_ONLY} package from {@code expectedFromVideoPackageId}
     * to {@code toVideoPackageId} and appends an immutable row to {@code media_hls_audio_binding_history}.
     */
    default void rebindAudioPackageTargetVideo(
            UUID audioPackageId,
            UUID expectedFromVideoPackageId,
            UUID toVideoPackageId,
            String transitionType,
            UUID jobId,
            Instant transitionedAt
    ) {
        throw new UnsupportedOperationException("rebindAudioPackageTargetVideo must be implemented.");
    }

    default List<AudioBindingHistoryRecord> findAudioBindingHistoryByToVideoPackageId(UUID toVideoPackageId) {
        return List.of();
    }

    void markSupersededWithoutRemoteDelete(UUID packageId, Instant supersededAt, Instant purgeAfter);

    /**
     * Transitions an in-flight {@code PROCESSING} track package to {@code ABANDONED} without deleting
     * any remote storage objects. Preserves {@code READY} and terminal packages untouched.
     */
    void markAbandonedWithoutRemoteDelete(
            UUID packageId,
            String failureReason,
            Instant abandonedAt,
            Instant purgeAfter
    );

    RevocationOutboxRecord enqueueRevocationIdempotent(
            String idempotencyKey,
            String scopeType,
            String scopeKey,
            long revokedBeforeEpoch,
            Instant now
    );

    List<RevocationOutboxRecord> findDuePendingOutboxEvents(Instant now, int limit);

    boolean hasUnacknowledgedOlderOutboxEvent(String scopeKey, long scopeSequence);

    DispatchClaimOutcome tryClaimOutboxEventForDispatch(UUID eventId, Instant now, Instant leaseUntil);

    boolean markOutboxAcknowledgedIfClaimHeld(
            UUID eventId,
            Instant expectedLeaseUntil,
            Long expectedClaimVersion,
            Instant acknowledgedAt
    );

    boolean markOutboxRetryOrFailedIfClaimHeld(
            UUID eventId,
            Instant expectedLeaseUntil,
            Long expectedClaimVersion,
            int nextAttemptCount,
            Instant nextAttemptAt,
            boolean terminalFailed,
            String lastError,
            Instant now
    );

    /**
     * Returns true strictly when initialized/current revocation floors for BOTH track and entry
     * are durably acknowledged to KV with no pending/failed outbox lag at or above {@code requiredTrackEpoch}.
     */
    boolean areTrackAndEntryRevocationsSynchronized(UUID trackId, UUID entryId, long requiredTrackEpoch);

    record TrackPackageRecord(
            UUID id,
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            UUID packageUuid,
            HlsPackageMode packageMode,
            HlsStorageDestination destination,
            String storageProviderId,
            String storageBucketName,
            String basePrefix,
            String entryManifestKey,
            String entryManifestSha256,
            UUID targetVideoPackageId,
            int segmentDurationSeconds,
            Double durationSeconds,
            Integer sampleRateHz,
            Integer channels,
            String renditionsJson,
            String artifactsManifestJson,
            long totalSizeBytes,
            int objectCount,
            String status,
            Instant createdAt,
            Instant verifiedAt,
            Instant readyAt,
            String encodingProfile,
            String effectiveX264Preset,
            HlsTrackPackageStorageLayout storageLayout,
            Long persistenceVersion
    ) {
        public TrackPackageRecord(
                UUID id,
                UUID assetId,
                UUID sourceVersionId,
                int sourceVersionNumber,
                UUID packageUuid,
                HlsPackageMode packageMode,
                HlsStorageDestination destination,
                String storageProviderId,
                String storageBucketName,
                String basePrefix,
                String entryManifestKey,
                String entryManifestSha256,
                UUID targetVideoPackageId,
                int segmentDurationSeconds,
                Double durationSeconds,
                Integer sampleRateHz,
                Integer channels,
                String renditionsJson,
                String artifactsManifestJson,
                long totalSizeBytes,
                int objectCount,
                String status,
                Instant createdAt,
                Instant verifiedAt,
                Instant readyAt,
                String encodingProfile,
                String effectiveX264Preset
        ) {
            this(
                    id, assetId, sourceVersionId, sourceVersionNumber, packageUuid,
                    packageMode, destination, storageProviderId, storageBucketName,
                    basePrefix, entryManifestKey, entryManifestSha256, targetVideoPackageId,
                    segmentDurationSeconds, durationSeconds, sampleRateHz, channels,
                    renditionsJson, artifactsManifestJson, totalSizeBytes, objectCount, status,
                    createdAt, verifiedAt, readyAt, encodingProfile, effectiveX264Preset,
                    null, null
            );
        }

        public HlsTrackPackageStorageLayout effectiveStorageLayout() {
            return HlsTrackPackageStorageLayout.effectiveOrLegacyDefault(storageLayout);
        }
        public TrackPackageRecord(
                UUID id,
                UUID assetId,
                UUID sourceVersionId,
                int sourceVersionNumber,
                UUID packageUuid,
                HlsPackageMode packageMode,
                HlsStorageDestination destination,
                String storageProviderId,
                String storageBucketName,
                String basePrefix,
                String entryManifestKey,
                String entryManifestSha256,
                UUID targetVideoPackageId,
                int segmentDurationSeconds,
                Double durationSeconds,
                Integer sampleRateHz,
                Integer channels,
                String renditionsJson,
                String artifactsManifestJson,
                long totalSizeBytes,
                int objectCount,
                String status,
                Instant createdAt,
                Instant verifiedAt,
                Instant readyAt,
                String encodingProfile
        ) {
            this(
                    id, assetId, sourceVersionId, sourceVersionNumber, packageUuid,
                    packageMode, destination, storageProviderId, storageBucketName,
                    basePrefix, entryManifestKey, entryManifestSha256, targetVideoPackageId,
                    segmentDurationSeconds, durationSeconds, sampleRateHz, channels,
                    renditionsJson, artifactsManifestJson, totalSizeBytes, objectCount, status,
                    createdAt, verifiedAt, readyAt, encodingProfile, null
            );
        }

        public TrackPackageRecord(
                UUID id,
                UUID assetId,
                UUID sourceVersionId,
                int sourceVersionNumber,
                UUID packageUuid,
                HlsPackageMode packageMode,
                HlsStorageDestination destination,
                String storageProviderId,
                String storageBucketName,
                String basePrefix,
                String entryManifestKey,
                String entryManifestSha256,
                UUID targetVideoPackageId,
                int segmentDurationSeconds,
                Double durationSeconds,
                Integer sampleRateHz,
                Integer channels,
                String renditionsJson,
                String artifactsManifestJson,
                long totalSizeBytes,
                int objectCount,
                String status,
                Instant createdAt,
                Instant verifiedAt,
                Instant readyAt
        ) {
            this(
                    id, assetId, sourceVersionId, sourceVersionNumber, packageUuid,
                    packageMode, destination, storageProviderId, storageBucketName,
                    basePrefix, entryManifestKey, entryManifestSha256, targetVideoPackageId,
                    segmentDurationSeconds, durationSeconds, sampleRateHz, channels,
                    renditionsJson, artifactsManifestJson, totalSizeBytes, objectCount, status,
                    createdAt, verifiedAt, readyAt, null, null
            );
        }

        public TrackPackageRecord(
                UUID id,
                UUID assetId,
                UUID sourceVersionId,
                int sourceVersionNumber,
                UUID packageUuid,
                HlsPackageMode packageMode,
                HlsStorageDestination destination,
                String storageProviderId,
                String storageBucketName,
                String basePrefix,
                String entryManifestKey,
                String entryManifestSha256,
                UUID targetVideoPackageId,
                int segmentDurationSeconds,
                Double durationSeconds,
                Integer sampleRateHz,
                Integer channels,
                String renditionsJson,
                long totalSizeBytes,
                int objectCount,
                String status,
                Instant createdAt,
                Instant verifiedAt,
                Instant readyAt
        ) {
            this(
                    id, assetId, sourceVersionId, sourceVersionNumber, packageUuid,
                    packageMode, destination, storageProviderId, storageBucketName,
                    basePrefix, entryManifestKey, entryManifestSha256, targetVideoPackageId,
                    segmentDurationSeconds, durationSeconds, sampleRateHz, channels,
                    renditionsJson, null, totalSizeBytes, objectCount, status,
                    createdAt, verifiedAt, readyAt, null, null
            );
        }
    }

    enum DispatchClaimStatus {
        CLAIMED,
        SKIPPED_ALREADY_CLAIMED_OR_BLOCKED
    }

    record DispatchClaimOutcome(
            DispatchClaimStatus status,
            RevocationOutboxRecord claimedRecord
    ) {
        public static DispatchClaimOutcome claimed(RevocationOutboxRecord record) {
            return new DispatchClaimOutcome(DispatchClaimStatus.CLAIMED, record);
        }

        public static DispatchClaimOutcome skipped() {
            return new DispatchClaimOutcome(DispatchClaimStatus.SKIPPED_ALREADY_CLAIMED_OR_BLOCKED, null);
        }
    }

    record RevocationOutboxRecord(
            UUID eventId,
            String idempotencyKey,
            String scopeType,
            String scopeKey,
            long scopeSequence,
            long revokedBeforeEpoch,
            String status,
            int attemptCount,
            Instant nextAttemptAt,
            long claimVersion
    ) {
        public RevocationOutboxRecord(
                UUID eventId,
                String idempotencyKey,
                String scopeType,
                String scopeKey,
                long scopeSequence,
                long revokedBeforeEpoch,
                String status,
                int attemptCount,
                Instant nextAttemptAt
        ) {
            this(eventId, idempotencyKey, scopeType, scopeKey, scopeSequence, revokedBeforeEpoch,
                    status, attemptCount, nextAttemptAt, 0L);
        }
    }

    record AudioBindingHistoryRecord(
            UUID id,
            UUID audioPackageId,
            UUID fromVideoPackageId,
            UUID toVideoPackageId,
            String transitionType,
            UUID jobId,
            Instant transitionedAt
    ) {
    }
}
