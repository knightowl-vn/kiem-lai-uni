package com.universe.media.contracts.interfaces;

import com.universe.media.contracts.dto.HlsTrackTransitionRequestDTO;
import com.universe.media.contracts.dto.HlsTrackTransitionResultDTO;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BooleanSupplier;

/**
 * Public cross-module contract for non-destructive hybrid HLS track package visibility
 * transitions and ready-package metadata lookups.
 */
public interface MediaHlsHybridTrackContract {

    HlsTrackTransitionResultDTO transitionAudioTrackVisibility(HlsTrackTransitionRequestDTO request);

    default HlsTrackTransitionResultDTO transitionAudioTrackVisibility(
            HlsTrackTransitionRequestDTO request,
            BooleanSupplier leaseKeepAlive
    ) {
        if (leaseKeepAlive != null && !leaseKeepAlive.getAsBoolean()) {
            throw new IllegalStateException("Transition lease lost before delegating storage copy.");
        }
        return transitionAudioTrackVisibility(request);
    }

    boolean isVisibilityTransitionsEnabled();

    boolean hasVerifiedAtomicPublicPublicationBoundary(UUID audioAssetId, int sourceVersionNumber);

    boolean hasVerifiedPublicArtifactRetirement(UUID audioAssetId, int sourceVersionNumber);

    boolean hasAnyPublicPackageExposure(UUID audioAssetId);

    boolean finalizeSourcePackageSupersession(UUID sourcePackageId, Instant supersededAt);

    void ensurePrivateTrackRevocationInitialized(UUID trackId, UUID entryId, long revocationEpoch, Instant now);

    Optional<ReadyTrackPackageDTO> findLatestReadyTrackPackage(
            UUID assetId,
            int sourceVersionNumber,
            String packageMode,
            String storageDestination
    );

    record ReadyTrackPackageDTO(
            UUID packageId,
            UUID assetId,
            int sourceVersionNumber,
            UUID packageUuid,
            String packageMode,
            String storageDestination,
            String storageBucketName,
            String basePrefix,
            String entryManifestKey,
            String entryManifestSha256,
            String renditionsJson,
            long totalSizeBytes,
            int objectCount,
            String status
    ) {
        public ReadyTrackPackageDTO(
                UUID packageId,
                UUID assetId,
                int sourceVersionNumber,
                UUID packageUuid,
                String packageMode,
                String storageDestination,
                String storageBucketName,
                String basePrefix,
                String entryManifestKey,
                String entryManifestSha256,
                String renditionsJson,
                long totalSizeBytes,
                int objectCount
        ) {
            this(
                    packageId, assetId, sourceVersionNumber, packageUuid, packageMode, storageDestination,
                    storageBucketName, basePrefix, entryManifestKey, entryManifestSha256, renditionsJson,
                    totalSizeBytes, objectCount, "READY"
            );
        }
    }
}
