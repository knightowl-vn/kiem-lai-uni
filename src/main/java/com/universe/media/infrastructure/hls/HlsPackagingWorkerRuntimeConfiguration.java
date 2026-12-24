package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedHlsPackagingLeaseProcessor;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsWorkerAdmissionPort;
import com.universe.media.application.hls.HlsWorkerIdentity;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.HlsWorkerSourceLocalityFilter;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.infrastructure.storage.r2hls.HybridR2HlsStorageProperties;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.shared.time.ClockPort;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Passive Spring wiring for the controlled run-once HLS worker runtime (MS-08 HLS-2B3B2).
 *
 * <p>Assembles beans ONLY when {@code media.hls.worker.enabled=true},
 * {@code media.hls.packaging.enabled=true}, and either legacy {@code media.hls.storage.r2.enabled=true}
 * or Hybrid {@code media.hls.hybrid.worker.enabled=true} + {@code media.hls.hybrid.storage.enabled=true}.
 * Schedules zero periodic pollers, registers no startup runners, and starts zero worker threads
 * until an explicit operator or caller invokes {@link RunOneHlsPackagingJobUseCase#runOnce()}.
 */
@Configuration
@Conditional(HlsPackagingWorkerRuntimeCondition.class)
public class HlsPackagingWorkerRuntimeConfiguration {

    @Bean
    public HlsWorkerAdmissionPort hlsWorkerAdmissionPort(
            HlsWorkerRuntimeProperties workerProperties,
            HlsSourceDownloadProperties sourceDownloadProperties,
            HlsPackagingProperties packagingProperties
    ) {
        if (workerProperties.maxConcurrentJobs() > packagingProperties.maxConcurrentEncodes()) {
            throw new IllegalStateException(
                    "media.hls.worker.max-concurrent-jobs (" + workerProperties.maxConcurrentJobs()
                            + ") cannot exceed media.hls.packaging.max-concurrent-encodes ("
                            + packagingProperties.maxConcurrentEncodes()
                            + ") because worker permits must be acquired before DB lease claim."
            );
        }
        return new LocalHlsWorkerAdmissionCoordinator(
                workerProperties,
                sourceDownloadProperties,
                packagingProperties
        );
    }

    @Bean
    public HlsWorkerRuntimePolicy hlsWorkerRuntimePolicy(
            HlsWorkerRuntimeProperties workerProperties,
            HlsPackagingProperties packagingProperties,
            ObjectProvider<R2HlsStorageProperties> legacyR2StoragePropertiesProvider,
            ObjectProvider<HybridR2HlsStorageProperties> hybridStoragePropertiesProvider,
            @Value("${media.hls.hybrid.worker.enabled:false}") boolean hybridWorkerEnabled,
            @Value("${media.hls.local-first.enabled:false}") boolean localFirstEnabled
    ) {
        String outputBucket;
        if (hybridWorkerEnabled) {
            HybridR2HlsStorageProperties hybridProps = hybridStoragePropertiesProvider.getIfAvailable();
            if (hybridProps == null) {
                throw new IllegalStateException(
                        "HybridR2HlsStorageProperties is required when media.hls.hybrid.worker.enabled=true."
                );
            }
            outputBucket = hybridProps.publicHls().bucket();
        } else {
            R2HlsStorageProperties legacyProps = legacyR2StoragePropertiesProvider.getIfAvailable();
            if (legacyProps == null) {
                throw new IllegalStateException(
                        "R2HlsStorageProperties is required when legacy HLS worker mode is active."
                );
            }
            outputBucket = legacyProps.bucket();
        }
        if (workerProperties.maxAttemptDuration().compareTo(packagingProperties.encodeTimeout()) < 0) {
            throw new IllegalStateException(
                    "media.hls.worker.max-attempt-duration (" + workerProperties.maxAttemptDuration()
                            + ") cannot be shorter than media.hls.packaging.encode-timeout ("
                            + packagingProperties.encodeTimeout() + ")."
            );
        }
        java.time.Duration maxEfficientEncodeTimeout = packagingProperties.efficientEncodeTimeout1Tier();
        if (packagingProperties.efficientEncodeTimeout2Tier().compareTo(maxEfficientEncodeTimeout) > 0) {
            maxEfficientEncodeTimeout = packagingProperties.efficientEncodeTimeout2Tier();
        }
        if (packagingProperties.efficientEncodeTimeout3Tier().compareTo(maxEfficientEncodeTimeout) > 0) {
            maxEfficientEncodeTimeout = packagingProperties.efficientEncodeTimeout3Tier();
        }
        if (workerProperties.efficientMaxAttemptDuration().compareTo(maxEfficientEncodeTimeout) < 0) {
            throw new IllegalStateException(
                    "media.hls.worker.efficient-max-attempt-duration (" + workerProperties.efficientMaxAttemptDuration()
                            + ") cannot be shorter than configured efficient encode timeout ("
                            + maxEfficientEncodeTimeout + ")."
            );
        }
        HlsWorkerSourceLocalityFilter sourceLocalityFilter =
                workerProperties.sourceLocalityMode().resolveFilter(localFirstEnabled);
        return new HlsWorkerRuntimePolicy(
                HlsWorkerIdentity.generateInstanceId(),
                workerProperties.maxConcurrentJobs(),
                workerProperties.leaseDuration(),
                workerProperties.heartbeatInterval(),
                HlsWorkerRuntimePolicy.recommendedSafetyMargin(
                        workerProperties.leaseDuration(),
                        workerProperties.heartbeatInterval()
                ),
                workerProperties.maxAttemptDuration(),
                workerProperties.shutdownGrace(),
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID,
                outputBucket,
                packagingProperties.defaultSegmentDurationSeconds(),
                hybridWorkerEnabled ? MediaVideoPackagingMode.HYBRID : MediaVideoPackagingMode.LEGACY,
                sourceLocalityFilter,
                workerProperties.efficientMaxAttemptDuration()
        );
    }

    @Bean(destroyMethod = "shutdown")
    public RunOneHlsPackagingJobUseCase runOneHlsPackagingJobUseCase(
            HlsWorkerAdmissionPort admissionPort,
            ClaimMediaVideoPackagingJobUseCase claimJobUseCase,
            HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase,
            ClaimedHlsPackagingLeaseProcessor leaseProcessor,
            HlsWorkerRuntimePolicy policy,
            ClockPort clockPort
    ) {
        return new RunOneHlsPackagingJobUseCase(
                admissionPort,
                claimJobUseCase,
                heartbeatUseCase,
                leaseProcessor,
                policy,
                clockPort
        );
    }
}
