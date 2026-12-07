package com.universe.media.infrastructure.hls;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Fail-closed startup guard ensuring enabling {@code media.hls.hybrid.worker.enabled=true}
 * cannot silently assemble an incomplete Hybrid packaging context or coexist ambiguously
 * with legacy single-bucket R2 HLS storage ({@code media.hls.storage.r2.enabled=true}).
 */
@Component
@ConditionalOnProperty(prefix = "media.hls.hybrid.worker", name = "enabled", havingValue = "true")
public class HybridHlsWorkerPrerequisiteValidator {

    public HybridHlsWorkerPrerequisiteValidator(
            @Value("${media.hls.packaging.enabled:false}") boolean packagingEnabled,
            @Value("${media.hls.hybrid.storage.enabled:false}") boolean hybridStorageEnabled,
            @Value("${media.hls.storage.r2.enabled:false}") boolean legacyR2StorageEnabled
    ) {
        if (!packagingEnabled || !hybridStorageEnabled) {
            throw new IllegalStateException(
                    "media.hls.hybrid.worker.enabled=true requires BOTH media.hls.packaging.enabled=true "
                            + "(actual=" + packagingEnabled + ") and media.hls.hybrid.storage.enabled=true "
                            + "(actual=" + hybridStorageEnabled + ")."
            );
        }
        if (legacyR2StorageEnabled) {
            throw new IllegalStateException(
                    "media.hls.hybrid.worker.enabled=true cannot be combined with legacy "
                            + "media.hls.storage.r2.enabled=true in the same worker process; disable legacy "
                            + "R2 HLS storage to avoid ambiguous queue execution."
            );
        }
    }
}
