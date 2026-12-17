package com.universe.homepage.infrastructure.media;

import com.universe.homepage.application.ports.HomepageConfigurationRepositoryPort;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaAssetReferencedException;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Protects Media assets referenced by Homepage {@code DRAFT}, {@code PUBLISHED}, and retained rollback
 * ({@code last 10 SUPERSEDED}) revisions from archive, delete, purge, or PUBLIC->non-PUBLIC downgrade.
 *
 * <p>Preserves Global Lock Order: caller ({@code ArchiveMediaAssetUseCase}, {@code DeleteMediaAssetUseCase},
 * {@code ChangeMediaVisibilityUseCase}) locks {@code media_assets} FIRST, then this adapter locks
 * {@code homepage_revision_asset_refs} SECOND.
 */
@Component
public class HomepageMediaAssetReferenceCheckAdapter implements MediaAssetReferenceCheckPort {

    private final HomepageConfigurationRepositoryPort homepageRepository;

    public HomepageMediaAssetReferenceCheckAdapter(HomepageConfigurationRepositoryPort homepageRepository) {
        this.homepageRepository = Objects.requireNonNull(homepageRepository, "homepageRepository must not be null");
    }

    @Override
    public boolean supports(MediaTypeDTO mediaType) {
        return mediaType == MediaTypeDTO.IMAGE || mediaType == MediaTypeDTO.VIDEO;
    }

    @Override
    public void ensureNotReferenced(UUID mediaAssetId) throws MediaAssetReferencedException {
        if (mediaAssetId == null) {
            return;
        }
        boolean inTx = TransactionSynchronizationManager.isActualTransactionActive();
        List<UUID> referencingRevisions = inTx
                ? homepageRepository.findProtectedReferencingRevisionIdsForUpdate(
                        mediaAssetId,
                        HomepageConfigurationRepositoryPort.RETAINED_SUPERSEDED_WINDOW
                )
                : homepageRepository.findProtectedReferencingRevisionIds(
                        mediaAssetId,
                        HomepageConfigurationRepositoryPort.RETAINED_SUPERSEDED_WINDOW
                );

        if (!referencingRevisions.isEmpty()) {
            throw new MediaAssetReferencedException(
                    mediaAssetId,
                    "Media asset [" + mediaAssetId + "] cannot be archived, deleted, purged, or made non-PUBLIC "
                            + "because it is currently protected by Homepage revision(s) " + referencingRevisions + "."
            );
        }
    }
}
