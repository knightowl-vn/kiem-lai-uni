package com.universe.media.infrastructure.hls;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Spring condition requiring explicit opt-in across worker, local FFmpeg packaging, and
 * dual-bucket HLS storage for the canonical immutable HLS worker runtime.
 */
public class HlsPackagingWorkerRuntimeCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment env = context.getEnvironment();
        boolean workerEnabled = "true".equalsIgnoreCase(env.getProperty("media.hls.worker.enabled"));
        boolean packagingEnabled = "true".equalsIgnoreCase(env.getProperty("media.hls.packaging.enabled"));
        boolean hybridStorage = "true".equalsIgnoreCase(env.getProperty("media.hls.hybrid.storage.enabled"));
        return workerEnabled && packagingEnabled && hybridStorage;
    }
}
