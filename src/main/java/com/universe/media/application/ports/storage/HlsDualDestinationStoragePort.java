package com.universe.media.application.ports.storage;

import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;

import java.nio.file.Path;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Port isolating dual-destination R2 HLS storage ({@link HlsStorageDestination#PUBLIC_HLS}
 * vs {@link HlsStorageDestination#PRIVATE_HLS}) without exposing cloud SDK types to application code.
 */
public interface HlsDualDestinationStoragePort {

    String configuredBucketFor(HlsStorageDestination destination);

    /**
     * Returns configured public custom-domain CDN base URI (no trailing slash) when public delivery
     * is explicitly configured and active; empty otherwise. Never returns an {@code r2.dev} URL
     * and never returns a URL for {@link HlsStorageDestination#PRIVATE_HLS}.
     */
    Optional<String> resolvePublicCdnBaseUrl();

    HlsTypedPackageVerification uploadAndVerifyTypedPackage(HlsTypedPackageUploadCommand command);

    HlsTypedPackageVerification verifyRemoteTypedPackage(HlsTypedRemoteVerificationCommand command);

    /**
     * Uploads an immutable public text artifact (such as a versioned public master manifest or
     * standalone WebVTT subtitle) into {@link HlsStorageDestination#PUBLIC_HLS} using create-only semantics.
     */
    void putImmutablePublicTextArtifact(StorageKey objectKey, byte[] contentBytes, MimeType contentType, String cacheControl);

    /**
     * Uploads one individually verified immutable HLS artifact from a local file into the exact
     * destination bucket using create-only {@code If-None-Match: *} semantics, destination cache
     * policy, bounded retry, and 412 content reconciliation (CP06-D bounded concurrent spool upload).
     */
    default void putImmutableTypedArtifact(
            HlsStorageDestination destination,
            String bucketName,
            HlsTypedArtifactDescriptor descriptor,
            Path localFilePath,
            BooleanSupplier abortCheck
    ) {
        throw new UnsupportedOperationException("putImmutableTypedArtifact must be implemented for streaming spool upload.");
    }

    /**
     * Non-destructively copies a manifest-validated typed package across R2 buckets using bounded
     * streaming, verifies source & destination object sets, lengths, MIME types, and SHA-256 digests
     * via independent remote verification before returning. Never executes DELETE.
     */
    default HlsTypedPackageVerification copyTypedPackageNonDestructively(
            HlsTypedPackageManifest expectedSourceManifest,
            HlsStorageDestination targetDestination,
            StorageKey targetPrefix
    ) {
        throw new UnsupportedOperationException("copyTypedPackageNonDestructively must be implemented.");
    }

    /**
     * Lease-monitored variant invoking {@code leaseKeepAlive} cleanly between remote I/O chunks
     * so an expired or superseded worker stops copying fail-closed before completing or committing.
     */
    default HlsTypedPackageVerification copyTypedPackageNonDestructively(
            HlsTypedPackageManifest expectedSourceManifest,
            HlsStorageDestination targetDestination,
            StorageKey targetPrefix,
            BooleanSupplier leaseKeepAlive
    ) {
        if (leaseKeepAlive != null && !leaseKeepAlive.getAsBoolean()) {
            throw new IllegalStateException("Transition copy lease lost or expired before remote copy.");
        }
        return copyTypedPackageNonDestructively(expectedSourceManifest, targetDestination, targetPrefix);
    }

    /**
     * Deprecated convenience method kept for backwards compatibility; callers must use
     * {@link #copyTypedPackageNonDestructively(HlsTypedPackageManifest, HlsStorageDestination, StorageKey)}.
     */
    default void copyPackageNonDestructively(
            HlsStorageDestination sourceDestination,
            StorageKey sourcePrefix,
            HlsStorageDestination targetDestination,
            StorageKey targetPrefix
    ) {
        throw new UnsupportedOperationException(
                "Manifestless prefix copy is disabled for integrity safety; use copyTypedPackageNonDestructively."
        );
    }
}
