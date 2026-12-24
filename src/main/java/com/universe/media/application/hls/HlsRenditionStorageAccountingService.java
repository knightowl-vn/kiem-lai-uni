package com.universe.media.application.hls;

import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort.AssetRenditionStorageSnapshot;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;
import java.util.UUID;

/**
 * Bounded database-recorded storage accounting service for HLS video renditions and packages.
 *
 * <p><strong>Accuracy &amp; Empty-Bucket Honesty Contract:</strong>
 * <ul>
 *     <li>All byte figures reflect <em>database-recorded metadata</em>, NOT independently verified
 *     live Cloudflare R2 billing usage (an empty or expired R2 bucket means historical metadata may
 *     overstate live object bytes until reconciliation completes).</li>
 *     <li>Strictly separates {@code verifiedUniqueRenditionBytes}, {@code rollbackOnlyUniqueRenditionBytes}
 *     (subset of verified — NEVER double-counted), {@code stagingKnownRenditionBytes} +
 *     {@code stagingUnknownSizeRenditionCount} (distinguishing unknown staging size from zero),
 *     {@code missingUnverifiedRenditionBytes}, {@code pendingPurgeRenditionBytes}, and
 *     {@code purgedHistoricalRenditionBytes} (excluded from active recorded total).</li>
 *     <li>Strictly separates exclusive legacy video packages, shared-reference video package manifests
 *     (never re-counting shared rendition bytes), legacy combined packages ({@code media_video_hls_packages}),
 *     and {@code AUDIO_ONLY} packages.</li>
 *     <li>Bounded to at most 5 indexed aggregate queries per asset (zero N+1, zero {@code MEDIUMTEXT}
 *     reads, zero playback hot-path queries).</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
public class HlsRenditionStorageAccountingService {

    public static final String METADATA_BASIS = "DATABASE_RECORDED_METADATA_NOT_LIVE_R2_BILLING";

    private final MediaHlsVideoRenditionPort renditionPort;

    public HlsRenditionStorageAccountingService(MediaHlsVideoRenditionPort renditionPort) {
        this.renditionPort = Objects.requireNonNull(renditionPort, "renditionPort cannot be null.");
    }

    public record AssetHlsStorageReport(
            UUID assetId,
            String metadataBasis,
            boolean liveR2BillingVerified,
            long verifiedUniqueRenditionBytes,
            long logicalPackageReferencedBytes,
            long deduplicatedSavedBytes,
            long rollbackOnlyUniqueRenditionBytes,
            long stagingKnownRenditionBytes,
            long stagingUnknownSizeRenditionCount,
            long missingUnverifiedRenditionBytes,
            long missingUnverifiedRenditionCount,
            long pendingPurgeRenditionBytes,
            long purgedHistoricalRenditionBytes,
            long exclusiveLegacyVideoPackageBytes,
            long sharedRefVideoPackageManifestBytes,
            long legacyCombinedVideoPackageBytes,
            long audioOwnedPackageBytes,
            long totalUniqueRecordedNonPurgedBytes,
            boolean containsUnknownStagingBytes,
            long verifiedRenditionCount,
            long activePackageRefCount,
            long rollbackRefCount,
            long inProgressRefCount
    ) {
    }

    public AssetHlsStorageReport summarizeForAsset(UUID assetId) {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        AssetRenditionStorageSnapshot snap = renditionPort.summarizeStorageByAssetId(assetId);
        long deduplicatedSavings = Math.max(0L, snap.logicalPackageReferencedBytes() - snap.verifiedUniqueRenditionBytes());

        // NOTE: rollbackOnlyUniqueRenditionBytes is a SUBSET of verifiedUniqueRenditionBytes (never added twice!);
        // purgedHistoricalRenditionBytes is excluded from non-purged recorded totals;
        // missingUnverifiedRenditionBytes is tracked separately from verified active bytes.
        long totalUniqueNonPurgedRecorded = snap.verifiedUniqueRenditionBytes()
                + snap.stagingKnownRenditionBytes()
                + snap.pendingPurgeRenditionBytes()
                + snap.exclusiveLegacyVideoPackageBytes()
                + snap.sharedRefVideoPackageManifestBytes()
                + snap.legacyCombinedVideoPackageBytes()
                + snap.audioOwnedPackageBytes();

        return new AssetHlsStorageReport(
                assetId,
                METADATA_BASIS,
                false,
                snap.verifiedUniqueRenditionBytes(),
                snap.logicalPackageReferencedBytes(),
                deduplicatedSavings,
                snap.rollbackOnlyUniqueRenditionBytes(),
                snap.stagingKnownRenditionBytes(),
                snap.stagingUnknownSizeRenditionCount(),
                snap.missingUnverifiedRenditionBytes(),
                snap.missingUnverifiedRenditionCount(),
                snap.pendingPurgeRenditionBytes(),
                snap.purgedHistoricalRenditionBytes(),
                snap.exclusiveLegacyVideoPackageBytes(),
                snap.sharedRefVideoPackageManifestBytes(),
                snap.legacyCombinedVideoPackageBytes(),
                snap.audioOwnedPackageBytes(),
                totalUniqueNonPurgedRecorded,
                snap.stagingUnknownSizeRenditionCount() > 0L,
                snap.verifiedRenditionCount(),
                snap.activePackageRefCount(),
                snap.rollbackRefCount(),
                snap.inProgressRefCount()
        );
    }
}
