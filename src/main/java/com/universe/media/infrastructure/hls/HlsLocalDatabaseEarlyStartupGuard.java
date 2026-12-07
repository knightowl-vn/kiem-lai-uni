package com.universe.media.infrastructure.hls;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Early Spring {@link BeanFactoryPostProcessor} executing at {@link Ordered#HIGHEST_PRECEDENCE}
 * strictly BEFORE {@code DataSource}, {@code HikariDataSource}, {@code Flyway}, or JPA
 * {@code EntityManagerFactory} beans can be instantiated.
 *
 * <p>Addresses CONS-03: an {@code InitializingBean} alone cannot guarantee that datasource
 * connections or Flyway auto-migrations do not initialize earlier in the Spring lifecycle.
 * When {@code media.hls.worker.require-local-database=true} (on either the headless worker
 * or the local isolated web process), this guard aborts context startup before any DB socket
 * or Flyway migration can execute against a non-loopback target.
 *
 * <p>No-op by default when both {@code media.hls.worker.require-local-database} and
 * {@code media.hls.worker.enabled} are {@code false}.
 */
@Component
public class HlsLocalDatabaseEarlyStartupGuard implements BeanFactoryPostProcessor, PriorityOrdered, EnvironmentAware {

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        if (environment == null) {
            return;
        }
        boolean requireLocalDatabase = Boolean.parseBoolean(
                environment.getProperty("media.hls.worker.require-local-database", "false")
        );
        if (requireLocalDatabase) {
            String datasourceUrl = environment.getProperty("spring.datasource.url", "");
            HlsWorkerStartupPreflightValidator.validateLoopbackDatabaseTarget("spring.datasource.url", datasourceUrl);

            String flywayUrl = environment.getProperty("spring.flyway.url", "");
            if (flywayUrl != null && !flywayUrl.isBlank()) {
                HlsWorkerStartupPreflightValidator.validateLoopbackDatabaseTarget("spring.flyway.url", flywayUrl);
            }
        }

        boolean workerEnabled = Boolean.parseBoolean(
                environment.getProperty("media.hls.worker.enabled", "false")
        );
        if (workerEnabled) {
            boolean packagingEnabled = Boolean.parseBoolean(
                    environment.getProperty("media.hls.packaging.enabled", "false")
            );
            boolean hybridWorkerEnabled = Boolean.parseBoolean(
                    environment.getProperty("media.hls.hybrid.worker.enabled", "false")
            );
            boolean hybridStorageEnabled = Boolean.parseBoolean(
                    environment.getProperty("media.hls.hybrid.storage.enabled", "false")
            );
            boolean legacyR2StorageEnabled = Boolean.parseBoolean(
                    environment.getProperty("media.hls.storage.r2.enabled", "false")
            );
            if (!packagingEnabled) {
                throw new IllegalStateException(
                        "HLS worker preflight failed: media.hls.packaging.enabled must be true when media.hls.worker.enabled=true."
                );
            }
            if (hybridWorkerEnabled && !hybridStorageEnabled) {
                throw new IllegalStateException(
                        "HLS worker preflight failed: media.hls.hybrid.storage.enabled must be true when media.hls.hybrid.worker.enabled=true."
                );
            }
            if (!hybridWorkerEnabled && !legacyR2StorageEnabled) {
                throw new IllegalStateException(
                        "HLS worker preflight failed: media.hls.storage.r2.enabled must be true for LEGACY worker mode."
                );
            }
        }
    }
}
