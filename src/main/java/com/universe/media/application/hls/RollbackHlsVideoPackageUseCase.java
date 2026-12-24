package com.universe.media.application.hls;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase.AudioDependencyLockSetChangedException;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService.ReceiptProductionResult;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsRenditionReusePolicy.RemoteVerificationReceipt;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.StorageKey;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Safe O(1), zero-reencode, zero-copy backend rollback service restoring a retained prior
 * {@code SUPERSEDED} immutable {@code VIDEO_ONLY} track package back to {@code READY}
 * (MS08-VIDEO-OPTIMIZATION04B).
 *
 * <p><strong>Safety Guarantees:</strong>
 * <ul>
 *     <li>Verifies physical remote availability of EVERY referenced rendition AND the target
 *     package's {@code master.m3u8} strictly OUTSIDE any DB transaction — never rolls back to a
 *     package whose objects are missing.</li>
 *     <li>Rejects rollback while an active packaging job is in progress on the same source version.</li>
 *     <li>Acquires locks in the unified Global Lock Order ({@code MediaAsset(video + dependent audio)
 *     UUID ASC -> MediaVideoPackagingJob -> MediaHlsTrackPackages id ASC -> MediaHlsVideoRenditions
 *     id ASC -> Refs}) with bounded deadlock/lock-set retry.</li>
 *     <li>Atomically transitions {@code P2 READY -> SUPERSEDED} (preserving {@code P2}'s
 *     {@code ROLLBACK_RETAINED} references for in-flight playback), restores {@code P1 SUPERSEDED -> READY}
 *     ({@code ROLLBACK_RETAINED -> ACTIVE_PACKAGE}), and rebinds compatible dependent
 *     {@code READY AUDIO_ONLY} packages {@code P2 -> P1} with audit history ({@code ROLLBACK_RESTORE}).</li>
 * </ul>
 */
@Service
public class RollbackHlsVideoPackageUseCase {

    public static final String AUDIO_TRANSITION_ROLLBACK_RESTORE = "ROLLBACK_RESTORE";

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final MediaHlsVideoRenditionPort renditionPort;
    private final HlsRenditionOwnershipService ownershipService;
    private final HlsRenditionRemoteVerificationService remoteVerificationService;
    private final ClockPort clockPort;
    private final TransactionTemplate writeTransactionTemplate;

    @Autowired
    public RollbackHlsVideoPackageUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            HlsRenditionOwnershipService ownershipService,
            HlsRenditionRemoteVerificationService remoteVerificationService,
            ClockPort clockPort,
            @Autowired(required = false) PlatformTransactionManager transactionManager
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort, "mediaAssetRepositoryPort cannot be null."
        );
        this.packagingJobRepositoryPort = Objects.requireNonNull(
                packagingJobRepositoryPort, "packagingJobRepositoryPort cannot be null."
        );
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
        this.renditionPort = Objects.requireNonNull(renditionPort, "renditionPort cannot be null.");
        this.ownershipService = Objects.requireNonNull(ownershipService, "ownershipService cannot be null.");
        this.remoteVerificationService = Objects.requireNonNull(
                remoteVerificationService, "remoteVerificationService cannot be null."
        );
        this.clockPort = Objects.requireNonNull(clockPort, "clockPort cannot be null.");
        if (transactionManager != null) {
            TransactionTemplate tt = new TransactionTemplate(transactionManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            this.writeTransactionTemplate = tt;
        } else {
            this.writeTransactionTemplate = null;
        }
    }

    public record RollbackResult(
            TrackPackageRecord restoredActiveVideoPackage,
            UUID supersededPreviousActivePackageId,
            int restoredAudioBindingCount,
            int remoteVerificationListRequests,
            int remoteVerificationGetRequests
    ) {
    }

    public RollbackResult execute(
            UUID videoAssetId,
            UUID targetRollbackPackageId,
            UUID expectedCurrentActivePackageId
    ) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        Objects.requireNonNull(targetRollbackPackageId, "targetRollbackPackageId cannot be null.");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "RollbackHlsVideoPackageUseCase.execute must begin outside a DB transaction so remote "
                            + "verification executes without holding database locks."
            );
        }

        // Phase 1 (Pre-TX, read-only + bounded remote verification): verify target rollback package & physical objects
        TrackPackageRecord targetPkg = trackPackagePort.findById(targetRollbackPackageId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Rollback target package not found: " + targetRollbackPackageId
                ));
        if (!videoAssetId.equals(targetPkg.assetId())
                || targetPkg.packageMode() != HlsPackageMode.VIDEO_ONLY
                || targetPkg.destination() != HlsStorageDestination.PUBLIC_HLS) {
            throw new IllegalArgumentException(
                    "Rollback target package [" + targetRollbackPackageId + "] does not belong to PUBLIC VIDEO_ONLY asset ["
                            + videoAssetId + "]."
            );
        }
        if (!"SUPERSEDED".equals(targetPkg.status())) {
            throw new IllegalStateException(
                    "Rollback target package [" + targetRollbackPackageId + "] must be SUPERSEDED, actual=" + targetPkg.status()
            );
        }
        if (targetPkg.effectiveStorageLayout() != HlsTrackPackageStorageLayout.SHARED_IMMUTABLE_RENDITIONS) {
            throw new IllegalStateException(
                    "Rollback target package [" + targetRollbackPackageId
                            + "] does not use SHARED_IMMUTABLE_RENDITIONS layout."
            );
        }

        List<MediaHlsPackageRenditionRef> targetRefs =
                renditionPort.findRefsByPackageIdOrderBySortOrderAsc(targetRollbackPackageId);
        if (targetRefs.isEmpty()) {
            throw new IllegalStateException(
                    "Rollback target package [" + targetRollbackPackageId + "] has no retained rendition references."
            );
        }
        for (MediaHlsPackageRenditionRef ref : targetRefs) {
            if (ref.refRole() != HlsPackageRenditionRefRole.ROLLBACK_RETAINED) {
                throw new IllegalStateException(
                        "Rollback target package [" + targetRollbackPackageId + "] reference [" + ref.id()
                                + "] has unexpected role " + ref.refRole() + " (expected ROLLBACK_RETAINED)."
                );
            }
        }

        // Verify target package master.m3u8 exists remotely with matching SHA-256
        int totalListReqs = 0;
        int totalGetReqs = 0;
        ContentHash expectedMasterSha = targetPkg.entryManifestSha256() != null
                ? ContentHash.of(targetPkg.entryManifestSha256())
                : null;
        RemoteObjectDigestResult masterCheck = remoteVerificationService.inspectEntryManifestObject(
                HlsStorageDestination.PUBLIC_HLS,
                targetPkg.storageBucketName(),
                StorageKey.of(targetPkg.entryManifestKey()),
                expectedMasterSha
        );
        totalGetReqs += masterCheck.getRequestCount();
        if (!masterCheck.present()
                || (expectedMasterSha != null && !expectedMasterSha.equals(masterCheck.observedSha256()))) {
            throw new IllegalStateException(
                    "Refusing rollback to package [" + targetRollbackPackageId
                            + "]: entry manifest master.m3u8 is missing or digest-mismatched in remote storage ("
                            + masterCheck.diagnosticDetail() + ")."
            );
        }

        // Hydrate and remotely verify EVERY rendition referenced by the rollback target package
        Map<UUID, RemoteVerificationReceipt> verifiedReceipts = new HashMap<>(targetRefs.size());
        for (MediaHlsPackageRenditionRef ref : targetRefs) {
            MediaHlsVideoRendition hydrated = renditionPort.findById(ref.renditionId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Rollback target rendition [" + ref.renditionId() + "] no longer exists."
                    ));
            if (hydrated.getStatus() != HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
                throw new IllegalStateException(
                        "Refusing rollback: referenced rendition [" + hydrated.getId()
                                + "] is not VERIFIED_AVAILABLE (status=" + hydrated.getStatus() + ")."
                );
            }
            ReceiptProductionResult receiptRes = remoteVerificationService.produceReceipt(hydrated, false, () -> false);
            totalListReqs += receiptRes.listRequestCount();
            totalGetReqs += receiptRes.getRequestCount();
            if (!receiptRes.isVerified()) {
                throw new IllegalStateException(
                        "Refusing rollback to package [" + targetRollbackPackageId + "]: referenced rendition ["
                                + hydrated.getId() + "] failed remote verification (" + receiptRes.status() + ": "
                                + receiptRes.detail() + ")."
                );
            }
            verifiedReceipts.put(hydrated.getId(), receiptRes.receipt());
        }

        // Phase 2: Discover current active package + dependent audio assets and commit rollback atomically with bounded lock retry
        final Set<UUID> discoveredAudioAssets = new LinkedHashSet<>();
        Optional<TrackPackageRecord> currentActivePreRead = trackPackagePort.findReadyPackage(
                videoAssetId,
                targetPkg.sourceVersionNumber(),
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        if (currentActivePreRead.isPresent()) {
            for (TrackPackageRecord audioPkg : trackPackagePort
                    .findReadyAudioPackagesTargetingVideoPackage(currentActivePreRead.get().id())) {
                discoveredAudioAssets.add(audioPkg.assetId());
            }
        }

        final UUID targetSourceVersionId = targetPkg.sourceVersionId();
        final int targetSourceVersionNumber = targetPkg.sourceVersionNumber();
        final List<UUID> phase1SortedTargetRenditionIds = targetRefs.stream()
                .map(MediaHlsPackageRenditionRef::renditionId)
                .distinct()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        final int listCountFinal = totalListReqs;
        final int getCountFinal = totalGetReqs;
        return CompleteVerifiedIncrementalHlsPublicationUseCase.executeWithBoundedLockRetry(
                CompleteVerifiedIncrementalHlsPublicationUseCase.DEFAULT_MAX_DEADLOCK_RETRIES,
                () -> {
                    try {
                        if (writeTransactionTemplate != null) {
                            return writeTransactionTemplate.execute(status -> commitRollbackInTx(
                                    videoAssetId,
                                    targetRollbackPackageId,
                                    targetSourceVersionId,
                                    targetSourceVersionNumber,
                                    phase1SortedTargetRenditionIds,
                                    expectedCurrentActivePackageId,
                                    verifiedReceipts,
                                    discoveredAudioAssets,
                                    listCountFinal,
                                    getCountFinal
                            ));
                        }
                        return commitRollbackInTx(
                                videoAssetId,
                                targetRollbackPackageId,
                                targetSourceVersionId,
                                targetSourceVersionNumber,
                                phase1SortedTargetRenditionIds,
                                expectedCurrentActivePackageId,
                                verifiedReceipts,
                                discoveredAudioAssets,
                                listCountFinal,
                                getCountFinal
                        );
                    } catch (AudioDependencyLockSetChangedException lockSetChanged) {
                        discoveredAudioAssets.addAll(lockSetChanged.missingAudioAssetIds());
                        throw lockSetChanged;
                    }
                }
        );
    }

    private RollbackResult commitRollbackInTx(
            UUID videoAssetId,
            UUID targetRollbackPackageId,
            UUID targetSourceVersionId,
            int targetSourceVersionNumber,
            List<UUID> expectedTargetRenditionIdsAsc,
            UUID expectedCurrentActivePackageId,
            Map<UUID, RemoteVerificationReceipt> verifiedReceipts,
            Set<UUID> preLockedAudioAssetIds,
            int listReqCount,
            int getReqCount
    ) {
        // T1: Lock all MediaAssets (video + dependent audio) in deterministic UUID string ASC order
        Set<UUID> allAssetIds = new LinkedHashSet<>();
        allAssetIds.add(videoAssetId);
        allAssetIds.addAll(preLockedAudioAssetIds);
        List<UUID> sortedAssetIds = allAssetIds.stream()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        Map<UUID, MediaAsset> lockedAssets = new HashMap<>(sortedAssetIds.size());
        for (UUID id : sortedAssetIds) {
            MediaAsset locked = mediaAssetRepositoryPort.findByIdForUpdate(id)
                    .orElseThrow(() -> new MediaAssetNotFoundException(id));
            lockedAssets.put(id, locked);
        }
        MediaAsset videoAsset = lockedAssets.get(videoAssetId);
        if (videoAsset.getStatus() != MediaAssetStatus.ACTIVE || videoAsset.getMediaType() != MediaType.VIDEO) {
            throw new IllegalStateException("Cannot roll back non-ACTIVE video asset [" + videoAssetId + "].");
        }
        if (videoAsset.getCurrentVersionNumber() != targetSourceVersionNumber) {
            throw new IllegalStateException(
                    "Cannot roll back to package [" + targetRollbackPackageId + "] of non-current source version v"
                            + targetSourceVersionNumber + " (current=v" + videoAsset.getCurrentVersionNumber() + ")."
            );
        }

        // T2: Reject rollback if any active packaging job is in progress on this source version
        Optional<MediaVideoPackagingJob> activeJob =
                packagingJobRepositoryPort.findActiveBySourceVersionIdForUpdate(targetSourceVersionId);
        if (activeJob.isPresent()) {
            throw new IllegalStateException(
                    "Cannot roll back while active packaging job [" + activeJob.get().getId()
                            + "] (" + activeJob.get().getStatus() + ") is in progress."
            );
        }

        // T7-2: Lock all track packages for videoAsset in deterministic id ASC order
        List<TrackPackageRecord> lockedVideoPackages = trackPackagePort.findByAssetIdForUpdateOrderByIdAsc(videoAssetId);
        TrackPackageRecord lockedTarget = lockedVideoPackages.stream()
                .filter(p -> targetRollbackPackageId.equals(p.id()))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("Rollback target package not found under lock."));
        if (!targetSourceVersionId.equals(lockedTarget.sourceVersionId())
                || lockedTarget.sourceVersionNumber() != targetSourceVersionNumber) {
            throw new IllegalStateException(
                    "Rollback target package [" + targetRollbackPackageId + "] source identity mismatch under lock."
            );
        }
        if (!"SUPERSEDED".equals(lockedTarget.status())) {
            throw new IllegalStateException(
                    "Rollback target package [" + targetRollbackPackageId + "] is no longer SUPERSEDED (status="
                            + lockedTarget.status() + ")."
            );
        }

        TrackPackageRecord currentActive = lockedVideoPackages.stream()
                .filter(p -> "READY".equals(p.status())
                        && p.packageMode() == HlsPackageMode.VIDEO_ONLY
                        && p.destination() == HlsStorageDestination.PUBLIC_HLS
                        && p.sourceVersionNumber() == lockedTarget.sourceVersionNumber())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(
                        "No current READY VIDEO_ONLY package exists for asset [" + videoAssetId + "] v"
                                + lockedTarget.sourceVersionNumber() + "."
                ));
        if (expectedCurrentActivePackageId != null && !expectedCurrentActivePackageId.equals(currentActive.id())) {
            throw new IllegalStateException(
                    "Active VIDEO_ONLY package changed concurrently before rollback: expected="
                            + expectedCurrentActivePackageId + ", actual=" + currentActive.id()
            );
        }
        if (currentActive.id().equals(lockedTarget.id())) {
            throw new IllegalStateException("Target rollback package is already active.");
        }

        // Lock dependent READY AUDIO_ONLY packages currently pointing to P2
        List<TrackPackageRecord> dependentAudioPackages = trackPackagePort
                .findReadyAudioPackagesTargetingVideoPackageForUpdateOrderByIdAsc(currentActive.id());
        Set<UUID> missingAudioLocks = new HashSet<>();
        for (TrackPackageRecord audioPkg : dependentAudioPackages) {
            if (!lockedAssets.containsKey(audioPkg.assetId())) {
                missingAudioLocks.add(audioPkg.assetId());
            }
        }
        if (!missingAudioLocks.isEmpty()) {
            throw new AudioDependencyLockSetChangedException(missingAudioLocks);
        }
        CompleteVerifiedIncrementalHlsPublicationUseCase.validateDependentAudioPackagesCompatibleForRebinding(
                currentActive, lockedTarget, dependentAudioPackages, lockedAssets
        );

        // T8: Lock all target rollback video renditions FIRST in deterministic id ASC order
        List<MediaHlsVideoRendition> lockedRenditions =
                renditionPort.findByIdsForUpdateOrderByIdAsc(expectedTargetRenditionIdsAsc);
        if (lockedRenditions.size() != expectedTargetRenditionIdsAsc.size()) {
            throw new IllegalStateException("One or more rollback target renditions disappeared under lock.");
        }

        // T9: Lock target package rendition refs SECOND and verify exact membership & ROLLBACK_RETAINED role
        List<MediaHlsPackageRenditionRef> lockedTargetRefs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(lockedTarget.id());
        if (lockedTargetRefs.isEmpty()) {
            throw new IllegalStateException("Rollback target package has no retained references under lock.");
        }
        List<UUID> lockedRefRenditionIdsAsc = lockedTargetRefs.stream()
                .map(MediaHlsPackageRenditionRef::renditionId)
                .distinct()
                .sorted(Comparator.comparing(UUID::toString))
                .toList();
        if (!lockedRefRenditionIdsAsc.equals(expectedTargetRenditionIdsAsc)) {
            throw new IllegalStateException(
                    "Rollback target package [" + lockedTarget.id()
                            + "] rendition reference set changed concurrently before lock acquisition."
            );
        }
        for (MediaHlsPackageRenditionRef ref : lockedTargetRefs) {
            if (ref.refRole() != HlsPackageRenditionRefRole.ROLLBACK_RETAINED) {
                throw new IllegalStateException(
                        "Rollback target package [" + lockedTarget.id() + "] reference [" + ref.id()
                                + "] is no longer ROLLBACK_RETAINED under lock (actual=" + ref.refRole() + ")."
                );
            }
        }
        Instant lockedNow = clockPort.now();
        for (MediaHlsVideoRendition rendition : lockedRenditions) {
            if (rendition.getStatus() != HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
                throw new IllegalStateException(
                        "Rollback target rendition [" + rendition.getId() + "] is no longer VERIFIED_AVAILABLE."
                );
            }
            RemoteVerificationReceipt receipt = verifiedReceipts.get(rendition.getId());
            if (!remoteVerificationService.isReceiptStillValidForLockedRendition(rendition, receipt, lockedNow)) {
                throw new IllegalStateException(
                        "Remote verification receipt for rollback rendition [" + rendition.getId()
                                + "] expired or changed generation before rollback commit."
                );
            }
        }

        // ATOMIC DML ROLLBACK CUTOVER:
        // 1. Supersede P2 (frees uq_hls_track_pkg_one_ready) and retain P2's refs as ROLLBACK_RETAINED
        trackPackagePort.markSupersededWithoutRemoteDelete(
                currentActive.id(),
                lockedNow,
                lockedNow.plus(CompleteVerifiedHybridHlsPackagingJobUseCase.SUPERSEDED_RETENTION_GRACE)
        );
        List<MediaHlsPackageRenditionRef> currentActiveRefs =
                renditionPort.findRefsByPackageIdForUpdateOrderBySortOrderAsc(currentActive.id());
        if (!currentActiveRefs.isEmpty()) {
            ownershipService.transitionPackageReferenceRole(
                    videoAssetId,
                    currentActive.id(),
                    HlsPackageRenditionRefRole.ACTIVE_PACKAGE,
                    null,
                    HlsPackageRenditionRefRole.ROLLBACK_RETAINED
            );
        }

        // 2. Restore P1 SUPERSEDED -> READY and transition P1 refs ROLLBACK_RETAINED -> ACTIVE_PACKAGE
        TrackPackageRecord restoredPkg = trackPackagePort.restoreSupersededPackageToReady(lockedTarget.id(), lockedNow);
        ownershipService.transitionPackageReferenceRole(
                videoAssetId,
                lockedTarget.id(),
                HlsPackageRenditionRefRole.ROLLBACK_RETAINED,
                null,
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE
        );

        // 3. Rebind dependent READY AUDIO_ONLY packages P2 -> P1 with history audit (ROLLBACK_RESTORE)
        int restoredAudioCount = 0;
        for (TrackPackageRecord audioPkg : dependentAudioPackages) {
            trackPackagePort.rebindAudioPackageTargetVideo(
                    audioPkg.id(),
                    currentActive.id(),
                    restoredPkg.id(),
                    AUDIO_TRANSITION_ROLLBACK_RESTORE,
                    null,
                    lockedNow
            );
            restoredAudioCount++;
        }

        return new RollbackResult(restoredPkg, currentActive.id(), restoredAudioCount, listReqCount, getReqCount);
    }
}
