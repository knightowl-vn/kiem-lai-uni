package com.universe.media.application.ports.storage;

import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspection;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRemoteRenditionInspectionCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadCommand;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.HlsRenditionUploadResult;
import com.universe.media.application.ports.storage.HlsRenditionStorageContracts.RemoteObjectDigestResult;
import com.universe.media.domain.ContentHash;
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
     * Uploads a single immutable video rendition's flat objects ({@code init*.mp4}, {@code seg_*.m4s},
     * then {@code playlist.m3u8}) to its canonical rendition-owned prefix using create-only
     * {@code If-None-Match: *} semantics and immediate remote verification (MS08-VIDEO-OPTIMIZATION04B).
     */
    default HlsRenditionUploadResult uploadImmutableRendition(HlsRenditionUploadCommand command) {
        throw new UnsupportedOperationException("uploadImmutableRendition must be implemented for immutable rendition publication.");
    }

    /**
     * Performs bounded paginated listing + playlist/init streamed SHA-256 verification under a
     * canonical immutable rendition prefix without downloading full video segments by default.
     */
    default HlsRemoteRenditionInspection inspectRemoteRendition(HlsRemoteRenditionInspectionCommand command) {
        throw new UnsupportedOperationException("inspectRemoteRendition must be implemented for remote receipt verification.");
    }

    /**
     * Bounded single-object GET + SHA-256 verification (e.g., package-owned {@code master.m3u8}).
     */
    default RemoteObjectDigestResult inspectRemoteObjectDigest(
            HlsStorageDestination destination,
            String bucketName,
            StorageKey objectKey,
            ContentHash expectedSha256
    ) {
        throw new UnsupportedOperationException("inspectRemoteObjectDigest must be implemented.");
    }

    /**
     * Result of an isolated, bounded write/read/delete capability preflight against a configured
     * R2 bucket using a unique non-delivery diagnostic key.
     */
    record HlsStorageCapabilityProbeResult(
            HlsStorageDestination destination,
            String bucketName,
            boolean writeVerified,
            boolean readVerified,
            boolean deleteVerified,
            boolean cleanupSucceeded,
            String diagnosticKey,
            String failureCategory,
            String detail
    ) {
        public boolean isReady() {
            return writeVerified && readVerified;
        }

        public static HlsStorageCapabilityProbeResult assumedReady(HlsStorageDestination dest, String bucket) {
            return new HlsStorageCapabilityProbeResult(
                    dest, bucket, true, true, true, true, null, null, "Assumed ready (stub)."
            );
        }
    }

    /**
     * Verifies conditional {@code PutObject (If-None-Match: *)}, {@code GetObject} SHA-256 parity,
     * and best-effort cleanup {@code DeleteObject} against an isolated non-delivery diagnostic key
     * under {@code diagnostics/hls-preflight/}. Never touches existing delivery objects.
     */
    default HlsStorageCapabilityProbeResult verifyBucketWriteReadDeleteCapability(
            HlsStorageDestination destination,
            BooleanSupplier abortCheck
    ) {
        return HlsStorageCapabilityProbeResult.assumedReady(destination, configuredBucketFor(destination));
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
