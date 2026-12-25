package com.universe.media.application.ports.storage;

import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.StorageKey;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/**
 * Storage-port contracts for attempt-isolated immutable video rendition upload and bounded
 * remote verification receipt production (MS08-VIDEO-OPTIMIZATION04B).
 */
public final class HlsRenditionStorageContracts {

    private HlsRenditionStorageContracts() {
    }

    public record RenditionObjectToUpload(
            String relativePath,
            StorageKey objectKey,
            long sizeBytes,
            ContentHash sha256,
            HlsArtifactType artifactType,
            com.universe.media.domain.MimeType contentType,
            Path localFilePath
    ) {
        public RenditionObjectToUpload {
            Objects.requireNonNull(relativePath, "relativePath cannot be null.");
            Objects.requireNonNull(objectKey, "objectKey cannot be null.");
            if (sizeBytes <= 0L) {
                throw new IllegalArgumentException("sizeBytes must be > 0 for " + relativePath);
            }
            Objects.requireNonNull(sha256, "sha256 cannot be null.");
            Objects.requireNonNull(artifactType, "artifactType cannot be null.");
            Objects.requireNonNull(contentType, "contentType cannot be null.");
            Objects.requireNonNull(localFilePath, "localFilePath cannot be null.");
        }
    }

    public record HlsRenditionUploadCommand(
            HlsStorageDestination destination,
            String bucketName,
            UUID assetId,
            int sourceVersionNumber,
            UUID renditionUuid,
            StorageKey renditionPrefix,
            StorageKey playlistKey,
            StorageKey initSegmentKey,
            String attemptFenceToken,
            HlsRenditionObjectInventory expectedInventory,
            List<RenditionObjectToUpload> objects,
            BooleanSupplier abortCheck,
            BiConsumer<String, Long> onObjectUploaded
    ) {
        public static final BiConsumer<String, Long> NO_OP_UPLOAD_OBSERVER = (relPath, sizeBytes) -> {};

        public HlsRenditionUploadCommand(
                HlsStorageDestination destination,
                String bucketName,
                UUID assetId,
                int sourceVersionNumber,
                UUID renditionUuid,
                StorageKey renditionPrefix,
                StorageKey playlistKey,
                StorageKey initSegmentKey,
                String attemptFenceToken,
                HlsRenditionObjectInventory expectedInventory,
                List<RenditionObjectToUpload> objects,
                BooleanSupplier abortCheck
        ) {
            this(
                    destination, bucketName, assetId, sourceVersionNumber, renditionUuid,
                    renditionPrefix, playlistKey, initSegmentKey, attemptFenceToken,
                    expectedInventory, objects, abortCheck, NO_OP_UPLOAD_OBSERVER
            );
        }

        public HlsRenditionUploadCommand {
            Objects.requireNonNull(destination, "destination cannot be null.");
            bucketName = HlsPackageKeyValidator.validateBucketName(bucketName);
            Objects.requireNonNull(assetId, "assetId cannot be null.");
            if (sourceVersionNumber < 1) {
                throw new IllegalArgumentException("sourceVersionNumber must be >= 1.");
            }
            Objects.requireNonNull(renditionUuid, "renditionUuid cannot be null.");
            Objects.requireNonNull(renditionPrefix, "renditionPrefix cannot be null.");
            Objects.requireNonNull(playlistKey, "playlistKey cannot be null.");
            Objects.requireNonNull(initSegmentKey, "initSegmentKey cannot be null.");
            HlsPackageKeyValidator.validateRenditionOwnership(
                    assetId,
                    sourceVersionNumber,
                    renditionUuid,
                    HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                    bucketName,
                    renditionPrefix,
                    playlistKey,
                    initSegmentKey
            );
            if (attemptFenceToken == null || attemptFenceToken.isBlank()) {
                throw new IllegalArgumentException("attemptFenceToken cannot be blank.");
            }
            attemptFenceToken = attemptFenceToken.trim();
            Objects.requireNonNull(expectedInventory, "expectedInventory cannot be null.");
            if (objects == null || objects.size() != expectedInventory.objectCount()) {
                throw new IllegalArgumentException("objects count must match expectedInventory.objectCount().");
            }
            objects = List.copyOf(objects);
            abortCheck = abortCheck != null ? abortCheck : () -> false;
            onObjectUploaded = onObjectUploaded != null ? onObjectUploaded : NO_OP_UPLOAD_OBSERVER;
        }
    }

    public record HlsRenditionUploadResult(
            StorageKey renditionPrefix,
            ContentHash verifiedPlaylistSha256,
            ContentHash verifiedInitSegmentSha256,
            ContentHash verifiedInventoryDigestSha256,
            int verifiedObjectCount,
            long verifiedTotalBytes,
            int putRequestCount,
            int listRequestCount,
            int getRequestCount,
            Instant verifiedAt
    ) {
    }

    public record HlsRemoteRenditionInspectionCommand(
            HlsStorageDestination destination,
            String bucketName,
            StorageKey renditionPrefix,
            StorageKey playlistKey,
            StorageKey initSegmentKey,
            HlsRenditionObjectInventory expectedInventory,
            boolean verifyAllSegmentsViaGet,
            int maxListPages,
            int maxKeys,
            Duration timeout,
            BooleanSupplier abortCheck
    ) {
        public HlsRemoteRenditionInspectionCommand {
            Objects.requireNonNull(destination, "destination cannot be null.");
            bucketName = HlsPackageKeyValidator.validateBucketName(bucketName);
            Objects.requireNonNull(renditionPrefix, "renditionPrefix cannot be null.");
            HlsPackageKeyValidator.parseAndValidateRenditionPrefix(renditionPrefix);
            Objects.requireNonNull(playlistKey, "playlistKey cannot be null.");
            Objects.requireNonNull(initSegmentKey, "initSegmentKey cannot be null.");
            Objects.requireNonNull(expectedInventory, "expectedInventory cannot be null.");
            if (maxListPages < 1 || maxListPages > 200) {
                throw new IllegalArgumentException("maxListPages must be in 1..200.");
            }
            if (maxKeys < 3 || maxKeys > 50_000) {
                throw new IllegalArgumentException("maxKeys must be in 3..50000.");
            }
            if (timeout == null || timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("timeout must be strictly positive.");
            }
            abortCheck = abortCheck != null ? abortCheck : () -> false;
        }
    }

    public enum RemoteInspectionStatus {
        COMPLETE_MATCH,
        MISSING_OBJECTS,
        UNEXPECTED_EXTRA_OBJECTS,
        SIZE_MISMATCH,
        PLAYLIST_DIGEST_MISMATCH,
        INIT_DIGEST_MISMATCH,
        SEGMENT_DIGEST_MISMATCH,
        UNREACHABLE_OR_TIMEOUT
    }

    public record HlsRemoteRenditionInspection(
            RemoteInspectionStatus status,
            StorageKey renditionPrefix,
            int observedObjectCount,
            long observedTotalBytes,
            boolean playlistVerifiedPresent,
            boolean allSegmentsVerifiedPresent,
            boolean immutableContentIntegrityVerified,
            ContentHash observedPlaylistSha256,
            ContentHash observedInitSegmentSha256,
            List<String> missingRelativePaths,
            List<String> unexpectedKeys,
            List<String> sizeMismatchedRelativePaths,
            int listRequestCount,
            int getRequestCount,
            Instant verifiedAt,
            String diagnosticDetail
    ) {
        public HlsRemoteRenditionInspection {
            Objects.requireNonNull(status, "status cannot be null.");
            Objects.requireNonNull(renditionPrefix, "renditionPrefix cannot be null.");
            missingRelativePaths = missingRelativePaths != null ? List.copyOf(missingRelativePaths) : List.of();
            unexpectedKeys = unexpectedKeys != null ? List.copyOf(unexpectedKeys) : List.of();
            sizeMismatchedRelativePaths = sizeMismatchedRelativePaths != null ? List.copyOf(sizeMismatchedRelativePaths) : List.of();
            Objects.requireNonNull(verifiedAt, "verifiedAt cannot be null.");
        }
    }

    public record RemoteObjectDigestResult(
            boolean present,
            long observedSizeBytes,
            ContentHash observedSha256,
            int getRequestCount,
            String diagnosticDetail
    ) {
    }
}
