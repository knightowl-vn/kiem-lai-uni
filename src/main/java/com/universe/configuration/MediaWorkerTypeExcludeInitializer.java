package com.universe.configuration;

import com.universe.shared.runtime.KiemLaiRuntimeRole;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Registers {@link MediaWorkerTypeExcludeFilter} before component scanning strictly when
 * {@code kiemlai.runtime.role=MEDIA_WORKER} (DEF-12). Complete no-op for {@code WEB_ONLY}
 * and {@code LOCAL_DEV_INTEGRATED}.
 */
public class MediaWorkerTypeExcludeInitializer
        implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    @Override
    public void initialize(ConfigurableApplicationContext applicationContext) {
        String rawRole = applicationContext.getEnvironment().getProperty("kiemlai.runtime.role", "LOCAL_DEV_INTEGRATED");
        KiemLaiRuntimeRole role;
        try {
            role = KiemLaiRuntimeRole.parseOrDefault(rawRole);
        } catch (IllegalArgumentException ex) {
            return;
        }
        if (role == KiemLaiRuntimeRole.MEDIA_WORKER) {
            applicationContext.getBeanFactory().registerSingleton(
                    "mediaWorkerTypeExcludeFilter",
                    new MediaWorkerTypeExcludeFilter()
            );
        }
    }
}
