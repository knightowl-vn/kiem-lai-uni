package com.universe.media.infrastructure.hls;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Spring condition assembling the canonical immutable HLS worker core ONLY when
 * {@code media.hls.worker.enabled=true}, {@code media.hls.packaging.enabled=true}, and
 * {@code media.hls.hybrid.storage.enabled=true}.
 */
public class HybridHlsPackagingWorkerCoreCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment env = context.getEnvironment();
        return "true".equalsIgnoreCase(env.getProperty("media.hls.worker.enabled"))
                && "true".equalsIgnoreCase(env.getProperty("media.hls.packaging.enabled"))
                && "true".equalsIgnoreCase(env.getProperty("media.hls.hybrid.storage.enabled"));
    }
}
