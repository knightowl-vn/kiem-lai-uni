package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.CompleteVerifiedIncrementalHlsPublicationUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPackagingArtifactLimits;
import com.universe.media.application.hls.HlsPackagingRetentionPolicy;
import com.universe.media.application.hls.HlsRenditionRemoteVerificationService;
import com.universe.media.application.hls.HlsStorageHealthGate;
import com.universe.media.application.hls.HybridHlsAudioPackagingCoordinator;
import com.universe.media.application.hls.IncrementalHlsRenditionCoordinator;
import com.universe.media.application.hls.MediaAudioSourceDownloadPort;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.ProcessClaimedHybridHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaAudioSourceSnapshotUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.ports.storage.HlsDualDestinationStoragePort;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsVideoRenditionPort;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.infrastructure.storage.r2hls.HybridR2HlsStorageProperties;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * Passive Spring configuration registering canonical immutable HLS worker beans ONLY when
 * {@code media.hls.worker.enabled=true}, {@code media.hls.packaging.enabled=true}, and
 * {@code media.hls.hybrid.storage.enabled=true}. Schedules zero background work on startup.
 */
@Configuration
@Conditional(HybridHlsPackagingWorkerCoreCondition.class)
public class HybridHlsPackagingWorkerConfiguration {

    @Bean
    public HlsStorageHealthGate hlsStorageHealthGate(ClockPort clockPort) {
        return new HlsStorageHealthGate(clockPort);
    }

    @Bean
    public HlsLocalEncodeCheckpointStore hlsLocalEncodeCheckpointStore(
            HlsPackagingProperties packagingProperties,
            LocalFfmpegHlsPackagingEngine packagingEngine,
            ClockPort clockPort
    ) {
        java.nio.file.Path scratchRoot = packagingEngine.scratchRootDir() != null
                ? packagingEngine.scratchRootDir()
                : packagingProperties.scratchRootDir();
        HlsScratchOwnership ownership = packagingEngine.scratchOwnership() != null
                ? packagingEngine.scratchOwnership()
                : new HlsScratchOwnership();
        return new HlsLocalEncodeCheckpointStore(scratchRoot, ownership, clockPort);
    }

    @Bean
    public IncrementalHlsRenditionCoordinator incrementalHlsRenditionCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort,
            MediaHlsVideoRenditionPort renditionPort,
            HlsRenditionRemoteVerificationService remoteVerificationService,
            CompleteVerifiedIncrementalHlsPublicationUseCase publicationUseCase,
            ClockPort clockPort,
            HlsLocalEncodeCheckpointStore checkpointStore
    ) {
        return new IncrementalHlsRenditionCoordinator(
                packagingEngine,
                storagePort,
                trackPackagePort,
                renditionPort,
                remoteVerificationService,
                publicationUseCase,
                clockPort,
                com.universe.media.application.ports.storage.HlsStorageKeyFormat.V2,
                checkpointStore
        );
    }

    @Bean
    public HybridHlsAudioPackagingCoordinator hybridHlsAudioPackagingCoordinator(
            LocalFfmpegHlsPackagingEngine packagingEngine,
            HlsDualDestinationStoragePort storagePort,
            MediaHlsTrackPackagePort trackPackagePort,
            ClockPort clockPort
    ) {
        return new HybridHlsAudioPackagingCoordinator(packagingEngine, storagePort, trackPackagePort, clockPort);
    }

    @Bean
    public ProcessClaimedHybridHlsPackagingLeaseUseCase processClaimedHybridHlsPackagingLeaseUseCase(
            ResolveMediaVideoSourceSnapshotUseCase resolveVideoSourceSnapshotUseCase,
            ResolveMediaAudioSourceSnapshotUseCase resolveAudioSourceSnapshotUseCase,
            MediaVideoSourceDownloadPort videoSourceDownloadPort,
            MediaAudioSourceDownloadPort audioSourceDownloadPort,
            HybridHlsAudioPackagingCoordinator audioPackagingCoordinator,
            MediaHlsTrackPackagePort trackPackagePort,
            ObjectProvider<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            HlsPackagingRetentionPolicy retentionPolicy,
            FailMediaVideoPackagingJobUseCase failMediaVideoPackagingJobUseCase,
            HybridR2HlsStorageProperties hybridStorageProperties,
            IncrementalHlsRenditionCoordinator incrementalRenditionCoordinator,
            HlsStorageHealthGate storageHealthGate
    ) {
        LocalHlsPackageInventory.InventoryLimits limits =
                LocalHlsPackageInventory.InventoryLimits.boundedByRemote(
                        Math.min(
                                hybridStorageProperties.publicHls().maxVerificationCount(),
                                hybridStorageProperties.privateHls().maxVerificationCount()
                        ),
                        Math.min(
                                hybridStorageProperties.publicHls().maxArtifactSizeBytes(),
                                hybridStorageProperties.privateHls().maxArtifactSizeBytes()
                        )
                );
        HlsPackagingArtifactLimits policy = new HlsPackagingArtifactLimits(
                limits.maxObjectCount(),
                limits.maxSingleObjectBytes(),
                HlsPackagingArtifactLimits.DEFAULT_BASE_RETRY_BACKOFF,
                HlsPackagingArtifactLimits.DEFAULT_MAX_RETRY_BACKOFF
        );
        List<MediaHlsAudioTrackTargetProvider> providers = audioTrackTargetProviders.orderedStream().toList();
        return new ProcessClaimedHybridHlsPackagingLeaseUseCase(
                resolveVideoSourceSnapshotUseCase,
                resolveAudioSourceSnapshotUseCase,
                videoSourceDownloadPort,
                audioSourceDownloadPort,
                audioPackagingCoordinator,
                trackPackagePort,
                providers,
                retentionPolicy,
                failMediaVideoPackagingJobUseCase,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                hybridStorageProperties.publicHls().bucket(),
                policy,
                incrementalRenditionCoordinator,
                storageHealthGate
        );
    }
}
