package com.universe.media.infrastructure.hls;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Fail-closed startup guard ensuring enabling {@code media.hls.worker.enabled=true} cannot silently
 * assemble a partial worker context when local packaging or dual-bucket R2 HLS storage prerequisites
 * are disabled.
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.worker", name = "enabled", havingValue = "true")
public class HlsWorkerPrerequisiteValidator {

    @Autowired
    public HlsWorkerPrerequisiteValidator(
            @Value("${media.hls.packaging.enabled:false}") boolean packagingEnabled,
            @Value("${media.hls.hybrid.storage.enabled:false}") boolean hybridStorageEnabled
    ) {
        if (!packagingEnabled || !hybridStorageEnabled) {
            throw new IllegalStateException(
                    "media.hls.worker.enabled=true requires BOTH media.hls.packaging.enabled=true "
                            + "(actual=" + packagingEnabled + ") and media.hls.hybrid.storage.enabled=true "
                            + "(actual=" + hybridStorageEnabled + ")."
            );
        }
    }
}
