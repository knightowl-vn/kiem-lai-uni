package com.universe.media.infrastructure.hls;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Spring condition requiring explicit opt-in across scheduler, worker, local packaging,
 * and dual-bucket HLS storage for the canonical immutable HLS worker.
 */
public class HlsPackagingWorkerScheduleCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment env = context.getEnvironment();
        boolean scheduleEnabled = "true".equalsIgnoreCase(env.getProperty("media.hls.worker.schedule.enabled"));
        boolean workerEnabled = "true".equalsIgnoreCase(env.getProperty("media.hls.worker.enabled"));
        boolean packagingEnabled = "true".equalsIgnoreCase(env.getProperty("media.hls.packaging.enabled"));
        boolean hybridStorage = "true".equalsIgnoreCase(env.getProperty("media.hls.hybrid.storage.enabled"));
        return scheduleEnabled && workerEnabled && packagingEnabled && hybridStorage;
    }
}
