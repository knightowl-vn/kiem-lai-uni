package com.universe.media.application.hls;

import com.universe.media.application.hls.HlsRenditionRemoteVerificationService.ReceiptProductionResult;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService.ReceiptProductionStatus;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.ContentHashStatus;
import com.universe.media.domain.HlsTrackPackageStorageLayout;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaHlsPackageRenditionRef;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.MediaType;
import com.universe.media.domain.StorageKey;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Bounded missing-object detection and explicit delivery recovery eligibility assessor
 * (MS08-VIDEO-OPTIMIZATION04B Section 20).
 *
 * <p>Strictly distinguishes:
 * <ul>
 *     <li>Historical database metadata ({@code READY} row in {@code media_hls_track_packages}).</li>
 *     <li>Actual physical remote availability (via bounded inspection of {@code master.m3u8} and/or
 *     immutable rendition inventories).</li>
 *     <li>Safe zero-copy reuse eligibility vs explicit delivery rebuild eligibility vs source
 *     replacement requirement.</li>
 * </ul>
 *
 * <p>Never mutates or erases historical database records, never automatically triggers full
 * re-encoding, and never returns {@link RecoveryDecision#SAFE_TO_REUSE_FOR_INCREMENTAL} when
 * required remote objects are missing or unverified.
 */
@Service
public class HlsDeliveryAvailabilityAndRecoveryService {

    public enum HistoricalMetadataState {
        NONE,
        READY_LEGACY_EXCLUSIVE,
        READY_SHARED_IMMUTABLE
    }

    public enum PhysicalAvailabilityState {
        NOT_CHECKED,
        VERIFIED_PRESENT,
        PARTIALLY_MISSING,
        MISSING_IN_REMOTE_STORAGE,
        STORAGE_UNAVAILABLE
    }

    public enum RecoveryDecision {
        NO_DELIVERY_MEDIA_YET,
        SAFE_TO_REUSE_FOR_INCREMENTAL,
        EXPLICIT_DELIVERY_REBUILD_REQUIRED,
        SOURCE_REPLACEMENT_REQUIRED,
        REMOTE_CHECK_UNAVAILABLE
    }

    public record RenditionAvailabilityDetail(
            UUID renditionId,
            String qualityTier,
            HlsVideoRenditionStatus dbStatus,
            PhysicalAvailabilityState physicalState,
            List<String> missingRelativePaths,
            String detail
    ) {
    }

    public record DeliveryRecoveryAssessment(
            UUID assetId,
            UUID sourceVersionId,
            int sourceVersionNumber,
            boolean sourceIdentityVerified,
            ContentHash sourceContentSha256,
            HistoricalMetadataState historicalMetadataState,
            UUID activeVideoPackageId,
            PhysicalAvailabilityState physicalAvailabilityState,
            RecoveryDecision decision,
            boolean safeForZeroCopyReuse,
            boolean eligibleForExplicitDeliveryRebuild,
            boolean sourceReplacementRequired,
            List<RenditionAvailabilityDetail> renditionDetails,
            int remoteListRequestCount,
            int remoteGetRequestCount,
            String reasonCode,
            String explanation
    ) {
    }

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final MediaHlsVideoRenditionPort renditionPort;
    private final HlsRenditionRemoteVerificationService remoteVerificationService;

    public HlsDeliveryAvailabilityAndRecoveryService(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            HlsRenditionRemoteVerificationService remoteVerificationService
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort, "mediaAssetRepositoryPort cannot be null."
        );
        this.mediaAssetVersionRepositoryPort = Objects.requireNonNull(
                mediaAssetVersionRepositoryPort, "mediaAssetVersionRepositoryPort cannot be null."
        );
        this.trackPackagePort = Objects.requireNonNull(trackPackagePort, "trackPackagePort cannot be null.");
        this.renditionPort = Objects.requireNonNull(renditionPort, "renditionPort cannot be null.");
        this.remoteVerificationService = Objects.requireNonNull(
                remoteVerificationService, "remoteVerificationService cannot be null."
        );
    }

    /**
     * Evaluates delivery metadata vs physical remote object availability for the current version
     * of {@code videoAssetId}. When {@code verifyRemoteObjects == true}, executes bounded remote
     * inspection strictly outside any active database transaction.
     */
    public DeliveryRecoveryAssessment assessDeliveryAvailability(UUID videoAssetId, boolean verifyRemoteObjects) {
        Objects.requireNonNull(videoAssetId, "videoAssetId cannot be null.");
        if (verifyRemoteObjects && TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "Remote delivery availability verification must execute strictly outside an active DB transaction."
            );
        }

        MediaAsset asset = mediaAssetRepositoryPort.findById(videoAssetId)
                .orElseThrow(() -> new IllegalArgumentException("Video asset not found: " + videoAssetId));
        if (asset.getStatus() != MediaAssetStatus.ACTIVE || asset.getMediaType() != MediaType.VIDEO) {
            return new DeliveryRecoveryAssessment(
                    videoAssetId, null, asset.getCurrentVersionNumber(), false, null,
                    HistoricalMetadataState.NONE, null, PhysicalAvailabilityState.NOT_CHECKED,
                    RecoveryDecision.SOURCE_REPLACEMENT_REQUIRED, false, false, true,
                    List.of(), 0, 0, "ASSET_INACTIVE_OR_NOT_VIDEO",
                    "Asset is not an ACTIVE VIDEO asset (status=" + asset.getStatus() + ")."
            );
        }

        Optional<MediaAssetVersion> versionOpt = asset.getCurrentVersionNumber() >= 1
                ? mediaAssetVersionRepositoryPort.findByAssetIdAndVersionNumber(videoAssetId, asset.getCurrentVersionNumber())
                : Optional.empty();
        if (versionOpt.isEmpty()) {
            return new DeliveryRecoveryAssessment(
                    videoAssetId, null, asset.getCurrentVersionNumber(), false, null,
                    HistoricalMetadataState.NONE, null, PhysicalAvailabilityState.NOT_CHECKED,
                    RecoveryDecision.SOURCE_REPLACEMENT_REQUIRED, false, false, true,
                    List.of(), 0, 0, "SOURCE_VERSION_MISSING",
                    "No authoritative MediaAssetVersion found; source upload or replacement is required."
            );
        }

        MediaAssetVersion currentVersion = versionOpt.get();
        boolean sourceIdentityVerified = currentVersion.getContentHash() != null
                && (currentVersion.getContentHashStatus() == null
                        || currentVersion.getContentHashStatus() == ContentHashStatus.SERVER_COMPUTED);

        Optional<TrackPackageRecord> readyVideoOpt = trackPackagePort.findReadyPackage(
                videoAssetId,
                currentVersion.getVersionNumber(),
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );

        if (readyVideoOpt.isEmpty()) {
            RecoveryDecision decision = sourceIdentityVerified
                    ? RecoveryDecision.NO_DELIVERY_MEDIA_YET
                    : RecoveryDecision.SOURCE_REPLACEMENT_REQUIRED;
            return new DeliveryRecoveryAssessment(
                    videoAssetId,
                    currentVersion.getId(),
                    currentVersion.getVersionNumber(),
                    sourceIdentityVerified,
                    currentVersion.getContentHash(),
                    HistoricalMetadataState.NONE,
                    null,
                    PhysicalAvailabilityState.NOT_CHECKED,
                    decision,
                    false,
                    sourceIdentityVerified,
                    !sourceIdentityVerified,
                    List.of(),
                    0,
                    0,
                    sourceIdentityVerified ? "NO_READY_VIDEO_PACKAGE" : "SOURCE_IDENTITY_UNVERIFIED",
                    sourceIdentityVerified
                            ? "Source identity is valid and no READY video delivery package exists yet; initial immutable publication is eligible."
                            : "Master source identity cannot be verified; explicit source replacement is required."
            );
        }

        TrackPackageRecord activePkg = readyVideoOpt.get();
        HlsTrackPackageStorageLayout layout = activePkg.effectiveStorageLayout();

        // Case A: Legacy EXCLUSIVE_PACKAGE_PREFIX package
        if (layout == HlsTrackPackageStorageLayout.EXCLUSIVE_PACKAGE_PREFIX) {
            int getCount = 0;
            PhysicalAvailabilityState physState = PhysicalAvailabilityState.NOT_CHECKED;
            String reasonCode;
            String explanation;
            if (verifyRemoteObjects) {
                ContentHash expectedMasterSha = activePkg.entryManifestSha256() != null
                        ? ContentHash.of(activePkg.entryManifestSha256())
                        : null;
                RemoteObjectDigestResult masterCheck = remoteVerificationService.inspectEntryManifestObject(
                        HlsStorageDestination.PUBLIC_HLS,
                        activePkg.storageBucketName(),
                        StorageKey.of(activePkg.entryManifestKey()),
                        expectedMasterSha
                );
                getCount = masterCheck.getRequestCount();
                if (!masterCheck.present()) {
                    physState = "Storage port unavailable.".equals(masterCheck.diagnosticDetail())
                            ? PhysicalAvailabilityState.STORAGE_UNAVAILABLE
                            : PhysicalAvailabilityState.MISSING_IN_REMOTE_STORAGE;
                    reasonCode = physState == PhysicalAvailabilityState.STORAGE_UNAVAILABLE
                            ? "REMOTE_STORAGE_UNAVAILABLE"
                            : "LEGACY_DELIVERY_OBJECTS_MISSING";
                    explanation = physState == PhysicalAvailabilityState.STORAGE_UNAVAILABLE
                            ? "Remote storage inspection is unavailable; legacy package cannot qualify for reuse."
                            : "READY legacy package exists in DB, but remote master.m3u8 is missing. Existing source identity remains valid; explicit delivery rebuild is required.";
                } else {
                    physState = PhysicalAvailabilityState.VERIFIED_PRESENT;
                    reasonCode = "LEGACY_PACKAGE_NOT_IMMUTABLE_RENDITION_LAYOUT";
                    explanation = "Active READY package uses legacy exclusive prefix layout and is not eligible for zero-copy incremental reuse; explicit immutable delivery rebuild is required to add qualities without re-encoding later.";
                }
            } else {
                reasonCode = "LEGACY_PACKAGE_NOT_IMMUTABLE_RENDITION_LAYOUT";
                explanation = "Active READY package uses legacy exclusive prefix layout; explicit immutable delivery rebuild is required.";
            }

            RecoveryDecision decision = !sourceIdentityVerified
                    ? RecoveryDecision.SOURCE_REPLACEMENT_REQUIRED
                    : (physState == PhysicalAvailabilityState.STORAGE_UNAVAILABLE
                            ? RecoveryDecision.REMOTE_CHECK_UNAVAILABLE
                            : RecoveryDecision.EXPLICIT_DELIVERY_REBUILD_REQUIRED);
            return new DeliveryRecoveryAssessment(
                    videoAssetId,
                    currentVersion.getId(),
                    currentVersion.getVersionNumber(),
                    sourceIdentityVerified,
                    currentVersion.getContentHash(),
                    HistoricalMetadataState.READY_LEGACY_EXCLUSIVE,
                    activePkg.id(),
                    physState,
                    decision,
                    false,
                    sourceIdentityVerified,
                    !sourceIdentityVerified,
                    List.of(),
                    0,
                    getCount,
                    reasonCode,
                    explanation
            );
        }

        // Case B: SHARED_IMMUTABLE_RENDITIONS package — inspect referenced renditions
        List<MediaHlsPackageRenditionRef> refs =
                renditionPort.findRefsByPackageIdOrderBySortOrderAsc(activePkg.id());
        if (refs.isEmpty()) {
            return new DeliveryRecoveryAssessment(
                    videoAssetId,
                    currentVersion.getId(),
                    currentVersion.getVersionNumber(),
                    sourceIdentityVerified,
                    currentVersion.getContentHash(),
                    HistoricalMetadataState.READY_SHARED_IMMUTABLE,
                    activePkg.id(),
                    PhysicalAvailabilityState.MISSING_IN_REMOTE_STORAGE,
                    sourceIdentityVerified
                            ? RecoveryDecision.EXPLICIT_DELIVERY_REBUILD_REQUIRED
                            : RecoveryDecision.SOURCE_REPLACEMENT_REQUIRED,
                    false,
                    sourceIdentityVerified,
                    !sourceIdentityVerified,
                    List.of(),
                    0,
                    0,
                    "SHARED_PACKAGE_MISSING_RENDITION_REFS",
                    "Shared package has no rendition ownership references; explicit delivery rebuild is required."
            );
        }

        List<RenditionAvailabilityDetail> details = new ArrayList<>(refs.size());
        int totalListReqs = 0;
        int totalGetReqs = 0;
        int verifiedCount = 0;
        int missingCount = 0;
        boolean storageUnavailable = false;
        boolean storageAuthFailed = false;
        boolean dbUnavailableFound = false;

        for (MediaHlsPackageRenditionRef ref : refs) {
            Optional<MediaHlsVideoRendition> hydratedOpt = renditionPort.findById(ref.renditionId());
            if (hydratedOpt.isEmpty()) {
                missingCount++;
                details.add(new RenditionAvailabilityDetail(
                        ref.renditionId(), ref.qualityTier(), HlsVideoRenditionStatus.MISSING_UNVERIFIED,
                        PhysicalAvailabilityState.MISSING_IN_REMOTE_STORAGE, List.of(),
                        "Rendition metadata record no longer exists."
                ));
                continue;
            }
            MediaHlsVideoRendition hydrated = hydratedOpt.get();
            if (hydrated.getStatus() != HlsVideoRenditionStatus.VERIFIED_AVAILABLE) {
                dbUnavailableFound = true;
                missingCount++;
                details.add(new RenditionAvailabilityDetail(
                        hydrated.getId(), hydrated.getQualityTier(), hydrated.getStatus(),
                        PhysicalAvailabilityState.MISSING_IN_REMOTE_STORAGE, List.of(),
                        "Rendition DB status is " + hydrated.getStatus() + " (not reusable)."
                ));
                continue;
            }
            if (!verifyRemoteObjects) {
                details.add(new RenditionAvailabilityDetail(
                        hydrated.getId(), hydrated.getQualityTier(), hydrated.getStatus(),
                        PhysicalAvailabilityState.NOT_CHECKED, List.of(),
                        "Database status is VERIFIED_AVAILABLE; live remote inspection was not requested."
                ));
                continue;
            }
            ReceiptProductionResult res = remoteVerificationService.produceReceipt(hydrated, false, () -> false);
            totalListReqs += res.listRequestCount();
            totalGetReqs += res.getRequestCount();
            if (res.isVerified()) {
                verifiedCount++;
                details.add(new RenditionAvailabilityDetail(
                        hydrated.getId(), hydrated.getQualityTier(), hydrated.getStatus(),
                        PhysicalAvailabilityState.VERIFIED_PRESENT, List.of(),
                        res.detail()
                ));
            } else if (res.status() == ReceiptProductionStatus.STORAGE_UNAVAILABLE
                    || res.status() == ReceiptProductionStatus.INSPECTION_FAILED) {
                storageUnavailable = true;
                if (isAuthorizationFailureDetail(res.detail())) {
                    storageAuthFailed = true;
                }
                details.add(new RenditionAvailabilityDetail(
                        hydrated.getId(), hydrated.getQualityTier(), hydrated.getStatus(),
                        PhysicalAvailabilityState.STORAGE_UNAVAILABLE, res.missingRelativePaths(),
                        res.detail()
                ));
            } else {
                missingCount++;
                details.add(new RenditionAvailabilityDetail(
                        hydrated.getId(), hydrated.getQualityTier(), hydrated.getStatus(),
                        PhysicalAvailabilityState.MISSING_IN_REMOTE_STORAGE, res.missingRelativePaths(),
                        res.detail()
                ));
            }
        }

        if (!verifyRemoteObjects) {
            boolean eligibleWithoutRemote = sourceIdentityVerified && !dbUnavailableFound;
            return new DeliveryRecoveryAssessment(
                    videoAssetId,
                    currentVersion.getId(),
                    currentVersion.getVersionNumber(),
                    sourceIdentityVerified,
                    currentVersion.getContentHash(),
                    HistoricalMetadataState.READY_SHARED_IMMUTABLE,
                    activePkg.id(),
                    PhysicalAvailabilityState.NOT_CHECKED,
                    !sourceIdentityVerified
                            ? RecoveryDecision.SOURCE_REPLACEMENT_REQUIRED
                            : (dbUnavailableFound
                                    ? RecoveryDecision.EXPLICIT_DELIVERY_REBUILD_REQUIRED
                                    : RecoveryDecision.REMOTE_CHECK_UNAVAILABLE),
                    false,
                    sourceIdentityVerified,
                    !sourceIdentityVerified,
                    List.copyOf(details),
                    0,
                    0,
                    eligibleWithoutRemote ? "REMOTE_VERIFICATION_REQUIRED_FOR_REUSE" : "RENDITION_STATUS_NOT_REUSABLE",
                    eligibleWithoutRemote
                            ? "Database metadata shows immutable renditions; bounded remote verification is required before confirming zero-copy reuse."
                            : "One or more renditions are marked unavailable/missing in metadata; explicit delivery rebuild is required."
            );
        }

        PhysicalAvailabilityState aggregatePhys;
        if (storageUnavailable) {
            aggregatePhys = PhysicalAvailabilityState.STORAGE_UNAVAILABLE;
        } else if (missingCount == 0 && verifiedCount == refs.size()) {
            aggregatePhys = PhysicalAvailabilityState.VERIFIED_PRESENT;
        } else if (verifiedCount > 0) {
            aggregatePhys = PhysicalAvailabilityState.PARTIALLY_MISSING;
        } else {
            aggregatePhys = PhysicalAvailabilityState.MISSING_IN_REMOTE_STORAGE;
        }

        if (!sourceIdentityVerified) {
            return new DeliveryRecoveryAssessment(
                    videoAssetId, currentVersion.getId(), currentVersion.getVersionNumber(),
                    false, currentVersion.getContentHash(), HistoricalMetadataState.READY_SHARED_IMMUTABLE,
                    activePkg.id(), aggregatePhys, RecoveryDecision.SOURCE_REPLACEMENT_REQUIRED,
                    false, false, true, List.copyOf(details), totalListReqs, totalGetReqs,
                    "SOURCE_IDENTITY_UNVERIFIED",
                    "Master source identity cannot be verified; explicit source replacement is required."
            );
        }

        if (aggregatePhys == PhysicalAvailabilityState.VERIFIED_PRESENT) {
            return new DeliveryRecoveryAssessment(
                    videoAssetId, currentVersion.getId(), currentVersion.getVersionNumber(),
                    true, currentVersion.getContentHash(), HistoricalMetadataState.READY_SHARED_IMMUTABLE,
                    activePkg.id(), aggregatePhys, RecoveryDecision.SAFE_TO_REUSE_FOR_INCREMENTAL,
                    true, true, false, List.copyOf(details), totalListReqs, totalGetReqs,
                    "VERIFIED_PHYSICAL_AVAILABILITY",
                    "All active immutable renditions passed bounded remote verification and are eligible for zero-copy incremental reuse."
            );
        }

        if (aggregatePhys == PhysicalAvailabilityState.STORAGE_UNAVAILABLE) {
            return new DeliveryRecoveryAssessment(
                    videoAssetId, currentVersion.getId(), currentVersion.getVersionNumber(),
                    true, currentVersion.getContentHash(), HistoricalMetadataState.READY_SHARED_IMMUTABLE,
                    activePkg.id(), aggregatePhys, RecoveryDecision.REMOTE_CHECK_UNAVAILABLE,
                    false, true, false, List.copyOf(details), totalListReqs, totalGetReqs,
                    storageAuthFailed ? "REMOTE_STORAGE_AUTHORIZATION_FAILED" : "REMOTE_VERIFICATION_UNAVAILABLE",
                    storageAuthFailed
                            ? "R2 storage authorization or bucket permission failed (401/403). Check R2 credentials; existing objects were NOT assumed missing."
                            : "Remote storage verification could not complete due to temporary connectivity/timeout failure; existing objects were NOT assumed missing."
            );
        }

        return new DeliveryRecoveryAssessment(
                videoAssetId, currentVersion.getId(), currentVersion.getVersionNumber(),
                true, currentVersion.getContentHash(), HistoricalMetadataState.READY_SHARED_IMMUTABLE,
                activePkg.id(), aggregatePhys, RecoveryDecision.EXPLICIT_DELIVERY_REBUILD_REQUIRED,
                false, true, false, List.copyOf(details), totalListReqs, totalGetReqs,
                "IMMUTABLE_RENDITION_OBJECTS_MISSING",
                "One or more immutable rendition objects are missing in remote storage; existing source identity remains valid — explicit delivery recovery rebuild is required."
        );
    }

    private static boolean isAuthorizationFailureDetail(String detail) {
        if (detail == null || detail.isBlank()) {
            return false;
        }
        String upper = detail.toUpperCase(java.util.Locale.ROOT);
        return upper.contains("R2_AUTHORIZATION_FAILED")
                || upper.contains("ACCESSDENIED")
                || upper.contains("INVALIDACCESSKEYID")
                || upper.contains("SIGNATUREDOESNOTMATCH")
                || upper.contains("EXPIREDTOKEN")
                || upper.contains("NOSUCHBUCKET")
                || upper.contains("403")
                || upper.contains("401");
    }
}
