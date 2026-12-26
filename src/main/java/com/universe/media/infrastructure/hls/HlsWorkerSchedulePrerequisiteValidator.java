package com.universe.media.infrastructure.hls;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Fail-closed startup guard ensuring enabling {@code media.hls.worker.schedule.enabled=true}
 * cannot silently assemble or limp along when worker runtime, local packaging, or dual-bucket
 * HLS storage prerequisites are disabled.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.worker.schedule", name = "enabled", havingValue = "true")
public class HlsWorkerSchedulePrerequisiteValidator {

    @Autowired
    public HlsWorkerSchedulePrerequisiteValidator(
            @Value("${media.hls.worker.enabled:false}") boolean workerEnabled,
            @Value("${media.hls.packaging.enabled:false}") boolean packagingEnabled,
            @Value("${media.hls.hybrid.storage.enabled:false}") boolean hybridStorageEnabled
    ) {
        if (!workerEnabled || !packagingEnabled || !hybridStorageEnabled) {
            throw new IllegalStateException(
                    "media.hls.worker.schedule.enabled=true requires media.hls.worker.enabled=true "
                            + "(actual=" + workerEnabled + "), media.hls.packaging.enabled=true "
                            + "(actual=" + packagingEnabled + "), and media.hls.hybrid.storage.enabled=true "
                            + "(actual=" + hybridStorageEnabled + ")."
            );
        }
    }
}
