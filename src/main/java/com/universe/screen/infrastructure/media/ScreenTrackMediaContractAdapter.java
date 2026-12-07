package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.dto.MediaVersionDTO;
import com.universe.media.contracts.dto.MediaVisibilityDTO;
import com.universe.media.contracts.dto.UploadMediaAssetRequestDTO;
import com.universe.media.contracts.dto.UploadMediaAssetResponseDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.screen.application.exceptions.InvalidScreenMediaAssetTypeException;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.ports.ScreenTrackMediaContractPort;
import com.universe.screen.domain.ScreenTrackAccessMode;
import org.springframework.stereotype.Component;

import java.io.InputStream;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Adapter interacting strictly with {@link MediaContract} public contracts
 * to validate AUDIO and WebVTT subtitle assets for Screen tracks.
 */
@Component
public class ScreenTrackMediaContractAdapter implements ScreenTrackMediaContractPort {

    private final MediaContract mediaContract;

    public ScreenTrackMediaContractAdapter(MediaContract mediaContract) {
        this.mediaContract = Objects.requireNonNull(mediaContract, "mediaContract cannot be null.");
    }

    @Override
    public ScreenTrackAssetSnapshot lockAndValidateAudioAsset(UUID audioMediaAssetId) {
        Objects.requireNonNull(audioMediaAssetId, "audioMediaAssetId cannot be null.");
        MediaAssetDetailDTO detail = lockActive(audioMediaAssetId);
        if (detail.mediaType() != MediaTypeDTO.AUDIO) {
            throw new InvalidScreenMediaAssetTypeException(
                    audioMediaAssetId,
                    "AUDIO",
                    String.valueOf(detail.mediaType())
            );
        }
        MediaVersionDTO version = detail.currentVersion();
        if (version == null) {
            throw new InvalidScreenMediaAssetTypeException(audioMediaAssetId, "AUDIO", "NO_ACTIVE_VERSION");
        }
        return new ScreenTrackAssetSnapshot(
                detail.id(),
                detail.currentVersionNumber(),
                version.mimeType(),
                version.publicUrl(),
                detail.status().name()
        );
    }

    @Override
    public UUID uploadAudioAsset(
            InputStream content,
            long sizeBytes,
            String mimeType,
            String originalFilename,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    ) {
        Objects.requireNonNull(content, "Audio content InputStream cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        MediaVisibilityDTO visibility = accessMode == ScreenTrackAccessMode.PUBLIC
                ? MediaVisibilityDTO.PUBLIC
                : MediaVisibilityDTO.PRIVATE;
        String clientTag = "screen.audio:" + entryId;
        UploadMediaAssetResponseDTO created = mediaContract.uploadAsset(new UploadMediaAssetRequestDTO(
                content,
                sizeBytes,
                mimeType,
                MediaTypeDTO.AUDIO,
                visibility,
                originalFilename,
                clientTag
        ));
        if (created == null || created.assetId() == null) {
            throw new IllegalStateException("Media upload returned an empty audio asset result.");
        }
        return created.assetId();
    }

    @Override
    public UUID uploadWebVttSubtitleAsset(
            InputStream content,
            long sizeBytes,
            String originalFilename,
            ScreenTrackAccessMode accessMode,
            UUID entryId
    ) {
        Objects.requireNonNull(content, "WebVTT content InputStream cannot be null.");
        Objects.requireNonNull(entryId, "entryId cannot be null.");
        MediaVisibilityDTO visibility = accessMode == ScreenTrackAccessMode.PUBLIC
                ? MediaVisibilityDTO.PUBLIC
                : MediaVisibilityDTO.PRIVATE;
        String clientTag = "screen.subtitle:" + entryId;
        UploadMediaAssetResponseDTO created = mediaContract.uploadAsset(new UploadMediaAssetRequestDTO(
                content,
                sizeBytes,
                "text/vtt",
                MediaTypeDTO.DOCUMENT,
                visibility,
                originalFilename,
                clientTag
        ));
        if (created == null || created.assetId() == null) {
            throw new IllegalStateException("Media upload returned an empty subtitle asset result.");
        }
        return created.assetId();
    }

    @Override
    public Optional<ActiveAssetVersionInfo> findActiveAssetVersion(UUID mediaAssetId, String expectedMediaType) {
        if (mediaAssetId == null || expectedMediaType == null) {
            return Optional.empty();
        }
        Optional<MediaAssetDetailDTO> detailOpt = mediaContract.getAssetDetail(mediaAssetId);
        if (detailOpt.isEmpty()) {
            return Optional.empty();
        }
        MediaAssetDetailDTO detail = detailOpt.get();
        if (!mediaAssetId.equals(detail.id())
                || detail.status() != MediaAssetStatusDTO.ACTIVE
                || !expectedMediaType.equalsIgnoreCase(String.valueOf(detail.mediaType()))
                || detail.currentVersionNumber() < 1
                || detail.currentVersion() == null) {
            return Optional.empty();
        }
        return Optional.of(new ActiveAssetVersionInfo(
                detail.id(),
                detail.currentVersionNumber(),
                detail.visibility() == MediaVisibilityDTO.PUBLIC
        ));
    }

    @Override
    public ScreenTrackAssetSnapshot lockAndValidateWebVttSubtitleAsset(UUID subtitleMediaAssetId) {
        Objects.requireNonNull(subtitleMediaAssetId, "subtitleMediaAssetId cannot be null.");
        MediaAssetDetailDTO detail = lockActive(subtitleMediaAssetId);
        if (detail.mediaType() != MediaTypeDTO.DOCUMENT) {
            throw new InvalidScreenMediaAssetTypeException(
                    subtitleMediaAssetId,
                    "DOCUMENT(WEBVTT)",
                    String.valueOf(detail.mediaType())
            );
        }
        MediaVersionDTO version = detail.currentVersion();
        if (version == null || !isWebVttVersion(version)) {
            String actual = version == null ? "NO_ACTIVE_VERSION" : version.mimeType();
            throw new InvalidScreenMediaAssetTypeException(subtitleMediaAssetId, "DOCUMENT(text/vtt)", actual);
        }
        return new ScreenTrackAssetSnapshot(
                detail.id(),
                detail.currentVersionNumber(),
                version.mimeType(),
                version.publicUrl(),
                detail.status().name()
        );
    }

    private MediaAssetDetailDTO lockActive(UUID assetId) {
        MediaAssetDetailDTO detail;
        try {
            detail = mediaContract.lockAndValidateActiveAsset(assetId, null);
        } catch (RuntimeException ex) {
            Optional<MediaAssetDetailDTO> fallback = mediaContract.getAssetDetail(assetId);
            if (fallback.isEmpty() || fallback.get().status() != MediaAssetStatusDTO.ACTIVE) {
                throw new ScreenMediaAssetNotFoundException(assetId);
            }
            throw ex;
        }
        if (detail == null || detail.status() != MediaAssetStatusDTO.ACTIVE) {
            throw new ScreenMediaAssetNotFoundException(assetId);
        }
        return detail;
    }

    private static boolean isWebVttVersion(MediaVersionDTO version) {
        String mime = version.mimeType() != null ? version.mimeType().trim().toLowerCase(Locale.ROOT) : "";
        String filename = version.originalFilename() != null
                ? version.originalFilename().trim().toLowerCase(Locale.ROOT)
                : "";
        if (mime.equals("text/vtt") || mime.startsWith("text/vtt;")) {
            return true;
        }
        return (mime.equals("text/plain") || mime.startsWith("text/plain;")) && filename.endsWith(".vtt");
    }
}
