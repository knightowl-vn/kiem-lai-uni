package com.universe.media.application.asset;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.hls.CancelOrSupersedeMediaVideoPackagingUseCase;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaReferenceCheckUnavailableException;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetStatus;
import com.universe.media.domain.MediaType;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
public class DeleteMediaAssetUseCase {

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final ClockPort clockPort;
    private final List<MediaAssetReferenceCheckPort> referenceCheckPorts;
    private final CancelOrSupersedeMediaVideoPackagingUseCase cancelOrSupersedeUseCase;

    @Autowired
    public DeleteMediaAssetUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            ClockPort clockPort,
            List<MediaAssetReferenceCheckPort> referenceCheckPorts,
            CancelOrSupersedeMediaVideoPackagingUseCase cancelOrSupersedeUseCase
    ) {
        this(
                mediaAssetRepositoryPort,
                clockPort,
                referenceCheckPorts,
                Objects.requireNonNull(
                        cancelOrSupersedeUseCase,
                        "CancelOrSupersedeMediaVideoPackagingUseCase cannot be null."
                ),
                true
        );
    }

    public DeleteMediaAssetUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            ClockPort clockPort
    ) {
        this(mediaAssetRepositoryPort, clockPort, List.of(), null, false);
    }

    public DeleteMediaAssetUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            ClockPort clockPort,
            List<MediaAssetReferenceCheckPort> referenceCheckPorts
    ) {
        this(mediaAssetRepositoryPort, clockPort, referenceCheckPorts, null, false);
    }

    private DeleteMediaAssetUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            ClockPort clockPort,
            List<MediaAssetReferenceCheckPort> referenceCheckPorts,
            CancelOrSupersedeMediaVideoPackagingUseCase cancelOrSupersedeUseCase,
            boolean strictVideoWiring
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
        this.referenceCheckPorts = referenceCheckPorts != null ? referenceCheckPorts : List.of();
        this.cancelOrSupersedeUseCase = strictVideoWiring
                ? Objects.requireNonNull(
                        cancelOrSupersedeUseCase,
                        "CancelOrSupersedeMediaVideoPackagingUseCase cannot be null."
                )
                : cancelOrSupersedeUseCase;
    }

    @Transactional
    public void execute(
            DeleteMediaAssetCommand command
    ) {
        Objects.requireNonNull(
                command,
                "DeleteMediaAssetCommand cannot be null."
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

        MediaType domainType = asset.getMediaType();
        if (asset.getStatus() == MediaAssetStatus.DELETED) {
            if (requiresHlsLifecycleCancellation(domainType)) {
                requireHlsCancelUseCase(assetId, domainType).cancelAllForAssetDeletionInCurrentTransaction(
                        assetId,
                        "Asset [" + assetId + "] already DELETED HLS cleanup."
                );
            }
            return;
        }

        MediaTypeDTO typeDto = MediaTypeDTO.valueOf(domainType.name());

        List<MediaAssetReferenceCheckPort> applicablePorts = referenceCheckPorts.stream()
                .filter(port -> port.supports(typeDto))
                .toList();

        if (requiresMandatoryReferenceCheck(domainType) && applicablePorts.isEmpty()) {
            throw new MediaReferenceCheckUnavailableException(
                    assetId,
                    typeDto,
                    "Cannot delete " + domainType + " asset [" + assetId + "]: "
                            + "required reference check protection is not registered or unavailable."
            );
        }

        if (requiresHlsLifecycleCancellation(domainType)) {
            CancelOrSupersedeMediaVideoPackagingUseCase cancelUseCase = requireHlsCancelUseCase(assetId, domainType);
            // Global Lock Order (CP04-B B7): pre-lock T2 media_video_packaging_jobs BEFORE
            // T4/T5/T6 consumer reference checks; if referenced, TX rolls back with zero mutations.
            cancelUseCase.preLockPackagingJobsForAssetInCurrentTransaction(assetId);
        }

        for (MediaAssetReferenceCheckPort port : applicablePorts) {
            port.ensureNotReferenced(assetId);
        }

        Instant now = clockPort.now();

        asset.markDeleted(now);

        mediaAssetRepositoryPort.save(asset);

        if (requiresHlsLifecycleCancellation(domainType)) {
            cancelOrSupersedeUseCase.cancelAllForAssetDeletionInCurrentTransaction(
                    assetId,
                    "Asset [" + assetId + "] deleted."
            );
        }
    }

    private static boolean requiresHlsLifecycleCancellation(MediaType domainType) {
        return domainType == MediaType.VIDEO || domainType == MediaType.AUDIO;
    }

    private static boolean requiresMandatoryReferenceCheck(MediaType domainType) {
        return domainType == MediaType.VIDEO
                || domainType == MediaType.AUDIO
                || domainType == MediaType.DOCUMENT;
    }

    private CancelOrSupersedeMediaVideoPackagingUseCase requireHlsCancelUseCase(UUID assetId, MediaType domainType) {
        if (cancelOrSupersedeUseCase == null) {
            throw new IllegalStateException(
                    "Cannot delete " + domainType + " asset [" + assetId
                            + "]: required CancelOrSupersedeMediaVideoPackagingUseCase is unavailable (fail-closed)."
            );
        }
        return cancelOrSupersedeUseCase;
    }
}
