package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.screen.application.ports.ScreenEntrySubtitleRepositoryPort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Screen bounded-context adapter implementing {@link MediaAssetReferenceCheckPort} for {@link MediaTypeDTO#DOCUMENT}.
 *
 * <p>Protects Screen WebVTT subtitle assets from generic Media archive, delete, or physical purge whenever
 * any {@link com.universe.screen.domain.ScreenEntrySubtitle} row (DRAFT, PUBLISHED, or ARCHIVED,
 * across any ScreenEntry including shared-asset bindings) references the asset.
 *
 * <p><strong>Concurrency &amp; Locking:</strong>
 * When called inside an active ambient transaction (where caller holds {@code media_assets FOR UPDATE} first),
 * executes {@link ScreenEntrySubtitleRepositoryPort#findSubtitleIdsBySubtitleMediaAssetIdForUpdate(UUID)}
 * to perform an InnoDB locking current-read under the established Global Lock Order
 * ({@code MediaAsset} first, Screen subtitle rows second). Outside an active transaction (e.g., purge pre-check),
 * executes the non-locking {@link ScreenEntrySubtitleRepositoryPort#findSubtitleIdsBySubtitleMediaAssetId(UUID)} read.
 */
@Component
public class ScreenSubtitleMediaAssetReferenceCheckAdapter implements MediaAssetReferenceCheckPort {

    private final ScreenEntrySubtitleRepositoryPort subtitleRepository;

    public ScreenSubtitleMediaAssetReferenceCheckAdapter(ScreenEntrySubtitleRepositoryPort subtitleRepository) {
        this.subtitleRepository = Objects.requireNonNull(
                subtitleRepository,
                "ScreenEntrySubtitleRepositoryPort cannot be null."
        );
    }

    @Override
    public boolean supports(MediaTypeDTO mediaType) {
        return mediaType == MediaTypeDTO.DOCUMENT;
    }

    @Override
    public void ensureNotReferenced(UUID mediaAssetId) throws MediaAssetReferencedException {
        if (mediaAssetId == null) {
            return;
        }

        List<UUID> referencingSubtitleIds;
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            referencingSubtitleIds = subtitleRepository.findSubtitleIdsBySubtitleMediaAssetIdForUpdate(mediaAssetId);
        } else {
            referencingSubtitleIds = subtitleRepository.findSubtitleIdsBySubtitleMediaAssetId(mediaAssetId);
        }

        if (!referencingSubtitleIds.isEmpty()) {
            throw new MediaAssetReferencedException(
                    mediaAssetId,
                    "Media asset [" + mediaAssetId + "] cannot be archived, deleted, or purged because it is currently referenced by ScreenEntrySubtitle "
                            + referencingSubtitleIds + "."
            );
        }
    }
}
