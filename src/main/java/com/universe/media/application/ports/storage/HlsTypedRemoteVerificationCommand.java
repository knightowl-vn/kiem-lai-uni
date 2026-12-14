package com.universe.media.application.ports.storage;

import java.util.Objects;

/**
 * Destination-aware remote verification command for typed HLS packages.
 */
public record HlsTypedRemoteVerificationCommand(
        HlsStorageDestination destination,
        String bucketName,
        HlsTypedPackageManifest expectedManifest,
        boolean digestAllSegmentsViaGet
) {

    public HlsTypedRemoteVerificationCommand {
        Objects.requireNonNull(destination, "destination cannot be null.");
        bucketName = HlsPackageKeyValidator.validateBucketName(bucketName);
        Objects.requireNonNull(expectedManifest, "expectedManifest cannot be null.");
        if (expectedManifest.identity().destination() != destination) {
            throw new IllegalArgumentException(
                    "Verification destination " + destination + " mismatches manifest destination "
                            + expectedManifest.identity().destination()
            );
        }
    }
}
