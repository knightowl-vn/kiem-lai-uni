package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.MediaAssetDetailDTO;
import com.universe.media.contracts.dto.MediaAssetInspectionDTO;
import com.universe.media.contracts.dto.MediaAssetStatusDTO;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.interfaces.MediaContract;
import com.universe.screen.application.dto.ScreenMediaAssetInspectionDTO;
import com.universe.screen.application.exceptions.InvalidScreenMediaAssetTypeException;
import com.universe.screen.application.exceptions.ScreenMediaAssetNotFoundException;
import com.universe.screen.application.ports.ScreenMediaValidationPort;
import com.universe.shared.exceptions.BaseApplicationException;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
public class ScreenMediaValidationAdapter implements ScreenMediaValidationPort {

    private final MediaContract mediaContract;

    public ScreenMediaValidationAdapter(MediaContract mediaContract) {
        this.mediaContract = Objects.requireNonNull(mediaContract, "MediaContract cannot be null.");
    }

    @Override
    public void validateImageMediaAsset(UUID mediaAssetId) {
        if (mediaAssetId == null) {
            return;
        }

        Optional<MediaAssetDetailDTO> detailOpt = mediaContract.getAssetDetail(mediaAssetId);
        if (detailOpt.isEmpty()) {
            throw new ScreenMediaAssetNotFoundException(mediaAssetId);
        }

        MediaAssetDetailDTO detail = detailOpt.get();
        if (detail.status() == MediaAssetStatusDTO.DELETED) {
            throw new ScreenMediaAssetNotFoundException(mediaAssetId);
        }

        if (detail.mediaType() != MediaTypeDTO.IMAGE) {
            throw new InvalidScreenMediaAssetTypeException(mediaAssetId, String.valueOf(detail.mediaType()));
        }
    }

    @Override
    public void validateVideoMediaAsset(UUID mediaAssetId) {
        if (mediaAssetId == null) {
            return;
        }

        Optional<MediaAssetDetailDTO> detailOpt = mediaContract.getAssetDetail(mediaAssetId);
        if (detailOpt.isEmpty()) {
            throw new ScreenMediaAssetNotFoundException(mediaAssetId);
        }

        MediaAssetDetailDTO detail = detailOpt.get();
        if (detail.status() == MediaAssetStatusDTO.DELETED) {
            throw new ScreenMediaAssetNotFoundException(mediaAssetId);
        }

        if (detail.mediaType() != MediaTypeDTO.VIDEO) {
            throw new InvalidScreenMediaAssetTypeException(mediaAssetId, "VIDEO", String.valueOf(detail.mediaType()));
        }
    }

    @Override
    public void lockAndValidateVideoMediaAsset(UUID mediaAssetId) {
        if (mediaAssetId == null) {
            return;
        }

        MediaAssetDetailDTO detail;
        try {
            detail = mediaContract.lockAndValidateActiveAsset(mediaAssetId, null);
        } catch (BaseApplicationException e) {
            if ("MEDIA_ASSET_NOT_FOUND".equals(e.getErrorCode())) {
                throw new ScreenMediaAssetNotFoundException(mediaAssetId);
            }
            throw e;
        }

        if (detail == null || detail.status() == MediaAssetStatusDTO.DELETED) {
            throw new ScreenMediaAssetNotFoundException(mediaAssetId);
        }

        if (detail.mediaType() != MediaTypeDTO.VIDEO) {
            throw new InvalidScreenMediaAssetTypeException(mediaAssetId, "VIDEO", String.valueOf(detail.mediaType()));
        }
    }

    @Override
    public ScreenMediaAssetInspectionDTO lockAndInspectVideoMediaAsset(UUID videoMediaAssetId) {
        Objects.requireNonNull(videoMediaAssetId, "Video media asset ID cannot be null.");
        MediaAssetInspectionDTO inspection;
        try {
            inspection = mediaContract.lockAndInspectAsset(videoMediaAssetId, null);
        } catch (BaseApplicationException e) {
            if ("MEDIA_ASSET_NOT_FOUND".equals(e.getErrorCode())) {
                throw new ScreenMediaAssetNotFoundException(videoMediaAssetId);
            }
            throw e;
        }

        if (inspection == null) {
            throw new ScreenMediaAssetNotFoundException(videoMediaAssetId);
        }

        if (inspection.mediaType() != MediaTypeDTO.VIDEO) {
            throw new InvalidScreenMediaAssetTypeException(
                    videoMediaAssetId,
                    "VIDEO",
                    String.valueOf(inspection.mediaType())
            );
        }

        return new ScreenMediaAssetInspectionDTO(
                inspection.id(),
                String.valueOf(inspection.mediaType()),
                String.valueOf(inspection.status())
        );
    }

    @Override
    public void deleteMediaAsset(UUID mediaAssetId) {
        Objects.requireNonNull(mediaAssetId, "Media asset ID cannot be null.");
        mediaContract.delete(mediaAssetId);
    }

    @Override
    public Optional<ScreenMediaAssetInspectionDTO> getMediaAssetInspection(UUID mediaAssetId) {
        if (mediaAssetId == null) {
            return Optional.empty();
        }
        return mediaContract.getAssetDetail(mediaAssetId)
                .map(detail -> new ScreenMediaAssetInspectionDTO(
                        detail.id(),
                        String.valueOf(detail.mediaType()),
                        String.valueOf(detail.status())
                ));
    }
}
