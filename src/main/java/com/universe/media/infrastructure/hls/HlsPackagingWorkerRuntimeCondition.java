package com.universe.media.infrastructure.hls;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Spring condition requiring explicit opt-in across worker, packaging, and either legacy R2
 * storage ({@code media.hls.storage.r2.enabled=true}) or Hybrid worker + dual-bucket storage
 * ({@code media.hls.hybrid.worker.enabled=true} and {@code media.hls.hybrid.storage.enabled=true})
 * — never both simultaneously.
 */
public class HlsPackagingWorkerRuntimeCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment env = context.getEnvironment();
        boolean workerEnabled = "true".equalsIgnoreCase(env.getProperty("media.hls.worker.enabled"));
        boolean packagingEnabled = "true".equalsIgnoreCase(env.getProperty("media.hls.packaging.enabled"));
        boolean legacyR2 = "true".equalsIgnoreCase(env.getProperty("media.hls.storage.r2.enabled"));
        boolean hybridWorker = "true".equalsIgnoreCase(env.getProperty("media.hls.hybrid.worker.enabled"));
        boolean hybridStorage = "true".equalsIgnoreCase(env.getProperty("media.hls.hybrid.storage.enabled"));
        boolean legacyMode = legacyR2 && !hybridWorker;
        boolean hybridMode = hybridWorker && hybridStorage && !legacyR2;
        return workerEnabled && packagingEnabled && (legacyMode || hybridMode);
    }
}
