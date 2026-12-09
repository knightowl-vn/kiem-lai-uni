package com.universe.media.application.ports.storage;

import com.universe.media.domain.StorageKey;
import com.universe.media.domain.StorageProviderId;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Mode-aware immutable HLS package identity supporting legacy combined packages alongside
 * independent shared {@link HlsPackageMode#VIDEO_ONLY} and {@link HlsPackageMode#AUDIO_ONLY}
 * track packages with logical {@link HlsStorageDestination} separation.
 */
public record HlsTypedPackageIdentity(
        UUID assetId,
        int versionNumber,
        UUID packageUuid,
        HlsPackageMode packageMode,
        HlsStorageDestination destination,
        StorageProviderId providerId,
        StorageKey basePrefix,
        StorageKey entryManifestKey
) {

    public HlsTypedPackageIdentity {
        Objects.requireNonNull(assetId, "assetId cannot be null.");
        if (versionNumber < 1) {
            throw new IllegalArgumentException("versionNumber must be >= 1, got: " + versionNumber);
        }
        Objects.requireNonNull(packageUuid, "packageUuid cannot be null.");
        Objects.requireNonNull(packageMode, "packageMode cannot be null.");
        Objects.requireNonNull(destination, "destination cannot be null.");
        HlsPackageKeyValidator.validateRequiredProvider(providerId);
        HlsPackageKeyValidator.ParsedTypedPrefix parsed = HlsPackageKeyValidator.validatePrefixMatchesIdentity(
                packageMode, assetId, versionNumber, packageUuid, basePrefix
        );
        Objects.requireNonNull(entryManifestKey, "entryManifestKey cannot be null.");
        if (!parsed.entryManifestKey().equals(entryManifestKey)) {
            throw new IllegalArgumentException(
                    "entryManifestKey mismatch: expected='" + parsed.entryManifestKey().value()
                            + "', got='" + entryManifestKey.value() + "'."
            );
        }
    }

    public static HlsTypedPackageIdentity ofVideoOnly(
            UUID videoAssetId,
            int sourceVersionNumber,
            UUID videoPackageUuid,
            StorageProviderId providerId,
            HlsStorageDestination destination
    ) {
        return ofVideoOnly(
                videoAssetId, sourceVersionNumber, videoPackageUuid, providerId, destination, HlsStorageKeyFormat.V1
        );
    }

    public static HlsTypedPackageIdentity ofVideoOnly(
            UUID videoAssetId,
            int sourceVersionNumber,
            UUID videoPackageUuid,
            StorageProviderId providerId,
            HlsStorageDestination destination,
            HlsStorageKeyFormat keyFormat
    ) {
        return ofCanonical(
                HlsPackageMode.VIDEO_ONLY,
                videoAssetId,
                sourceVersionNumber,
                videoPackageUuid,
                providerId,
                destination,
                keyFormat
        );
    }

    public static HlsTypedPackageIdentity ofAudioOnly(
            UUID audioAssetId,
            int audioVersionNumber,
            UUID audioPackageUuid,
            StorageProviderId providerId,
            HlsStorageDestination destination
    ) {
        return ofAudioOnly(
                audioAssetId, audioVersionNumber, audioPackageUuid, providerId, destination, HlsStorageKeyFormat.V1
        );
    }

    public static HlsTypedPackageIdentity ofAudioOnly(
            UUID audioAssetId,
            int audioVersionNumber,
            UUID audioPackageUuid,
            StorageProviderId providerId,
            HlsStorageDestination destination,
            HlsStorageKeyFormat keyFormat
    ) {
        return ofCanonical(
                HlsPackageMode.AUDIO_ONLY,
                audioAssetId,
                audioVersionNumber,
                audioPackageUuid,
                providerId,
                destination,
                keyFormat
        );
    }

    public static HlsTypedPackageIdentity ofCombinedLegacy(
            UUID assetId,
            int sourceVersionNumber,
            UUID packageUuid,
            StorageProviderId providerId,
            HlsStorageDestination destination
    ) {
        return ofCanonical(
                HlsPackageMode.COMBINED_LEGACY,
                assetId,
                sourceVersionNumber,
                packageUuid,
                providerId,
                destination
        );
    }

    public static HlsTypedPackageIdentity ofCanonical(
            HlsPackageMode mode,
            UUID assetId,
            int versionNumber,
            UUID packageUuid,
            StorageProviderId providerId,
            HlsStorageDestination destination
    ) {
        return ofCanonical(mode, assetId, versionNumber, packageUuid, providerId, destination, HlsStorageKeyFormat.V1);
    }

    public static HlsTypedPackageIdentity ofCanonical(
            HlsPackageMode mode,
            UUID assetId,
            int versionNumber,
            UUID packageUuid,
            StorageProviderId providerId,
            HlsStorageDestination destination,
            HlsStorageKeyFormat keyFormat
    ) {
        StorageKey basePrefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                mode, assetId, versionNumber, packageUuid, keyFormat
        );
        String entryRel = mode == HlsPackageMode.AUDIO_ONLY ? "playlist.m3u8" : "master.m3u8";
        StorageKey entryKey = HlsPackageKeyValidator.buildAndValidateObjectKey(mode, basePrefix, entryRel);
        return new HlsTypedPackageIdentity(
                assetId,
                versionNumber,
                packageUuid,
                mode,
                destination,
                providerId,
                basePrefix,
                entryKey
        );
    }

    public Optional<StorageKey> masterManifestKey() {
        return packageMode == HlsPackageMode.AUDIO_ONLY ? Optional.empty() : Optional.of(entryManifestKey);
    }
}
