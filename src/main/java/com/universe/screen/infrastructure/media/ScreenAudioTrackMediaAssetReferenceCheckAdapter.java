package com.universe.screen.infrastructure.media;

import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.screen.application.ports.ScreenEntryAudioTrackRepositoryPort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Screen bounded-context adapter implementing {@link MediaAssetReferenceCheckPort} for {@link MediaTypeDTO#AUDIO}.
 *
 * <p>Protects Screen audio assets from generic Media archive, delete, or physical purge whenever
 * any {@link com.universe.screen.domain.ScreenEntryAudioTrack} row (DRAFT, PUBLISHED, or ARCHIVED,
 * across any ScreenEntry including shared-asset bindings) references the asset.
 *
 * <p><strong>Concurrency &amp; Locking:</strong>
 * When called inside an active ambient transaction (where caller holds {@code media_assets FOR UPDATE} first),
 * executes {@link ScreenEntryAudioTrackRepositoryPort#findTrackIdsByAudioMediaAssetIdForUpdate(UUID)}
 * to perform an InnoDB locking current-read under the established Global Lock Order
 * ({@code MediaAsset} first, Screen track rows second). Outside an active transaction (e.g., purge pre-check),
 * executes the non-locking {@link ScreenEntryAudioTrackRepositoryPort#findTrackIdsByAudioMediaAssetId(UUID)} read.
 */
@Component
public class ScreenAudioTrackMediaAssetReferenceCheckAdapter implements MediaAssetReferenceCheckPort {

    private final ScreenEntryAudioTrackRepositoryPort audioTrackRepository;

    public ScreenAudioTrackMediaAssetReferenceCheckAdapter(ScreenEntryAudioTrackRepositoryPort audioTrackRepository) {
        this.audioTrackRepository = Objects.requireNonNull(
                audioTrackRepository,
                "ScreenEntryAudioTrackRepositoryPort cannot be null."
        );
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

        List<UUID> referencingTrackIds;
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            referencingTrackIds = audioTrackRepository.findTrackIdsByAudioMediaAssetIdForUpdate(mediaAssetId);
        } else {
            referencingTrackIds = audioTrackRepository.findTrackIdsByAudioMediaAssetId(mediaAssetId);
        }

        if (!referencingTrackIds.isEmpty()) {
            throw new MediaAssetReferencedException(
                    mediaAssetId,
                    "Media asset [" + mediaAssetId + "] cannot be archived, deleted, or purged because it is currently referenced by ScreenEntryAudioTrack "
                            + referencingTrackIds + "."
            );
        }
    }
}
