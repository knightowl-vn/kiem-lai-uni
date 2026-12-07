package com.universe.media.infrastructure.hls;

import com.universe.configuration.SecurityBeanConfig;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class HlsWorkerOperationalReadinessTest {

    @Test
    void securityBeanConfigLoadsCleanlyInNonWebWorkerContextWithoutHttpSecurityOrRememberMeKey() {
        ApplicationContextRunner nonWebRunner = new ApplicationContextRunner()
                .withBean(AccountStatusFilter.class, () -> mock(AccountStatusFilter.class))
                .withUserConfiguration(SecurityBeanConfig.class);

        nonWebRunner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(PasswordEncoder.class);
            assertThat(context).doesNotHaveBean(SecurityFilterChain.class);
        });
    }

    @Test
    void preflightRejectsRemoteOrAivenDatabaseWhenLocalDatabaseGuardIsEnabledWithoutLeakingSecrets() {
        String remoteJdbc = "jdbc:mysql://user:SUPER_SECRET_PASS@mysql-prod.aivencloud.com:25060/kiemlai_prod?sslMode=REQUIRED&password=TOP_SECRET_QUERY";
        HlsWorkerStartupPreflightValidator validator = new HlsWorkerStartupPreflightValidator(
                true, true, false, true, true, true, remoteJdbc, "none"
        );

        assertThatThrownBy(validator::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mysql-prod.aivencloud.com:25060/kiemlai_prod")
                .hasMessageContaining("require-local-database=true")
                .hasMessageNotContaining("SUPER_SECRET_PASS")
                .hasMessageNotContaining("TOP_SECRET_QUERY");
    }

    @Test
    void preflightAcceptsIsolatedLoopbackDatabaseAndReturnsSanitizedReport() {
        String localJdbc = "jdbc:mysql://127.0.0.1:3306/kiemlai_local_acceptance?useSSL=false&allowPublicKeyRetrieval=true";
        HlsWorkerStartupPreflightValidator validator = new HlsWorkerStartupPreflightValidator(
                true, true, false, true, true, true, localJdbc, "none"
        );

        validator.afterPropertiesSet();
        var report = validator.getLastReport();
        assertThat(report).isNotNull();
        assertThat(report.mode()).isEqualTo("HYBRID");
        assertThat(report.webApplicationType()).isEqualTo("none");
        assertThat(report.sanitizedDbTarget()).isEqualTo("127.0.0.1:3306/kiemlai_local_acceptance");
        assertThat(report.scheduleEnabled()).isTrue();
        assertThat(report.localDatabaseGuardEnabled()).isTrue();
    }

    @Test
    void preflightFailsClosedWhenWorkerPrerequisitesAreIncomplete() {
        HlsWorkerStartupPreflightValidator missingStorage = new HlsWorkerStartupPreflightValidator(
                true, false, false, true, false, false, "jdbc:mysql://127.0.0.1:3306/test", "none"
        );
        assertThatThrownBy(missingStorage::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("media.hls.hybrid.storage.enabled");

        HlsWorkerStartupPreflightValidator missingPackaging = new HlsWorkerStartupPreflightValidator(
                true, true, false, false, false, false, "jdbc:mysql://127.0.0.1:3306/test", "none"
        );
        assertThatThrownBy(missingPackaging::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("media.hls.packaging.enabled");
    }

    @Test
    void preflightBeanRemainsDormantByDefaultWhenWorkerIsDisabled() {
        new ApplicationContextRunner()
                .withUserConfiguration(HlsWorkerStartupPreflightValidator.class, HlsLocalDatabaseEarlyStartupGuard.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(HlsWorkerStartupPreflightValidator.class);
                });
    }

    @Test
    void earlyStartupGuardAbortsBeforeDatasourceOrFlywayCanInstantiateWhenTargetIsNonLocal() {
        java.util.concurrent.atomic.AtomicBoolean datasourceCreated = new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean flywayCreated = new java.util.concurrent.atomic.AtomicBoolean(false);

        // 1. Remote Aiven spring.datasource.url aborted BEFORE DataSource or Flyway instantiation (even on web process)
        new ApplicationContextRunner()
                .withUserConfiguration(HlsLocalDatabaseEarlyStartupGuard.class)
                .withBean("sentinelDataSource", Object.class, () -> {
                    datasourceCreated.set(true);
                    return new Object();
                })
                .withBean("sentinelFlyway", Object.class, () -> {
                    flywayCreated.set(true);
                    return new Object();
                })
                .withPropertyValues(
                        "media.hls.worker.require-local-database=true",
                        "spring.datasource.url=jdbc:mysql://avnadmin:SUPER_SECRET@mysql-prod.aivencloud.com:25060/defaultdb?ssl-mode=REQUIRED"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("mysql-prod.aivencloud.com:25060/defaultdb")
                            .hasMessageNotContaining("SUPER_SECRET");
                    assertThat(datasourceCreated.get()).isFalse();
                    assertThat(flywayCreated.get()).isFalse();
                });

        // 2. Loopback datasource URL + remote spring.flyway.url ALSO aborted BEFORE DataSource or Flyway instantiation
        new ApplicationContextRunner()
                .withUserConfiguration(HlsLocalDatabaseEarlyStartupGuard.class)
                .withBean("sentinelDataSource", Object.class, () -> {
                    datasourceCreated.set(true);
                    return new Object();
                })
                .withBean("sentinelFlyway", Object.class, () -> {
                    flywayCreated.set(true);
                    return new Object();
                })
                .withPropertyValues(
                        "media.hls.worker.require-local-database=true",
                        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/kiemlai_local_hls",
                        "spring.flyway.url=jdbc:mysql://mysql-prod.aivencloud.com:25060/defaultdb"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("spring.flyway.url")
                            .hasMessageContaining("mysql-prod.aivencloud.com:25060/defaultdb");
                    assertThat(datasourceCreated.get()).isFalse();
                    assertThat(flywayCreated.get()).isFalse();
                });

        // 3. Loopback datasource + loopback flyway URLs permit clean startup
        new ApplicationContextRunner()
                .withUserConfiguration(HlsLocalDatabaseEarlyStartupGuard.class)
                .withBean("sentinelDataSource", Object.class, () -> {
                    datasourceCreated.set(true);
                    return new Object();
                })
                .withPropertyValues(
                        "media.hls.worker.require-local-database=true",
                        "spring.datasource.url=jdbc:mysql://127.0.0.1:3306/kiemlai_local_hls",
                        "spring.flyway.url=jdbc:mysql://127.0.0.1:3306/kiemlai_local_hls"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(datasourceCreated.get()).isTrue();
                });
    }
}
