package com.universe.media.infrastructure.hls;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Spring condition assembling the Hybrid HLS lease processor ONLY when
 * {@code media.hls.hybrid.worker.enabled=true}, {@code media.hls.packaging.enabled=true},
 * {@code media.hls.hybrid.storage.enabled=true}, and legacy single-bucket R2 HLS storage
 * ({@code media.hls.storage.r2.enabled}) is NOT simultaneously active.
 */
public class HybridHlsPackagingWorkerCoreCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment env = context.getEnvironment();
        return "true".equalsIgnoreCase(env.getProperty("media.hls.hybrid.worker.enabled"))
                && "true".equalsIgnoreCase(env.getProperty("media.hls.packaging.enabled"))
                && "true".equalsIgnoreCase(env.getProperty("media.hls.hybrid.storage.enabled"))
                && !"true".equalsIgnoreCase(env.getProperty("media.hls.storage.r2.enabled"));
    }
}
