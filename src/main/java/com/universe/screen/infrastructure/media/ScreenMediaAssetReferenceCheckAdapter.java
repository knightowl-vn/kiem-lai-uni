package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.screen.application.ports.ScreenEntryRepositoryPort;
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
public class ScreenMediaAssetReferenceCheckAdapter implements MediaAssetReferenceCheckPort {

    private final ScreenEntryRepositoryPort entryRepository;
    private final ScreenEntryVideoReplacementRepositoryPort replacementRepository;

    public ScreenMediaAssetReferenceCheckAdapter(ScreenEntryRepositoryPort entryRepository) {
        this(entryRepository, null);
    }

    @Autowired
    public ScreenMediaAssetReferenceCheckAdapter(
            ScreenEntryRepositoryPort entryRepository,
            @Autowired(required = false) ScreenEntryVideoReplacementRepositoryPort replacementRepository
    ) {
        this.entryRepository = Objects.requireNonNull(entryRepository, "ScreenEntryRepositoryPort cannot be null.");
        this.replacementRepository = replacementRepository;
    }

    @Override
    public boolean supports(MediaTypeDTO mediaType) {
        return mediaType == MediaTypeDTO.VIDEO;
    }

    @Override
    public void ensureNotReferenced(UUID mediaAssetId) throws MediaAssetReferencedException {
        if (mediaAssetId == null) {
            return;
        }

        boolean inTx = TransactionSynchronizationManager.isActualTransactionActive();
        // T4: ScreenEntry references FIRST
        List<UUID> referencingEntryIds = inTx
                ? entryRepository.findEntryIdsByVideoMediaAssetIdForUpdate(mediaAssetId)
                : entryRepository.findEntryIdsByVideoMediaAssetId(mediaAssetId);

        if (!referencingEntryIds.isEmpty()) {
            throw new MediaAssetReferencedException(
                    mediaAssetId,
                    "Media asset [" + mediaAssetId + "] cannot be archived, deleted, or purged because it is currently referenced by ScreenEntry "
                            + referencingEntryIds + "."
            );
        }

        // T5: Active staged video replacement candidate reference SECOND (Global Lock Order: T1 -> T2 -> T4 -> T5)
        if (replacementRepository != null) {
            Optional<ScreenEntryVideoReplacement> candidateOpt = inTx
                    ? replacementRepository.findByCandidateVideoMediaAssetIdForUpdate(mediaAssetId)
                    : replacementRepository.findByCandidateVideoMediaAssetId(mediaAssetId);
            if (candidateOpt.isPresent() && candidateOpt.get().getStatus().isActive()) {
                throw new MediaAssetReferencedException(
                        mediaAssetId,
                        "Media asset [" + mediaAssetId + "] cannot be archived, deleted, or purged because it is referenced by active staged video replacement ["
                                + candidateOpt.get().getId() + "] (status=" + candidateOpt.get().getStatus() + ")."
                );
            }
        }
    }
}
