package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import com.universe.screen.application.ports.ScreenEntryVideoReplacementRepositoryPort;
import com.universe.screen.domain.ScreenEntryVideoReplacement;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Component
public class ScreenAudioTrackMediaAssetReferenceCheckAdapter implements MediaAssetReferenceCheckPort {

    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;
    private final ScreenEntryVideoReplacementRepositoryPort replacementRepository;

    public ScreenAudioTrackMediaAssetReferenceCheckAdapter(ScreenEntryAudioTrackRepositoryPort audioTrackRepository) {
        this(audioTrackRepository, null);
    }

    @Autowired
    public ScreenAudioTrackMediaAssetReferenceCheckAdapter(
            ScreenEntryAudioTrackRepositoryPort audioTrackRepository,
            @Autowired(required = false) ScreenEntryVideoReplacementRepositoryPort replacementRepository
    ) {
        this.audioTrackRepository = Objects.requireNonNull(
                audioTrackRepository,
                "ScreenEntryAudioTrackRepositoryPort cannot be null."
        );
        this.replacementRepository = replacementRepository;
    }

    @Override
    public boolean supports(MediaTypeDTO mediaType) {
        return mediaType == MediaTypeDTO.AUDIO;
    }

    @Override
    public void ensureNotReferenced(UUID mediaAssetId) throws MediaAssetReferencedException {
        if (mediaAssetId == null) {
            return;
        }

        boolean inTx = TransactionSynchronizationManager.isActualTransactionActive();

        // T5: Active staged replacement candidate audio FIRST (Global Lock Order: T1 -> T2 -> T5 -> T6)
        if (replacementRepository != null) {
            Optional<ScreenEntryVideoReplacement> candidateOpt = inTx
                    ? replacementRepository.findByCandidateAudioMediaAssetIdForUpdate(mediaAssetId)
                    : replacementRepository.findByCandidateAudioMediaAssetId(mediaAssetId);
            if (candidateOpt.isPresent() && candidateOpt.get().getStatus().isActive()) {
                throw new MediaAssetReferencedException(
                        mediaAssetId,
                        "Media asset [" + mediaAssetId + "] cannot be archived, deleted, or purged because it is referenced by active staged video replacement ["
                                + candidateOpt.get().getId() + "] (status=" + candidateOpt.get().getStatus() + ")."
                );
            }
        }

        // T6: ScreenEntryAudioTrack rows SECOND (via IDX-01 idx_screen_audio_track_media_asset)
        List<UUID> referencingTrackIds = inTx
                ? audioTrackRepository.findTrackIdsByAudioMediaAssetIdForUpdate(mediaAssetId)
                : audioTrackRepository.findTrackIdsByAudioMediaAssetId(mediaAssetId);

        if (!referencingTrackIds.isEmpty()) {
            throw new MediaAssetReferencedException(
                    mediaAssetId,
                    "Media asset [" + mediaAssetId + "] cannot be archived, deleted, or purged because it is currently referenced by ScreenEntryAudioTrack "
                            + referencingTrackIds + "."
            );
        }
    }
}
