package com.universe.media.infrastructure.hls;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Fail-closed startup guard ensuring enabling {@code media.hls.worker.enabled=true} cannot silently
 * assemble a partial worker context when local packaging or R2 HLS storage prerequisites are disabled
 * (MS-08 HLS-2B3B2 / Hybrid runtime integration).
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.worker", name = "enabled", havingValue = "true")
public class HlsWorkerPrerequisiteValidator {

    public HlsWorkerPrerequisiteValidator(
            boolean packagingEnabled,
            boolean r2StorageEnabled
    ) {
        this(packagingEnabled, r2StorageEnabled, false, false);
    }

    @Autowired
    public HlsWorkerPrerequisiteValidator(
            @Value("${media.hls.packaging.enabled:false}") boolean packagingEnabled,
            @Value("${media.hls.storage.r2.enabled:false}") boolean r2StorageEnabled,
            @Value("${media.hls.hybrid.worker.enabled:false}") boolean hybridWorkerEnabled,
            @Value("${media.hls.hybrid.storage.enabled:false}") boolean hybridStorageEnabled
    ) {
        if (hybridWorkerEnabled) {
            if (!packagingEnabled || !hybridStorageEnabled) {
                throw new IllegalStateException(
                        "media.hls.worker.enabled=true with media.hls.hybrid.worker.enabled=true requires BOTH "
                                + "media.hls.packaging.enabled=true (actual=" + packagingEnabled
                                + ") and media.hls.hybrid.storage.enabled=true (actual=" + hybridStorageEnabled + ")."
                );
            }
            if (r2StorageEnabled) {
                throw new IllegalStateException(
                        "media.hls.worker.enabled=true cannot activate both legacy media.hls.storage.r2.enabled=true "
                                + "and media.hls.hybrid.worker.enabled=true simultaneously."
                );
            }
            return;
        }
        if (!packagingEnabled || !r2StorageEnabled) {
            throw new IllegalStateException(
                    "media.hls.worker.enabled=true requires BOTH media.hls.packaging.enabled=true "
                            + "(actual=" + packagingEnabled + ") and media.hls.storage.r2.enabled=true "
                            + "(actual=" + r2StorageEnabled + ")."
            );
        }
    }
}
