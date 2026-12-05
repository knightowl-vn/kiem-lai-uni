package com.universe.media.application.ports.storage;

import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MimeType;
import com.universe.media.domain.StorageKey;

import java.util.Objects;

/**
 * Mode-aware immutable descriptor for a single verified HLS artifact inside a
 * {@link HlsPackageMode#COMBINED_LEGACY}, {@link HlsPackageMode#VIDEO_ONLY}, or
 * {@link HlsPackageMode#AUDIO_ONLY} package attempt.
 */
public record HlsTypedArtifactDescriptor(
        HlsPackageMode packageMode,
        String relativePath,
        StorageKey objectKey,
        long sizeBytes,
        ContentHash sha256,
        HlsArtifactType artifactType,
        MimeType contentType,
        HlsUploadStage uploadStage
) {

    public HlsTypedArtifactDescriptor {
        Objects.requireNonNull(packageMode, "packageMode cannot be null.");
        HlsPackageKeyValidator.ValidatedArtifactClassification expected =
                HlsPackageKeyValidator.validateAndClassifyRelativePath(packageMode, relativePath);
        Objects.requireNonNull(objectKey, "objectKey cannot be null.");
        HlsPackageKeyValidator.validateStandaloneObjectKey(packageMode, objectKey, expected.relativePath());
        if (sizeBytes <= 0) {
            throw new IllegalArgumentException(
                    "HLS artifact sizeBytes must be > 0 for " + relativePath + ", got: " + sizeBytes
            );
        }
        Objects.requireNonNull(sha256, "sha256 cannot be null.");
        if (expected.artifactType() != artifactType) {
            throw new IllegalArgumentException(
                    "Mismatched artifactType for " + relativePath + ": expected " + expected.artifactType()
                            + ", got " + artifactType
            );
        }
        if (!expected.contentType().equals(contentType)) {
            throw new IllegalArgumentException(
                    "Mismatched contentType for " + relativePath + ": expected " + expected.contentType()
                            + ", got " + contentType
            );
        }
        if (expected.uploadStage() != uploadStage) {
            throw new IllegalArgumentException(
                    "Mismatched uploadStage for " + relativePath + ": expected " + expected.uploadStage()
                            + ", got " + uploadStage
            );
        }
    }
}
