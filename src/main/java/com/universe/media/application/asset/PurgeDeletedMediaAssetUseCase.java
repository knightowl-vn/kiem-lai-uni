package com.universe.media.application.asset;

import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaImageVariantRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.BinaryStoragePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.application.ports.storage.StorageProviderResolverPort;
import com.universe.media.contracts.dto.MediaTypeDTO;
import com.universe.media.contracts.exceptions.MediaReferenceCheckUnavailableException;
import com.universe.media.contracts.interfaces.MediaAssetReferenceCheckPort;
import com.universe.media.domain.MediaAsset;
import com.universe.media.domain.MediaAssetVersion;
import com.universe.media.domain.MediaImageVariant;
import com.universe.media.domain.MediaType;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Orchestrator use case for purging an expired DELETED MediaAsset.
 *
 * <p><strong>Transaction Boundary:</strong>
 * This orchestrator is intentionally <em>NOT</em> {@code @Transactional}. No database transaction is held
 * open during physical binary I/O against {@link BinaryStoragePort}.
 *
 * <p><strong>Purge Ordering:</strong>
 * <ol>
 *     <li>Check aggregate existence. If missing, treat as already-purged idempotent success (zero-count result).</li>
 *     <li>Validate eligibility via {@link MediaAsset#isPurgeEligible(Instant)}.</li>
 *     <li>Validate absence of consumer references via registered {@link MediaAssetReferenceCheckPort} instances.</li>
 *     <li>Collect all persisted {@link com.universe.media.domain.StorageLocation} values for versions and variants.</li>
 *     <li>Physically delete all variant binaries via resolved {@link BinaryStoragePort#delete(com.universe.media.domain.StorageKey)}.</li>
 *     <li>Physically delete all source version binaries via resolved {@link BinaryStoragePort#delete(com.universe.media.domain.StorageKey)}.</li>
 *     <li>Execute atomic bottom-up relational metadata removal via {@link PurgeMediaAssetMetadataService#execute(UUID)}.</li>
 * </ol>
 *
 * <p><strong>Failure &amp; Retry Semantics:</strong>
 * If physical storage deletion fails, the process halts immediately. Database metadata remains in {@code DELETED}
 * status, ensuring the asset remains a candidate for future purge retry without corrupting relational state.
 */
@Service
public class PurgeDeletedMediaAssetUseCase {

    public static final Duration RETENTION_GRACE_PERIOD = Duration.ofDays(7);

    private final MediaAssetRepositoryPort mediaAssetRepositoryPort;
    private final MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    private final MediaImageVariantRepositoryPort mediaImageVariantRepositoryPort;
    private final StorageProviderResolverPort storageProviderResolverPort;
    private final PurgeMediaAssetMetadataService purgeMediaAssetMetadataService;
    private final ClockPort clockPort;
    private final com.universe.media.application.storage.StorageKeyAllocationService storageKeyAllocationService;
    private final com.universe.media.application.storage.MediaStorageCutoverBarrier cutoverBarrier;
    private final List<MediaAssetReferenceCheckPort> referenceCheckPorts;
    private final MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort;
    private final MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    private final MediaHlsTrackPackagePort trackPackagePort;
    private final MediaHlsVideoRenditionPort videoRenditionPort;

    public PurgeDeletedMediaAssetUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaImageVariantRepositoryPort mediaImageVariantRepositoryPort,
            StorageProviderResolverPort storageProviderResolverPort,
            PurgeMediaAssetMetadataService purgeMediaAssetMetadataService,
            ClockPort clockPort,
            com.universe.media.application.storage.StorageKeyAllocationService storageKeyAllocationService,
            com.universe.media.application.storage.MediaStorageCutoverBarrier cutoverBarrier,
            List<MediaAssetReferenceCheckPort> referenceCheckPorts,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                mediaImageVariantRepositoryPort,
                storageProviderResolverPort,
                purgeMediaAssetMetadataService,
                clockPort,
                storageKeyAllocationService,
                cutoverBarrier,
                referenceCheckPorts,
                hlsPackageRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                (MediaHlsVideoRenditionPort) null
        );
    }

    @Autowired
    public PurgeDeletedMediaAssetUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaImageVariantRepositoryPort mediaImageVariantRepositoryPort,
            StorageProviderResolverPort storageProviderResolverPort,
            PurgeMediaAssetMetadataService purgeMediaAssetMetadataService,
            ClockPort clockPort,
            com.universe.media.application.storage.StorageKeyAllocationService storageKeyAllocationService,
            com.universe.media.application.storage.MediaStorageCutoverBarrier cutoverBarrier,
            List<MediaAssetReferenceCheckPort> referenceCheckPorts,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            ObjectProvider<MediaHlsVideoRenditionPort> videoRenditionPortProvider
    ) {
        this(
                mediaAssetRepositoryPort,
                mediaAssetVersionRepositoryPort,
                mediaImageVariantRepositoryPort,
                storageProviderResolverPort,
                purgeMediaAssetMetadataService,
                clockPort,
                storageKeyAllocationService,
                cutoverBarrier,
                referenceCheckPorts,
                hlsPackageRepositoryPort,
                packagingJobRepositoryPort,
                trackPackagePort,
                videoRenditionPortProvider != null ? videoRenditionPortProvider.getIfAvailable() : null
        );
    }

    public PurgeDeletedMediaAssetUseCase(
            MediaAssetRepositoryPort mediaAssetRepositoryPort,
            MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort,
            MediaImageVariantRepositoryPort mediaImageVariantRepositoryPort,
            StorageProviderResolverPort storageProviderResolverPort,
            PurgeMediaAssetMetadataService purgeMediaAssetMetadataService,
            ClockPort clockPort,
            com.universe.media.application.storage.StorageKeyAllocationService storageKeyAllocationService,
            com.universe.media.application.storage.MediaStorageCutoverBarrier cutoverBarrier,
            List<MediaAssetReferenceCheckPort> referenceCheckPorts,
            MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort,
            MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort videoRenditionPort
    ) {
        this.mediaAssetRepositoryPort = Objects.requireNonNull(
                mediaAssetRepositoryPort,
                "MediaAssetRepositoryPort cannot be null."
        );
        this.mediaAssetVersionRepositoryPort = Objects.requireNonNull(
                mediaAssetVersionRepositoryPort,
                "MediaAssetVersionRepositoryPort cannot be null."
        );
        this.mediaImageVariantRepositoryPort = Objects.requireNonNull(
                mediaImageVariantRepositoryPort,
                "MediaImageVariantRepositoryPort cannot be null."
        );
        this.storageProviderResolverPort = Objects.requireNonNull(
                storageProviderResolverPort,
                "StorageProviderResolverPort cannot be null."
        );
        this.purgeMediaAssetMetadataService = Objects.requireNonNull(
                purgeMediaAssetMetadataService,
                "PurgeMediaAssetMetadataService cannot be null."
        );
        this.clockPort = Objects.requireNonNull(
                clockPort,
                "ClockPort cannot be null."
        );
        this.storageKeyAllocationService = storageKeyAllocationService;
        this.cutoverBarrier = cutoverBarrier;
        this.referenceCheckPorts = referenceCheckPorts != null ? referenceCheckPorts : List.of();
        // Retained directly so runtime execute(...) also fails closed explicitly if constructed programmatically with null.
        this.hlsPackageRepositoryPort = hlsPackageRepositoryPort;
        this.packagingJobRepositoryPort = packagingJobRepositoryPort;
        this.trackPackagePort = trackPackagePort;
        this.videoRenditionPort = videoRenditionPort;
    }

    public PurgeDeletedMediaAssetResult execute(
            PurgeDeletedMediaAssetCommand command
    ) {
        Objects.requireNonNull(command, "PurgeDeletedMediaAssetCommand cannot be null.");

        UUID assetId = Objects.requireNonNull(command.assetId(), "Asset ID cannot be null.");
        if (hlsPackageRepositoryPort == null) {
            throw new IllegalStateException(
                    "Cannot purge media asset [ID: " + assetId
                            + "]: required MediaVideoHlsPackageRepositoryPort is unavailable (fail-closed)."
            );
        }
        if (packagingJobRepositoryPort == null) {
            throw new IllegalStateException(
                    "Cannot purge media asset [ID: " + assetId
                            + "]: required MediaVideoPackagingJobRepositoryPort is unavailable (fail-closed)."
            );
        }
        if (trackPackagePort == null) {
            throw new IllegalStateException(
                    "Cannot purge media asset [ID: " + assetId
                            + "]: required MediaHlsTrackPackagePort is unavailable (fail-closed)."
            );
        }
        Instant now = clockPort.now();

        // 1. Load asset; if missing, treat as already-purged idempotent success
        Optional<MediaAsset> assetOpt = mediaAssetRepositoryPort.findById(assetId);
        if (assetOpt.isEmpty()) {
            return new PurgeDeletedMediaAssetResult(
                    assetId,
                    0,
                    0,
                    now
            );
        }

        MediaAsset asset = assetOpt.get();

        // 2. Validate eligibility using domain aggregate method
        Instant cutoff = now.minus(RETENTION_GRACE_PERIOD);
        if (!asset.isPurgeEligible(cutoff)) {
            throw new IllegalStateException(
                    "Media asset [ID: " + assetId + "] is not eligible for purge. Status: "
                            + asset.getStatus() + ", updatedAt: " + asset.getUpdatedAt() + ", cutoff: " + cutoff
            );
        }

        // 2b. Validate absence of consumer references before physical storage deletion
        MediaType domainType = asset.getMediaType();
        MediaTypeDTO typeDto = MediaTypeDTO.valueOf(domainType.name());

        List<MediaAssetReferenceCheckPort> applicablePorts = referenceCheckPorts.stream()
                .filter(port -> port.supports(typeDto))
                .toList();

        if (requiresMandatoryReferenceCheck(domainType) && applicablePorts.isEmpty()) {
            throw new MediaReferenceCheckUnavailableException(
                    assetId,
                    typeDto,
                    "Cannot purge " + domainType + " asset [" + assetId + "]: "
                            + "required reference check protection is not registered or unavailable."
            );
        }

        for (MediaAssetReferenceCheckPort port : applicablePorts) {
            port.ensureNotReferenced(assetId);
        }

        // 2c. Fail-closed protection if any legacy HLS package, packaging job, Hybrid track package, or shared video rendition exists
        if (hlsPackageRepositoryPort.existsByAssetId(assetId)
                || packagingJobRepositoryPort.existsByAssetId(assetId)
                || trackPackagePort.existsByAssetId(assetId)
                || trackPackagePort.existsAudioPackageTargetingVideoAsset(assetId)
                || (videoRenditionPort != null && videoRenditionPort.existsByAssetId(assetId))) {
            throw new IllegalStateException(
                    "Cannot purge media asset [ID: " + assetId
                            + "]: HLS packaging jobs or packages exist (including Hybrid track packages and immutable video renditions) and must be purged via HLS-aware cleanup first."
            );
        }

        // 3. Collect versions and variants using persisted StorageLocation values only
        List<MediaAssetVersion> versions = mediaAssetVersionRepositoryPort.findAllByAssetId(assetId);
        List<UUID> versionIds = versions.stream().map(MediaAssetVersion::getId).toList();
        List<MediaImageVariant> variants = versionIds.isEmpty()
                ? List.of()
                : mediaImageVariantRepositoryPort.findAllByVersionIds(versionIds);

        // 4. Physical Storage Deletion (No DB transaction held)
        boolean cutoverActive = (cutoverBarrier != null && cutoverBarrier.isCutoverActive() && storageKeyAllocationService != null);

        // 4a. Delete all derivative variant physical binaries (skip virtual CDN-transformed variants)
        for (MediaImageVariant variant : variants) {
            if (variant.isPhysical()) {
                BinaryStoragePort port = storageProviderResolverPort.resolve(variant.getStorageLocation().providerId());
                port.purgeExactKey(variant.getStorageLocation().key());
                if (cutoverActive) {
                    storageKeyAllocationService.tombstoneAllocationByLocation(
                            variant.getStorageLocation().providerId(),
                            variant.getStorageLocation().key()
                    );
                }
            }
        }

        // 4b. Delete all source version physical binaries
        for (MediaAssetVersion version : versions) {
            BinaryStoragePort port = storageProviderResolverPort.resolve(version.getStorageLocation().providerId());
            port.purgeExactKey(version.getStorageLocation().key());
            if (cutoverActive) {
                storageKeyAllocationService.tombstoneAllocationByLocation(
                        version.getStorageLocation().providerId(),
                        version.getStorageLocation().key()
                );
            }
        }

        // 5. Relational Metadata Deletion (Strict bottom-up in one short write transaction, accepts only assetId)
        purgeMediaAssetMetadataService.execute(assetId);

        return new PurgeDeletedMediaAssetResult(
                assetId,
                versions.size(),
                variants.size(),
                now
        );
    }

    private static boolean requiresMandatoryReferenceCheck(MediaType domainType) {
        return domainType == MediaType.VIDEO
                || domainType == MediaType.AUDIO
                || domainType == MediaType.DOCUMENT;
    }
}
