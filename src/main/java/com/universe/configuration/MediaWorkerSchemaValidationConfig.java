package com.universe.configuration;

import org.hibernate.cfg.SchemaToolingSettings;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Registers {@link MediaWorkerSchemaFilterProvider} strictly when {@code kiemlai.runtime.role=MEDIA_WORKER}.
 *
 * <p>{@code WEB_ONLY} and {@code LOCAL_DEV_INTEGRATED} do not activate this configuration and
 * continue validating the complete monolith schema.
 */
@Configuration
@Conditional(MediaWorkerRoleCondition.class)
public class MediaWorkerSchemaValidationConfig {

    @Bean
    public HibernatePropertiesCustomizer mediaWorkerSchemaFilterPropertiesCustomizer() {
        return hibernateProperties -> hibernateProperties.putIfAbsent(
                SchemaToolingSettings.HBM2DDL_FILTER_PROVIDER,
                MediaWorkerSchemaFilterProvider.class.getName()
        );
    }
}
