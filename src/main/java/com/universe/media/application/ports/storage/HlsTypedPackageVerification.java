package com.universe.media.application.ports.storage;

import com.universe.media.domain.ContentHash;
import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Immutable remote verification receipt for typed HLS packages across
 * {@link HlsStorageDestination#PUBLIC_HLS} and {@link HlsStorageDestination#PRIVATE_HLS}.
 */
public final class HlsTypedPackageVerification {

    public record RemoteVerificationEvidence(
            HlsRemoteIntegrityProof integrityProof,
            boolean exactPrefixKeySetMatched,
            boolean zeroUnexpectedKeysUnderPrefix,
            boolean manifestAndInitDigestsVerified,
            int verifiedManifestAndInitCount,
            ContentHash observedEntryManifestSha256,
            long observedTotalBytes,
            int observedObjectCount,
            Instant verifiedAt
    ) {
        public RemoteVerificationEvidence {
            Objects.requireNonNull(integrityProof, "integrityProof cannot be null.");
            if (!exactPrefixKeySetMatched || !zeroUnexpectedKeysUnderPrefix || !manifestAndInitDigestsVerified) {
                throw new IllegalArgumentException("Remote verification evidence must pass exact key set, count, and digest checks.");
            }
            if (verifiedManifestAndInitCount < 1) {
                throw new IllegalArgumentException("verifiedManifestAndInitCount must be >= 1.");
            }
            Objects.requireNonNull(observedEntryManifestSha256, "observedEntryManifestSha256 cannot be null.");
            if (observedTotalBytes <= 0 || observedObjectCount < 3) {
                throw new IllegalArgumentException("Invalid verified byte/object counts.");
            }
            Objects.requireNonNull(verifiedAt, "verifiedAt cannot be null.");
        }
    }

    private final UUID assetId;
    private final int versionNumber;
    private final UUID packageUuid;
    private final HlsPackageMode packageMode;
    private final HlsStorageDestination destination;
    private final StorageProviderId storageProviderId;
    private final String storageBucketName;
    private final StorageKey basePrefix;
    private final StorageKey entryManifestKey;
    private final ContentHash entryManifestSha256;
    private final long verifiedTotalBytes;
    private final int verifiedObjectCount;
    private final String renditionsSummaryJson;
    private final HlsRemoteIntegrityProof integrityProof;
    private final Instant verifiedAt;

    private HlsTypedPackageVerification(
            HlsTypedPackageIdentity identity,
            String storageBucketName,
            HlsTypedPackageManifest manifest,
            RemoteVerificationEvidence evidence
    ) {
        this.assetId = identity.assetId();
        this.versionNumber = identity.versionNumber();
        this.packageUuid = identity.packageUuid();
        this.packageMode = identity.packageMode();
        this.destination = identity.destination();
        this.storageProviderId = identity.providerId();
        this.storageBucketName = HlsPackageKeyValidator.validateBucketName(storageBucketName);
        this.basePrefix = identity.basePrefix();
        this.entryManifestKey = identity.entryManifestKey();
        this.entryManifestSha256 = manifest.entryManifestSha256();
        this.verifiedTotalBytes = manifest.totalSizeBytes();
        this.verifiedObjectCount = manifest.objectCount();
        this.renditionsSummaryJson = manifest.renditionsSummaryJson();
        this.integrityProof = evidence.integrityProof();
        this.verifiedAt = evidence.verifiedAt();
    }

    public static HlsTypedPackageVerification fromRemoteVerification(
            String verifiedBucketName,
            HlsTypedPackageManifest expectedManifest,
            RemoteVerificationEvidence evidence
    ) {
        Objects.requireNonNull(expectedManifest, "expectedManifest cannot be null.");
        Objects.requireNonNull(evidence, "evidence cannot be null.");
        if (!expectedManifest.entryManifestSha256().equals(evidence.observedEntryManifestSha256())) {
            throw new IllegalArgumentException("Entry manifest SHA-256 mismatch.");
        }
        if (expectedManifest.totalSizeBytes() != evidence.observedTotalBytes()) {
            throw new IllegalArgumentException("Total verified bytes mismatch.");
        }
        if (expectedManifest.objectCount() != evidence.observedObjectCount()) {
            throw new IllegalArgumentException("Verified object count mismatch.");
        }
        return new HlsTypedPackageVerification(
                expectedManifest.identity(),
                verifiedBucketName,
                expectedManifest,
                evidence
        );
    }

    public UUID assetId() {
        return assetId;
    }

    public int versionNumber() {
        return versionNumber;
    }

    public UUID packageUuid() {
        return packageUuid;
    }

    public HlsPackageMode packageMode() {
        return packageMode;
    }

    public HlsStorageDestination destination() {
        return destination;
    }

    public StorageProviderId storageProviderId() {
        return storageProviderId;
    }

    public String storageBucketName() {
        return storageBucketName;
    }

    public StorageKey basePrefix() {
        return basePrefix;
    }

    public StorageKey entryManifestKey() {
        return entryManifestKey;
    }

    public ContentHash entryManifestSha256() {
        return entryManifestSha256;
    }

    public long verifiedTotalBytes() {
        return verifiedTotalBytes;
    }

    public int verifiedObjectCount() {
        return verifiedObjectCount;
    }

    public String renditionsSummaryJson() {
        return renditionsSummaryJson;
    }

    public HlsRemoteIntegrityProof integrityProof() {
        return integrityProof;
    }

    public Instant verifiedAt() {
        return verifiedAt;
    }
}
