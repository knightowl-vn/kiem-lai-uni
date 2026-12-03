package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HeartbeatMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.HlsWorkerAdmissionPort;
import com.universe.media.application.hls.HlsWorkerIdentity;
import com.universe.media.application.hls.HlsWorkerRuntimePolicy;
import com.universe.media.application.hls.ProcessClaimedHlsPackagingLeaseUseCase;
import com.universe.media.application.hls.RunOneHlsPackagingJobUseCase;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.infrastructure.storage.r2hls.R2HlsStorageProperties;
import com.universe.shared.time.ClockPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Passive Spring wiring for the controlled run-once HLS worker runtime (MS-08 HLS-2B3B2).
 *
 * <p>Assembles beans ONLY when {@code media.hls.worker.enabled=true},
 * {@code media.hls.packaging.enabled=true}, and {@code media.hls.storage.r2.enabled=true}.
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
            R2HlsStorageProperties r2HlsStorageProperties
    ) {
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
                r2HlsStorageProperties.bucket(),
                packagingProperties.defaultSegmentDurationSeconds()
        );
    }

    @Bean(destroyMethod = "shutdown")
    public RunOneHlsPackagingJobUseCase runOneHlsPackagingJobUseCase(
            HlsWorkerAdmissionPort admissionPort,
            ClaimMediaVideoPackagingJobUseCase claimJobUseCase,
            HeartbeatMediaVideoPackagingJobUseCase heartbeatUseCase,
            ProcessClaimedHlsPackagingLeaseUseCase processLeaseUseCase,
            HlsWorkerRuntimePolicy policy,
            ClockPort clockPort
    ) {
        return new RunOneHlsPackagingJobUseCase(
                admissionPort,
                claimJobUseCase,
                heartbeatUseCase,
                processLeaseUseCase,
                policy,
                clockPort
        );
    }
}
