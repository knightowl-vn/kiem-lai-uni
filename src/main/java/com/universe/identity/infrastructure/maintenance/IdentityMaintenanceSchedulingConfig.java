package com.universe.identity.infrastructure.maintenance;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Enables Spring task scheduling for Identity maintenance jobs only when
 * {@code identity.password-reset.token-cleanup.schedule.enabled=true}.
 *
 * <p>Disabled by default until explicitly authorized for a target database environment.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(
        name = "identity.password-reset.token-cleanup.schedule.enabled",
        havingValue = "true"
)
public class IdentityMaintenanceSchedulingConfig {
}
