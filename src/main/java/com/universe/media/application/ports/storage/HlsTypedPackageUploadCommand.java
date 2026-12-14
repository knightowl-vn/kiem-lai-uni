package com.universe.media.application.ports.storage;

import java.util.Objects;

/**
 * Destination-aware upload command for {@link HlsPackageMode#VIDEO_ONLY},
 * {@link HlsPackageMode#AUDIO_ONLY}, or {@link HlsPackageMode#COMBINED_LEGACY} packages.
 */
public record HlsTypedPackageUploadCommand(
        HlsStorageDestination destination,
        String bucketName,
        HlsTypedPackageManifest expectedManifest,
        HlsArtifactStreamSource artifactSource,
        HlsPhysicalUploadLifecycleObserver physicalUploadObserver
) {

    public HlsTypedPackageUploadCommand {
        Objects.requireNonNull(destination, "destination cannot be null.");
        bucketName = HlsPackageKeyValidator.validateBucketName(bucketName);
        Objects.requireNonNull(expectedManifest, "expectedManifest cannot be null.");
        if (expectedManifest.identity().destination() != destination) {
            throw new IllegalArgumentException(
                    "Upload destination " + destination + " mismatches manifest destination "
                            + expectedManifest.identity().destination()
            );
        }
        Objects.requireNonNull(artifactSource, "artifactSource cannot be null.");
        physicalUploadObserver = physicalUploadObserver != null
                ? physicalUploadObserver
                : HlsPhysicalUploadLifecycleObserver.NO_OP;
    }

    public HlsTypedPackageUploadCommand(
            HlsStorageDestination destination,
            String bucketName,
            HlsTypedPackageManifest expectedManifest,
            HlsArtifactStreamSource artifactSource
    ) {
        this(destination, bucketName, expectedManifest, artifactSource, HlsPhysicalUploadLifecycleObserver.NO_OP);
    }
}
