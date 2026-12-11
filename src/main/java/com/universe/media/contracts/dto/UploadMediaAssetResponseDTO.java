package com.universe.media.contracts.dto;

import java.util.UUID;

/**
 * Public response DTO returned after successfully uploading a media asset.
 *
 * <p>{@code newlyAllocated} is {@code Boolean.TRUE} strictly when the Media upload contract
 * authoritatively allocated a fresh asset identity during this call, {@code Boolean.FALSE}
 * if an existing asset was reused, and {@code null} when allocation ownership is unknown.
 */
public record UploadMediaAssetResponseDTO(
        UUID assetId,
        Boolean newlyAllocated
) {
    public UploadMediaAssetResponseDTO(UUID assetId) {
        this(assetId, null);
    }

    public static UploadMediaAssetResponseDTO newlyAllocated(UUID assetId) {
        return new UploadMediaAssetResponseDTO(assetId, Boolean.TRUE);
    }

    public boolean isConfirmedNewlyAllocated() {
        return Boolean.TRUE.equals(newlyAllocated);
    }
}
