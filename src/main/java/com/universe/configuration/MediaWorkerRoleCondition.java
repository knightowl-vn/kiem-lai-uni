package com.universe.configuration;

import com.universe.shared.runtime.KiemLaiRuntimeRole;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Matches strictly when the active runtime role is {@code MEDIA_WORKER}.
 */
public class MediaWorkerRoleCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        String raw = context.getEnvironment().getProperty("kiemlai.runtime.role", "LOCAL_DEV_INTEGRATED");
        try {
            return KiemLaiRuntimeRole.parseOrDefault(raw) == KiemLaiRuntimeRole.MEDIA_WORKER;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
