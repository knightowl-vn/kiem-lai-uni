package com.universe.media.application.asset;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaVisibility;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class ChangeMediaVisibilityUseCase {

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final ClockPort clockPort;
    private final List<MediaAssetReferenceCheckPort> referenceCheckPorts;

    @Autowired
    public ChangeMediaVisibilityUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            ClockPort clockPort,
            List<MediaAssetReferenceCheckPort> referenceCheckPorts
    ) {
        this.mediaAssetRepositoryPort =
                Objects.requireNonNull(
                        mediaAssetRepositoryPort,
                        "MediaAssetRepositoryPort cannot be null."
                );
        this.clockPort =
                Objects.requireNonNull(
                        clockPort,
                        "ClockPort cannot be null."
                );
        this.referenceCheckPorts = referenceCheckPorts != null ? List.copyOf(referenceCheckPorts) : List.of();
    }

    public ChangeMediaVisibilityUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            ClockPort clockPort
    ) {
        this(mediaAssetRepositoryPort, clockPort, List.of());
    }

    @Transactional
    public void execute(
            ChangeMediaVisibilityCommand command
    ) {
        Objects.requireNonNull(
                command,
                "ChangeMediaVisibilityCommand cannot be null."
        );

        UUID assetId =
                Objects.requireNonNull(
                        command.assetId(),
                        "Asset ID cannot be null."
                );

        MediaAsset asset =
                mediaAssetRepositoryPort
                        .findByIdForUpdate(assetId)
                        .orElseThrow(() ->
                                new MediaAssetNotFoundException(assetId)
                        );

        Instant now = clockPort.now();

        MediaVisibility currentVisibility = asset.getVisibility();

        if (currentVisibility == MediaVisibility.PUBLIC
                && command.newVisibility() != null
                && command.newVisibility() != MediaVisibility.PUBLIC) {
            MediaTypeDTO typeDto = MediaTypeDTO.valueOf(asset.getMediaType().name());
            for (MediaAssetReferenceCheckPort port : referenceCheckPorts) {
                if (port.supports(typeDto)) {
                    port.ensureNotReferenced(assetId);
                }
            }
        }

        asset.changeVisibility(
                command.newVisibility(),
                now
        );

        if (asset.getVisibility() != currentVisibility) {
            mediaAssetRepositoryPort.save(asset);
        }
    }
}
