package com.universe.screen.application.ports;

import com.universe.screen.domain.ScreenTrackAccessMode;

import java.io.InputStream;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Screen-owned contract port for validating and resolving authoritative active Media asset
 * versions for video, audio, and WebVTT subtitle tracks without exposing Media internal classes.
 */
public interface ScreenTrackMediaContractPort {

    ScreenTrackAssetSnapshot lockAndValidateAudioAsset(UUID audioMediaAssetId);

    ScreenTrackAssetSnapshot lockAndValidateWebVttSubtitleAsset(UUID subtitleMediaAssetId);

    default void lockSubtitleAssetForVisibilityUpdate(UUID subtitleMediaAssetId) {
        // default no-op for legacy stubs
    }

    default void changeSubtitleAssetVisibility(UUID subtitleMediaAssetId, boolean publicVisible) {
        // default no-op for legacy stubs
    }

    default UUID uploadAudioAsset(
            InputStream content,
            long sizeBytes,
            String mimeType,
            String originalFilename,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    ) {
        throw new UnsupportedOperationException("Audio asset upload is not configured.");
    }

    default UUID uploadWebVttSubtitleAsset(
            InputStream content,
            long sizeBytes,
            String originalFilename,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    ) {
        throw new UnsupportedOperationException("WebVTT subtitle asset upload is not configured.");
    }

    /**
     * Uploads a WebVTT subtitle binary and explicitly reports whether the Media upload contract
     * authoritatively confirmed that the returned asset ID was newly allocated by this call.
     *
     * <p>Conservative default: legacy {@link #uploadWebVttSubtitleAsset} does not carry allocation
     * ownership evidence, so unknown ownership reports {@code newlyAllocated = false} and must never
     * authorize rollback compensation.
     */
    default UploadedSubtitleAsset uploadWebVttSubtitleAssetWithOwnership(
            InputStream content,
            long sizeBytes,
            String originalFilename,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    ) {
        UUID assetId = uploadWebVttSubtitleAsset(content, sizeBytes, originalFilename, accessMode, entryId);
        return UploadedSubtitleAsset.reusedOrUnknown(assetId);
    }

    /**
     * Best-effort compensation invoked strictly after a definitive Screen transaction rollback when a
     * Media upload contract explicitly confirmed the asset was newly allocated by this call and it was
     * never attached. Implementations must verify the asset is inspectable as an unreferenced,
     * single-version PRIVATE DOCUMENT asset via Media-owned lifecycle contracts (never deleting
     * referenced, reused, unknown-ownership, or committed assets, and never throwing to mask the primary failure).
     */
    default boolean tryCompensateUnreferencedSubtitleAsset(UUID subtitleMediaAssetId) {
        return false;
    }

    record UploadedSubtitleAsset(
            UUID assetId,
            boolean newlyAllocated
    ) {
        public static UploadedSubtitleAsset newlyAllocated(UUID assetId) {
            return new UploadedSubtitleAsset(assetId, true);
        }

        public static UploadedSubtitleAsset reusedOrUnknown(UUID assetId) {
            return new UploadedSubtitleAsset(assetId, false);
        }
    }

    /**
     * Returns {@code true} strictly when the given VIDEO asset is an active historical direct-MP4
     * cloud asset (not a Local-First source placeholder) that can be streamed via Admin MP4 preview.
     */
    default boolean isHistoricalDirectMp4Video(UUID videoMediaAssetId) {
        return false;
    }

    default Optional<ActiveAssetVersionInfo> findActiveAssetVersion(UUID mediaAssetId, String expectedMediaType) {
        return Optional.empty();
    }

    default boolean supportsBatchActiveAssetVersionLookup() {
        return false;
    }

    /**
     * Batch-resolves active asset versions for multiple media asset IDs matching {@code expectedMediaType}
     * in a single Media query (eliminates N+1 lookups for multi-subtitle / multi-audio watch pages).
     */
    default Map<UUID, ActiveAssetVersionInfo> findActiveAssetVersions(
            Collection<UUID> mediaAssetIds,
            String expectedMediaType
    ) {
        if (mediaAssetIds == null || mediaAssetIds.isEmpty() || expectedMediaType == null) {
            return Map.of();
        }
        Map<UUID, ActiveAssetVersionInfo> result = new LinkedHashMap<>();
        for (UUID id : mediaAssetIds) {
            if (id != null && !result.containsKey(id)) {
                findActiveAssetVersion(id, expectedMediaType).ifPresent(info -> result.put(id, info));
            }
        }
        return result;
    }

    /**
     * Phase A (metadata-only): Validates that the referenced Media asset is an ACTIVE WebVTT
     * DOCUMENT within {@code maxBytes} and captures an immutable version reference without
     * opening or reading external storage streams.
     */
    default Optional<WebVttVersionReference> resolveWebVttSubtitleVersion(UUID subtitleMediaAssetId, long maxBytes) {
        return Optional.empty();
    }

    /**
     * Phase B (remote binary read strictly outside any DB transaction): Reads bounded bytes
     * for the previously validated immutable WebVTT version reference without mutating
     * visibility or exposing storage URLs.
     */
    default Optional<WebVttContentPayload> readWebVttSubtitleContent(WebVttVersionReference versionReference, long maxBytes) {
        return Optional.empty();
    }

    /**
     * Convenience helper combining metadata resolution and bounded WebVTT binary reading.
     * Prefer {@link #resolveWebVttSubtitleVersion} (in a bounded read-only transaction) followed
     * by {@link #readWebVttSubtitleContent} (outside any database transaction).
     */
    default Optional<WebVttContentPayload> loadWebVttSubtitleContent(UUID subtitleMediaAssetId, long maxBytes) {
        return resolveWebVttSubtitleVersion(subtitleMediaAssetId, maxBytes)
                .flatMap(ref -> readWebVttSubtitleContent(ref, maxBytes));
    }

    record ScreenTrackAssetSnapshot(
            UUID assetId,
            int currentVersionNumber,
            String mimeType,
            String publicUrl,
            String status
    ) {
    }

    record ActiveAssetVersionInfo(
            UUID assetId,
            int currentVersionNumber,
            boolean publicVisible
    ) {
    }

    record WebVttVersionReference(
            UUID assetId,
            int versionNumber,
            String contentHash,
            long sizeBytes
    ) {
    }

    record WebVttContentPayload(
            UUID assetId,
            int versionNumber,
            String contentHash,
            byte[] content
    ) {
    }
}
