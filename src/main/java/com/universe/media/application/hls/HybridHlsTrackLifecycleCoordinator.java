package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.HlsTypedPackageManifest;
import com.universe.media.application.ports.storage.HlsTypedPackageVerification;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.dto.HlsTrackTransitionRequestDTO;
import com.universe.media.contracts.dto.HlsTrackTransitionResultDTO;
import com.universe.media.contracts.interfaces.MediaHlsHybridTrackContract;
import com.universe.media.domain.StorageKey;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * Coordinates manifest-verified non-destructive {@code PUBLIC <-> PRIVATE} HLS audio contracts:
 * <ul>
 *     <li>Requires explicit {@code sourceVersionNumber >= 1} (no wildcard version resolution).</li>
 *     <li>Blocks {@code PUBLIC -> PRIVATE} unconditionally while verified per-package R2 deletion + CDN
 *     purge evidence does not exist ({@link #hasVerifiedPublicArtifactRetirement}).</li>
 *     <li>Blocks {@code PRIVATE -> PUBLIC} unconditionally while an atomic pre-commit publication boundary
 *     does not exist ({@link #hasVerifiedAtomicPublicPublicationBoundary}).</li>
 *     <li>Preserves global reusable {@code AUDIO_ONLY} source {@code READY} packages across any transition
 *     contract execution (non-destructive preserve-source policy; zero supersession, zero DELETE).</li>
 *     <li>Enforces lease heartbeat callbacks during remote R2 copy so stale owners abort fail-closed.</li>
 * </ul>
 */
@Service
public class HybridHlsTrackLifecycleCoordinator implements MediaHlsHybridTrackContract {

    public static final int MAX_TX_CONCURRENCY_ATTEMPTS = 5;

    private final MediaHlsTrackPackagePort trackPackagePort;
    private final HlsDualDestinationStoragePort dualStoragePort;
    private final TransactionTemplate transactionTemplate;
    private final boolean transitionsEnabled;

    @Autowired
    public HybridHlsTrackLifecycleCoordinator(
            MediaHlsTrackPackagePort trackPackagePort,
            ObjectProvider<HlsDualDestinationStoragePort> dualStoragePortProvider,
            ObjectProvider<TransactionTemplate> transactionTemplateProvider,
            @Value("${media.hls.hybrid.transitions.enabled:false}") boolean transitionsEnabled
    ) {
        this(
                trackPackagePort,
                dualStoragePortProvider != null ? dualStoragePortProvider.getIfAvailable() : null,
                transactionTemplateProvider != null ? transactionTemplateProvider.getIfAvailable() : null,
                transitionsEnabled
        );
    }

    public HybridHlsTrackLifecycleCoordinator(
            MediaHlsTrackPackagePort trackPackagePort,
            HlsDualDestinationStoragePort dualStoragePort,
            TransactionTemplate transactionTemplate
    ) {
        this(trackPackagePort, dualStoragePort, transactionTemplate, false);
    }

    public HybridHlsTrackLifecycleCoordinator(
            MediaHlsTrackPackagePort trackPackagePort,
            HlsDualDestinationStoragePort dualStoragePort,
            TransactionTemplate transactionTemplate,
            boolean transitionsEnabled
    ) {
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
        this.dualStoragePort = dualStoragePort;
        this.transactionTemplate = transactionTemplate;
        this.transitionsEnabled = transitionsEnabled;
    }

    /**
     * Kept for backwards test constructor compatibility; boolean legacy flags NEVER unlock
     * {@code PUBLIC -> PRIVATE} or {@code PRIVATE -> PUBLIC}.
     */
    public HybridHlsTrackLifecycleCoordinator(
            MediaHlsTrackPackagePort trackPackagePort,
            HlsDualDestinationStoragePort dualStoragePort,
            TransactionTemplate transactionTemplate,
            boolean transitionsEnabled,
            boolean ignoredLegacyFlag
    ) {
        this(trackPackagePort, dualStoragePort, transactionTemplate, transitionsEnabled);
    }

    @Override
    public boolean isVisibilityTransitionsEnabled() {
        return transitionsEnabled;
    }

    @Override
    public boolean hasVerifiedAtomicPublicPublicationBoundary(UUID audioAssetId, int sourceVersionNumber) {
        return false;
    }

    @Override
    public boolean hasVerifiedPublicArtifactRetirement(UUID audioAssetId, int sourceVersionNumber) {
        return false;
    }

    @Override
    public boolean hasAnyPublicPackageExposure(UUID audioAssetId) {
        return trackPackagePort.hasAnyPublicPackageExposure(audioAssetId);
    }

    @Override
    public HlsTrackTransitionResultDTO transitionAudioTrackVisibility(HlsTrackTransitionRequestDTO request) {
        return transitionAudioTrackVisibility(request, () -> true);
    }

    @Override
    public HlsTrackTransitionResultDTO transitionAudioTrackVisibility(
            HlsTrackTransitionRequestDTO request,
            BooleanSupplier leaseKeepAlive
    ) {
        Objects.requireNonNull(request, "request cannot be null.");
        Objects.requireNonNull(request.trackId(), "trackId cannot be null.");
        Objects.requireNonNull(request.entryId(), "entryId cannot be null.");
        Objects.requireNonNull(request.audioAssetId(), "audioAssetId cannot be null.");
        if (request.sourceVersionNumber() < 1) {
            throw new IllegalArgumentException(
                    "sourceVersionNumber must be >= 1 for track transition; got: " + request.sourceVersionNumber()
            );
        }
        Instant now = request.requestedAt() != null ? request.requestedAt() : Instant.now();

        boolean toPrivate = "PRIVATE".equalsIgnoreCase(request.targetAccessMode());
        boolean toPublic = "PUBLIC".equalsIgnoreCase(request.targetAccessMode());
        if (!toPrivate && !toPublic) {
            throw new IllegalArgumentException("Unsupported targetAccessMode: " + request.targetAccessMode());
        }
        String normalizedMode = toPrivate ? "PRIVATE" : "PUBLIC";

        Optional<TrackPackageRecord> existingPublicOpt = trackPackagePort.findReadyPackage(
                request.audioAssetId(), request.sourceVersionNumber(), HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS
        );
        boolean historicalPublicExposure = trackPackagePort.hasAnyPublicPackageExposure(request.audioAssetId());
        boolean publicObjectsAccessible = existingPublicOpt.isPresent()
                || historicalPublicExposure
                || request.trackPublishedPublic();

        if (!transitionsEnabled) {
            return new HlsTrackTransitionResultDTO(
                    false,
                    "BLOCKED",
                    normalizedMode,
                    existingPublicOpt.isPresent() ? HlsStorageDestination.PUBLIC_HLS.name() : "NONE",
                    existingPublicOpt.map(TrackPackageRecord::packageUuid).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::id).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::basePrefix).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::entryManifestKey).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::entryManifestSha256).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::totalSizeBytes).orElse(0L),
                    existingPublicOpt.map(TrackPackageRecord::objectCount).orElse(0),
                    existingPublicOpt.isPresent(),
                    publicObjectsAccessible,
                    false,
                    "TRANSITIONS_DISABLED",
                    "Live HLS track visibility transitions are disabled by configuration."
            );
        }

        // Unconditional fail-closed block for PUBLIC -> PRIVATE until verified per-package R2 delete + CDN purge evidence exists
        if (toPrivate && (publicObjectsAccessible
                || !hasVerifiedPublicArtifactRetirement(request.audioAssetId(), request.sourceVersionNumber()))) {
            return new HlsTrackTransitionResultDTO(
                    false,
                    "BLOCKED",
                    "PRIVATE",
                    existingPublicOpt.isPresent() ? HlsStorageDestination.PUBLIC_HLS.name() : "NONE",
                    existingPublicOpt.map(TrackPackageRecord::packageUuid).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::id).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::basePrefix).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::entryManifestKey).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::entryManifestSha256).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::totalSizeBytes).orElse(0L),
                    existingPublicOpt.map(TrackPackageRecord::objectCount).orElse(0),
                    existingPublicOpt.isPresent(),
                    true,
                    false,
                    "PUBLIC_TO_PRIVATE_RETIREMENT_UNVERIFIED",
                    "PUBLIC -> PRIVATE blocked unconditionally: verified per-package public R2 deletion and CDN purge evidence do not exist; prior public URLs may remain accessible."
            );
        }

        // Unconditional fail-closed block for PRIVATE -> PUBLIC until an atomic pre-commit publication boundary exists
        if (toPublic && !hasVerifiedAtomicPublicPublicationBoundary(request.audioAssetId(), request.sourceVersionNumber())) {
            return new HlsTrackTransitionResultDTO(
                    false,
                    "BLOCKED",
                    "PUBLIC",
                    existingPublicOpt.isPresent() ? HlsStorageDestination.PUBLIC_HLS.name() : "NONE",
                    existingPublicOpt.map(TrackPackageRecord::packageUuid).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::id).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::basePrefix).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::entryManifestKey).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::entryManifestSha256).orElse(null),
                    existingPublicOpt.map(TrackPackageRecord::totalSizeBytes).orElse(0L),
                    existingPublicOpt.map(TrackPackageRecord::objectCount).orElse(0),
                    existingPublicOpt.isPresent(),
                    publicObjectsAccessible,
                    false,
                    "PRIVATE_TO_PUBLIC_PUBLICATION_BOUNDARY_UNVERIFIED",
                    "PRIVATE -> PUBLIC blocked unconditionally: PUBLIC_R2 lacks an atomic pre-commit publication boundary."
            );
        }

        BooleanSupplier keepAlive = leaseKeepAlive != null ? leaseKeepAlive : () -> true;
        if (!keepAlive.getAsBoolean()) {
            throw new IllegalStateException("Transition copy lease expired or lost prior to remote copy.");
        }

        HlsStorageDestination targetDest = toPrivate
                ? HlsStorageDestination.PRIVATE_HLS
                : HlsStorageDestination.PUBLIC_HLS;
        HlsStorageDestination sourceDest = toPrivate
                ? HlsStorageDestination.PUBLIC_HLS
                : HlsStorageDestination.PRIVATE_HLS;

        Optional<TrackPackageRecord> sourcePkgOpt = trackPackagePort.findReadyPackage(
                request.audioAssetId(), request.sourceVersionNumber(), HlsPackageMode.AUDIO_ONLY, sourceDest
        );

        Optional<TrackPackageRecord> alreadyTargetOpt = trackPackagePort.findReadyPackage(
                request.audioAssetId(), request.sourceVersionNumber(), HlsPackageMode.AUDIO_ONLY, targetDest
        );
        if (alreadyTargetOpt.isPresent()) {
            requireLeaseAlive(keepAlive, "before completing already-READY transition");
            TrackPackageRecord existing = alreadyTargetOpt.get();
            if (request.expectedSourcePackageId() != null
                    && sourcePkgOpt.isPresent()
                    && !request.expectedSourcePackageId().equals(sourcePkgOpt.get().id())) {
                throw new IllegalStateException(
                        "Source READY package identity changed before transition completion; expected="
                                + request.expectedSourcePackageId() + ", actual=" + sourcePkgOpt.get().id()
                );
            }
            boolean revoked = false;
            if (toPrivate) {
                enqueueTrackAndEntryRevocationTx(
                        request.trackId(),
                        request.entryId(),
                        request.newRevocationEpoch(),
                        now,
                        keepAlive
                );
                revoked = true;
            }
            requireLeaseAlive(keepAlive, "after already-READY transition preparation");
            return new HlsTrackTransitionResultDTO(
                    true,
                    "COMPLETED",
                    normalizedMode,
                    targetDest.name(),
                    existing.packageUuid(),
                    sourcePkgOpt.map(TrackPackageRecord::id).orElse(null),
                    existing.basePrefix(),
                    existing.entryManifestKey(),
                    existing.entryManifestSha256(),
                    existing.totalSizeBytes(),
                    existing.objectCount(),
                    true,
                    toPublic || publicObjectsAccessible,
                    revoked,
                    null,
                    "Verified READY package present at destination " + targetDest.name()
            );
        }

        if (sourcePkgOpt.isEmpty()) {
            return new HlsTrackTransitionResultDTO(
                    false,
                    "BLOCKED",
                    normalizedMode,
                    "NONE",
                    null,
                    null,
                    null,
                    null,
                    null,
                    0L,
                    0,
                    false,
                    publicObjectsAccessible,
                    false,
                    "NO_COMPATIBLE_READY_PACKAGE",
                    "No READY AUDIO_ONLY HLS package found yet on " + sourceDest.name()
            );
        }

        TrackPackageRecord sourcePkg = sourcePkgOpt.get();
        if (request.expectedSourcePackageId() != null && !request.expectedSourcePackageId().equals(sourcePkg.id())) {
            throw new IllegalStateException(
                    "Source READY package identity mismatch; expected="
                            + request.expectedSourcePackageId() + ", actual=" + sourcePkg.id()
            );
        }

        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Remote R2 copy must NEVER run inside an active database transaction."
            );
        }

        if (dualStoragePort == null) {
            throw new IllegalStateException(
                    "Dual-destination HLS R2 storage is dormant/disabled; cannot copy live package bytes."
            );
        }

        String rawArtifactsManifestJson = sourcePkg.artifactsManifestJson();
        if (rawArtifactsManifestJson == null) {
            rawArtifactsManifestJson = trackPackagePort.findById(sourcePkg.id())
                    .map(TrackPackageRecord::artifactsManifestJson)
                    .orElse(null);
        }
        HlsTypedPackageManifest sourceManifest = HlsTypedPackageManifestJsonCodec.deserialize(
                rawArtifactsManifestJson
        );
        if (sourceManifest.identity().destination() != sourceDest
                || !sourceManifest.identity().assetId().equals(sourcePkg.assetId())
                || sourceManifest.identity().versionNumber() != sourcePkg.sourceVersionNumber()) {
            throw new IllegalStateException("Source manifest identity does not match persisted package record.");
        }

        UUID targetPackageUuid = UUID.randomUUID();
        StorageKey targetPrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY,
                sourcePkg.assetId(),
                sourcePkg.sourceVersionNumber(),
                targetPackageUuid
        );

        // Execute manifest-verified streaming copy & remote verification strictly OUTSIDE DB TX with heartbeat lease checks.
        HlsTypedPackageVerification verifiedCopy = dualStoragePort.copyTypedPackageNonDestructively(
                sourceManifest,
                targetDest,
                targetPrefix,
                keepAlive
        );

        if (!keepAlive.getAsBoolean()) {
            throw new IllegalStateException("Transition copy lease expired or superseded after remote copy; aborting READY registration.");
        }

        HlsTypedPackageManifest targetManifest = remapManifestForTarget(sourceManifest, verifiedCopy);
        String serializedTargetManifest = HlsTypedPackageManifestJsonCodec.serialize(targetManifest);

        TrackPackageRecord newRecord = new TrackPackageRecord(
                UUID.randomUUID(),
                sourcePkg.assetId(),
                sourcePkg.sourceVersionId(),
                sourcePkg.sourceVersionNumber(),
                verifiedCopy.packageUuid(),
                HlsPackageMode.AUDIO_ONLY,
                targetDest,
                verifiedCopy.storageProviderId().value(),
                verifiedCopy.storageBucketName(),
                verifiedCopy.basePrefix().value(),
                verifiedCopy.entryManifestKey().value(),
                verifiedCopy.entryManifestSha256().value(),
                sourcePkg.targetVideoPackageId(),
                sourcePkg.segmentDurationSeconds(),
                sourcePkg.durationSeconds(),
                sourcePkg.sampleRateHz(),
                sourcePkg.channels(),
                verifiedCopy.renditionsSummaryJson(),
                serializedTargetManifest,
                verifiedCopy.verifiedTotalBytes(),
                verifiedCopy.verifiedObjectCount(),
                "READY",
                now,
                verifiedCopy.verifiedAt(),
                now
        );

        final AtomicReference<TrackPackageRecord> activeTargetRef = new AtomicReference<>(newRecord);
        final boolean transactionalPostCopy =
                transactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive();

        Runnable commitUnit = () -> {
            requireLeaseAlive(keepAlive, "inside post-copy persistence transaction");
            TrackPackageRecord currentSource = trackPackagePort.findReadyPackage(
                    sourcePkg.assetId(),
                    sourcePkg.sourceVersionNumber(),
                    HlsPackageMode.AUDIO_ONLY,
                    sourceDest
            ).orElseThrow(() -> new IllegalStateException(
                    "Source package [" + sourcePkg.id() + "] is no longer READY after remote copy."
            ));
            if (!sourcePkg.id().equals(currentSource.id())) {
                throw new IllegalStateException(
                        "Source READY package identity changed concurrently from "
                                + sourcePkg.id() + " to " + currentSource.id()
                );
            }
            Optional<TrackPackageRecord> existingTarget = trackPackagePort.findReadyPackage(
                    sourcePkg.assetId(),
                    sourcePkg.sourceVersionNumber(),
                    HlsPackageMode.AUDIO_ONLY,
                    targetDest
            );
            if (existingTarget.isPresent()) {
                activeTargetRef.set(existingTarget.get());
            } else if (transactionalPostCopy || TransactionSynchronizationManager.isActualTransactionActive()) {
                // Never catch DataIntegrityViolationException and continue inside an active/rollback-only JPA TX.
                // A uq_hls_track_pkg_one_ready collision rolls back this attempt cleanly so the outer retry
                // adopts the committed winner in a brand-new transaction.
                activeTargetRef.set(trackPackagePort.saveNewReadyPackage(newRecord));
            } else {
                try {
                    activeTargetRef.set(trackPackagePort.saveNewReadyPackage(newRecord));
                } catch (DataIntegrityViolationException raceEx) {
                    TrackPackageRecord winner = trackPackagePort.findReadyPackage(
                            sourcePkg.assetId(),
                            sourcePkg.sourceVersionNumber(),
                            HlsPackageMode.AUDIO_ONLY,
                            targetDest
                    ).orElseThrow(() -> raceEx);
                    activeTargetRef.set(winner);
                }
            }
            // Non-destructive preserve-source policy (Section 5): NEVER auto-supersede global reusable AUDIO_ONLY source packages!
            if (toPrivate) {
                requireLeaseAlive(keepAlive, "before post-copy revocation outbox enqueue");
                enqueueTrackAndEntryRevocationInternal(request.trackId(), request.entryId(), request.newRevocationEpoch(), now);
            }
        };

        if (transactionalPostCopy) {
            executeTransactionWithBoundedRetry(keepAlive, true, () -> {
                activeTargetRef.set(newRecord);
                commitUnit.run();
            });
        } else {
            commitUnit.run();
        }
        requireLeaseAlive(keepAlive, "after post-copy READY persistence");

        TrackPackageRecord persistedTarget = activeTargetRef.get();
        String note = toPrivate
                ? "Verified copy staged to PRIVATE_HLS; revocation outbox enqueued; source preserved."
                : "Manifest-verified copy staged at PUBLIC_HLS; global source package preserved READY.";

        return new HlsTrackTransitionResultDTO(
                true,
                "COMPLETED",
                normalizedMode,
                targetDest.name(),
                persistedTarget.packageUuid(),
                sourcePkg.id(),
                persistedTarget.basePrefix(),
                persistedTarget.entryManifestKey(),
                persistedTarget.entryManifestSha256(),
                persistedTarget.totalSizeBytes(),
                persistedTarget.objectCount(),
                true,
                toPublic || publicObjectsAccessible,
                toPrivate,
                null,
                note
        );
    }

    /**
     * Non-destructive post-commit finalizer (Section 5): preserves global reusable {@code AUDIO_ONLY}
     * source {@code READY} packages intact so sibling {@code ScreenEntry} references remain playable
     * without unlocked reference-count guesses or remote deletion.
     */
    @Override
    public boolean finalizeSourcePackageSupersession(UUID sourcePackageId, Instant supersededAt) {
        return true;
    }

    @Override
    public void ensurePrivateTrackRevocationInitialized(UUID trackId, UUID entryId, long revocationEpoch, Instant now) {
        Objects.requireNonNull(trackId, "trackId cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        if (revocationEpoch < 1L) {
            throw new IllegalArgumentException("revocationEpoch must be >= 1.");
        }
        Instant ts = now != null ? now : Instant.now();
        enqueueTrackAndEntryRevocationTx(trackId, entryId, revocationEpoch, ts);
    }

    @Override
    public Optional<ReadyTrackPackageDTO> findLatestReadyTrackPackage(
            UUID assetId,
            int sourceVersionNumber,
            String packageMode,
            String storageDestination
    ) {
        if (assetId == null || sourceVersionNumber < 1 || packageMode == null || storageDestination == null) {
            return Optional.empty();
        }
        return trackPackagePort.findReadyPackage(
                assetId,
                sourceVersionNumber,
                HlsPackageMode.valueOf(packageMode),
                HlsStorageDestination.valueOf(storageDestination)
        ).map(r -> new ReadyTrackPackageDTO(
                r.id(),
                r.assetId(),
                r.sourceVersionNumber(),
                r.packageUuid(),
                r.packageMode().name(),
                r.destination().name(),
                r.storageBucketName(),
                r.basePrefix(),
                r.entryManifestKey(),
                r.entryManifestSha256(),
                r.renditionsJson(),
                r.totalSizeBytes(),
                r.objectCount(),
                r.status()
        ));
    }

    private static HlsTypedPackageManifest remapManifestForTarget(
            HlsTypedPackageManifest sourceManifest,
            HlsTypedPackageVerification verifiedTarget
    ) {
        var id = new com.universe.media.application.ports.storage.HlsTypedPackageIdentity(
                verifiedTarget.assetId(),
                verifiedTarget.versionNumber(),
                verifiedTarget.packageUuid(),
                verifiedTarget.packageMode(),
                verifiedTarget.destination(),
                verifiedTarget.storageProviderId(),
                verifiedTarget.basePrefix(),
                verifiedTarget.entryManifestKey()
        );
        var remapped = sourceManifest.orderedArtifacts().stream()
                .map(src -> new com.universe.media.application.ports.storage.HlsTypedArtifactDescriptor(
                        verifiedTarget.packageMode(),
                        src.relativePath(),
                        HlsPackageKeyValidator.buildAndValidateObjectKey(
                                verifiedTarget.packageMode(),
                                verifiedTarget.basePrefix(),
                                src.relativePath()
                        ),
                        src.sizeBytes(),
                        src.sha256(),
                        src.artifactType(),
                        src.contentType(),
                        src.uploadStage()
                ))
                .toList();
        return new HlsTypedPackageManifest(id, remapped, sourceManifest.renditionsSummaryJson());
    }

    private void enqueueTrackAndEntryRevocationTx(UUID trackId, UUID entryId, long newRevocationEpoch, Instant now) {
        enqueueTrackAndEntryRevocationTx(trackId, entryId, newRevocationEpoch, now, () -> true);
    }

    private void enqueueTrackAndEntryRevocationTx(
            UUID trackId,
            UUID entryId,
            long newRevocationEpoch,
            Instant now,
            BooleanSupplier keepAlive
    ) {
        BooleanSupplier effectiveKeepAlive = keepAlive != null ? keepAlive : () -> true;
        if (transactionTemplate != null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            executeTransactionWithBoundedRetry(effectiveKeepAlive, false, () -> {
                requireLeaseAlive(effectiveKeepAlive, "before revocation outbox enqueue");
                enqueueTrackAndEntryRevocationInternal(trackId, entryId, newRevocationEpoch, now);
            });
        } else {
            requireLeaseAlive(effectiveKeepAlive, "before revocation outbox enqueue");
            enqueueTrackAndEntryRevocationInternal(trackId, entryId, newRevocationEpoch, now);
        }
    }

    private void executeTransactionWithBoundedRetry(
            BooleanSupplier keepAlive,
            boolean allowReadyPackageCollisionRetry,
            Runnable work
    ) {
        BooleanSupplier effectiveKeepAlive = keepAlive != null ? keepAlive : () -> true;
        for (int attempt = 1; attempt <= MAX_TX_CONCURRENCY_ATTEMPTS; attempt++) {
            requireLeaseAlive(effectiveKeepAlive, "before DB commit attempt #" + attempt);
            try {
                transactionTemplate.executeWithoutResult(status -> work.run());
                return;
            } catch (RuntimeException ex) {
                if (!isRetryableTransactionConflict(ex, allowReadyPackageCollisionRetry)
                        || attempt >= MAX_TX_CONCURRENCY_ATTEMPTS) {
                    throw ex;
                }
                requireLeaseAlive(effectiveKeepAlive, "after retryable DB conflict on attempt #" + attempt);
                if (!Thread.currentThread().isInterrupted()) {
                    long baseMillis = Math.min(40L, 5L * attempt);
                    long jitterMillis = ThreadLocalRandom.current().nextLong(0L, 6L);
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(baseMillis + jitterMillis));
                }
            }
        }
    }

    private static void requireLeaseAlive(BooleanSupplier keepAlive, String stage) {
        if (Thread.currentThread().isInterrupted() || (keepAlive != null && !keepAlive.getAsBoolean())) {
            throw new IllegalStateException("Transition copy lease expired or superseded " + stage + ".");
        }
    }

    private static boolean isRetryableTransactionConflict(Throwable ex, boolean allowReadyPackageCollisionRetry) {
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
                if (code == 1062 && isRetryableUniqueConstraintMessage(sqlEx.getMessage(), allowReadyPackageCollisionRetry)) {
                    return true;
                }
            }
            if (cursor instanceof DataIntegrityViolationException
                    && isRetryableUniqueConstraintMessage(cursor.getMessage(), allowReadyPackageCollisionRetry)) {
                return true;
            }
            cursor = cursor.getCause();
        }
        return false;
    }

    private static boolean isRetryableUniqueConstraintMessage(String message, boolean allowReadyPackageCollisionRetry) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        if (lower.contains("uq_hls_track_rev_scope_seq") || lower.contains("uq_hls_track_rev_idemp")) {
            return true;
        }
        return allowReadyPackageCollisionRetry && lower.contains("uq_hls_track_pkg_one_ready");
    }

    private void enqueueTrackAndEntryRevocationInternal(UUID trackId, UUID entryId, long newRevocationEpoch, Instant now) {
        trackPackagePort.enqueueRevocationIdempotent(
                "track:" + trackId + ":epoch:" + newRevocationEpoch,
                "TRACK",
                "track:" + trackId,
                newRevocationEpoch,
                now
        );
        trackPackagePort.enqueueRevocationIdempotent(
                "entry:" + entryId + ":init",
                "ENTRY",
                "entry:" + entryId,
                1L,
                now
        );
    }
}
