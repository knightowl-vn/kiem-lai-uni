package com.universe.configuration;

import com.universe.shared.runtime.KiemLaiRuntimeRole;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Matches whenever the active runtime role is NOT {@code MEDIA_WORKER}
 * (i.e., matches {@code LOCAL_DEV_INTEGRATED} and {@code WEB_ONLY}).
 */
public class NotMediaWorkerRoleCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        String raw = context.getEnvironment().getProperty("kiemlai.runtime.role", "LOCAL_DEV_INTEGRATED");
        try {
            return KiemLaiRuntimeRole.parseOrDefault(raw) != KiemLaiRuntimeRole.MEDIA_WORKER;
        } catch (IllegalArgumentException ex) {
            return true;
        }
    }
}
