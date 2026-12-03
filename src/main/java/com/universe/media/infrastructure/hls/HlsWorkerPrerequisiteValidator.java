package com.universe.media.infrastructure.hls;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Fail-closed startup guard ensuring enabling {@code media.hls.worker.enabled=true} cannot silently
 * assemble a partial worker context when local packaging or R2 HLS storage prerequisites are disabled
 * (MS-08 HLS-2B3B2).
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.worker", name = "enabled", havingValue = "true")
public class HlsWorkerPrerequisiteValidator {

    public HlsWorkerPrerequisiteValidator(
            @Value("${media.hls.packaging.enabled:false}") boolean packagingEnabled,
            @Value("${media.hls.storage.r2.enabled:false}") boolean r2StorageEnabled
    ) {
        if (!packagingEnabled || !r2StorageEnabled) {
            throw new IllegalStateException(
                    "media.hls.worker.enabled=true requires BOTH media.hls.packaging.enabled=true "
                            + "(actual=" + packagingEnabled + ") and media.hls.storage.r2.enabled=true "
                            + "(actual=" + r2StorageEnabled + ")."
            );
        }
    }
}
