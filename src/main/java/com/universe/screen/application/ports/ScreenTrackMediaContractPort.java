package com.universe.screen.application.ports;

import java.util.Optional;
import java.util.UUID;

/**
 * Screen-owned contract port for validating and resolving authoritative active Media asset
 * versions for video, audio, and WebVTT subtitle tracks without exposing Media internal classes.
 */
public interface ScreenTrackMediaContractPort {

    ScreenTrackAssetSnapshot lockAndValidateAudioAsset(UUID audioMediaAssetId);

    ScreenTrackAssetSnapshot lockAndValidateWebVttSubtitleAsset(UUID subtitleMediaAssetId);

    default Optional<ActiveAssetVersionInfo> findActiveAssetVersion(UUID mediaAssetId, String expectedMediaType) {
        return Optional.empty();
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
}
