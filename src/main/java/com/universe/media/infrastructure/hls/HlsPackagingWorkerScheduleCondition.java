package com.universe.media.infrastructure.hls;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Spring condition requiring all four explicit opt-in flags before assembling controlled
 * HLS worker scheduling: {@code media.hls.worker.schedule.enabled=true},
 * {@code media.hls.worker.enabled=true}, {@code media.hls.packaging.enabled=true},
 * and {@code media.hls.storage.r2.enabled=true} (MS-08 HLS-2B3C1).
 */
public class HlsPackagingWorkerScheduleCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment env = context.getEnvironment();
        return "true".equalsIgnoreCase(env.getProperty("media.hls.worker.schedule.enabled"))
                && "true".equalsIgnoreCase(env.getProperty("media.hls.worker.enabled"))
                && "true".equalsIgnoreCase(env.getProperty("media.hls.packaging.enabled"))
                && "true".equalsIgnoreCase(env.getProperty("media.hls.storage.r2.enabled"));
    }
}
