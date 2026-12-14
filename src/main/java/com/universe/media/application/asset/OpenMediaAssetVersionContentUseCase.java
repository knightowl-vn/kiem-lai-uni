package com.universe.media.application.asset;

import com.universe.media.application.exceptions.MediaAssetNotFoundException;
import com.universe.media.application.exceptions.MediaAssetVersionContentHashMismatchException;
import com.universe.media.application.exceptions.MediaAssetVersionNotFoundException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.StorageLocation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.InputStream;
import java.util.Objects;
import java.util.UUID;

/**
 * Opens the binary content for an exact immutable MediaAssetVersion reference.
 *
 * <p><strong>Transaction Boundary:</strong> Resolves and validates asset/version metadata inside a
 * short bounded read-only database transaction, releases the database connection, and opens the
 * remote/external binary stream strictly outside any database transaction.
 *
 * <p><strong>Stream Ownership:</strong> The caller owns and must close the returned {@link InputStream}.
 */
@Service
public class OpenMediaAssetVersionContentUseCase {

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final StorageProviderResolverPort storageProviderResolverPort;
    private final TransactionTemplate readOnlyTransactionTemplate;

    public OpenMediaAssetVersionContentUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            StorageProviderResolverPort storageProviderResolverPort
    ) {
        this(mediaAssetRepositoryPort, mediaAssetVersionRepositoryPort, storageProviderResolverPort, (PlatformTransactionManager) null);
    }

    @Autowired
    public OpenMediaAssetVersionContentUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            StorageProviderResolverPort storageProviderResolverPort,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                storageProviderResolverPort,
                transactionManagerProvider != null ? transactionManagerProvider.getIfAvailable() : null
        );
    }

    public OpenMediaAssetVersionContentUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            StorageProviderResolverPort storageProviderResolverPort,
            PlatformTransactionManager transactionManager
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort,
                "MediaAssetRepositoryPort cannot be null."
        );
        this.mediaAssetVersionRepositoryPort = Objects.requireNonNull(
                mediaAssetVersionRepositoryPort,
                "MediaAssetVersionRepositoryPort cannot be null."
        );
        this.storageProviderResolverPort = Objects.requireNonNull(
                storageProviderResolverPort,
                "StorageProviderResolverPort cannot be null."
        );
        if (transactionManager != null) {
            TransactionTemplate tt = new TransactionTemplate(transactionManager);
            tt.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
            tt.setReadOnly(true);
            this.readOnlyTransactionTemplate = tt;
        } else {
            this.readOnlyTransactionTemplate = null;
        }
    }

    public MediaAssetVersionContentResult execute(
            OpenMediaAssetVersionContentQuery query
    ) {
        Objects.requireNonNull(query, "OpenMediaAssetVersionContentQuery cannot be null.");
        UUID assetId = Objects.requireNonNull(query.assetId(), "Asset ID cannot be null.");
        int versionNumber = query.versionNumber();
        ContentHash expectedContentHash = ContentHash.of(query.contentHash());

        // Phase A: bounded read-only metadata validation (connection released before binary I/O)
        ResolvedVersionTarget target = readOnlyTransactionTemplate != null
                ? readOnlyTransactionTemplate.execute(status -> resolveAndValidateTarget(assetId, versionNumber, expectedContentHash))
                : resolveAndValidateTarget(assetId, versionNumber, expectedContentHash);
        Objects.requireNonNull(target, "ResolvedVersionTarget cannot be null.");

        // Phase B: open remote/external binary stream strictly outside any DB transaction
        BinaryStoragePort binaryStoragePort = storageProviderResolverPort.resolve(target.storageLocation().providerId());
        InputStream contentStream = binaryStoragePort.open(target.storageLocation().key());

        return new MediaAssetVersionContentResult(
                target.assetId(),
                target.versionNumber(),
                target.contentHash(),
                target.mimeType(),
                target.sizeBytes(),
                contentStream
        );
    }

    private ResolvedVersionTarget resolveAndValidateTarget(
            UUID assetId,
            int versionNumber,
            ContentHash expectedContentHash
    ) {
        MediaAsset asset = mediaAssetRepositoryPort.findById(assetId)
                .orElseThrow(() -> new MediaAssetNotFoundException(assetId));
        GetCurrentMediaAssetVersionSnapshotUseCase.requireInternalConsumerEligible(asset);

        MediaAssetVersion version = mediaAssetVersionRepositoryPort
                .findByAssetIdAndVersionNumber(assetId, versionNumber)
                .orElseThrow(() -> new MediaAssetVersionNotFoundException(assetId, versionNumber));

        if (!version.getContentHash().equals(expectedContentHash)) {
            throw new MediaAssetVersionContentHashMismatchException(assetId, versionNumber);
        }

        return new ResolvedVersionTarget(
                version.getAssetId(),
                version.getVersionNumber(),
                version.getContentHash().value(),
                version.getMimeType().value(),
                version.getSizeBytes(),
                version.getStorageLocation()
        );
    }

    private record ResolvedVersionTarget(
            UUID assetId,
            int versionNumber,
            String contentHash,
            String mimeType,
            long sizeBytes,
            StorageLocation storageLocation
    ) {
    }
}
