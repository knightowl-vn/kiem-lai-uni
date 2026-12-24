package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.CompleteVerifiedHybridHlsPackagingJobUseCase;
import com.universe.media.application.hls.FailMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsPackagingArtifactLimits;
import com.universe.media.application.hls.HybridHlsPackagingCoordinator;
import com.universe.media.application.hls.IncrementalHlsRenditionCoordinator;
import com.universe.media.application.hls.MediaAudioSourceDownloadPort;
import com.universe.media.application.hls.MediaVideoSourceDownloadPort;
import com.universe.media.application.hls.ProcessClaimedHybridHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.ResolveMediaAudioSourceSnapshotUseCase;
import com.universe.media.application.hls.ResolveMediaVideoSourceSnapshotUseCase;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.contracts.interfaces.MediaHlsAudioTrackTargetProvider;
import com.universe.media.infrastructure.storage.r2hls.HybridR2HlsStorageProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * Passive Spring configuration registering {@link ProcessClaimedHybridHlsPackagingLeaseUseCase}
 * only when Hybrid worker, local FFmpeg packaging, and dual-bucket Hybrid R2 storage are all
 * explicitly enabled. Schedules zero background work on startup.
 */
@Configuration
@Conditional(HybridHlsPackagingWorkerCoreCondition.class)
public class HybridHlsPackagingWorkerConfiguration {

    @Bean
    public ProcessClaimedHybridHlsPackagingLeaseUseCase processClaimedHybridHlsPackagingLeaseUseCase(
            ResolveMediaVideoSourceSnapshotUseCase resolveVideoSourceSnapshotUseCase,
            ResolveMediaAudioSourceSnapshotUseCase resolveAudioSourceSnapshotUseCase,
            MediaVideoSourceDownloadPort videoSourceDownloadPort,
            MediaAudioSourceDownloadPort audioSourceDownloadPort,
            HybridHlsPackagingCoordinator hybridPackagingCoordinator,
            MediaHlsTrackPackagePort trackPackagePort,
            ObjectProvider<MediaHlsAudioTrackTargetProvider> audioTrackTargetProviders,
            CompleteVerifiedHybridHlsPackagingJobUseCase completeHybridJobUseCase,
            FailMediaVideoPackagingJobUseCase failMediaVideoPackagingJobUseCase,
            HybridR2HlsStorageProperties hybridStorageProperties,
            ObjectProvider<IncrementalHlsRenditionCoordinator> incrementalRenditionCoordinatorProvider,
            @Value("${media.hls.incremental-renditions.enabled:false}") boolean incrementalRenditionsEnabled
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
                hybridPackagingCoordinator,
                trackPackagePort,
                providers,
                completeHybridJobUseCase,
                failMediaVideoPackagingJobUseCase,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                hybridStorageProperties.publicHls().bucket(),
                policy,
                incrementalRenditionCoordinatorProvider.getIfAvailable(),
                incrementalRenditionsEnabled
        );
    }
}
