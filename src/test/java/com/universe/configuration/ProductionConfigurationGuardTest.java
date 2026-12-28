package com.universe.configuration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.env.MockEnvironment;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("ProductionConfigurationGuard Fail-Closed Startup Validation Tests (PROD01C-FIX01)")
class ProductionConfigurationGuardTest {

    private static final String SYNTHETIC_SECRET_KEY = "KiemLaiSyntheticProdKey9f8e7d6c5b4a3210";
    private static final String SYNTHETIC_DB_URL =
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=VERIFY_IDENTITY&serverTimezone=UTC";

    @Test
    @DisplayName("No-op outside prod/production profiles even when production properties are absent")
    void noOpOutsideProductionProfiles() {
        MockEnvironment devEnv = new MockEnvironment().withProperty("app.base-url", "http://localhost:8080");
        assertThatCode(() -> ProductionConfigurationGuard.validate(devEnv)).doesNotThrowAnyException();

        MockEnvironment perfEnv = new MockEnvironment();
        perfEnv.setActiveProfiles("perf");
        assertThatCode(() -> ProductionConfigurationGuard.validate(perfEnv)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Valid synthetic prod configuration passes with STARTTLS or implicit SSL and harmless Hikari sizing")
    void validSyntheticProdPasses() {
        MockEnvironment starttlsEnv = validProdEnvironment("prod")
                .withProperty("spring.datasource.hikari.maximum-pool-size", "10")
                .withProperty("spring.datasource.hikari.minimum-idle", "2")
                .withProperty("spring.datasource.hikari.connection-timeout", "30000")
                .withProperty("spring.datasource.hikari.idle-timeout", "300000")
                .withProperty("spring.datasource.hikari.keepalive-time", "120000")
                .withProperty("spring.datasource.hikari.max-lifetime", "1200000");
        assertThatCode(() -> ProductionConfigurationGuard.validate(starttlsEnv)).doesNotThrowAnyException();

        MockEnvironment implicitSslEnv = validProdEnvironment("production")
                .withProperty("spring.mail.properties.mail.smtp.starttls.enable", "false")
                .withProperty("spring.mail.properties.mail.smtp.starttls.required", "false")
                .withProperty("spring.mail.properties.mail.smtp.ssl.enable", "true");
        assertThatCode(() -> ProductionConfigurationGuard.validate(implicitSslEnv)).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=DISABLED",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=PREFERRED",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=REQUIRED",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=VERIFY_CA",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?useSSL=true&verifyServerCertificate=true",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?fake_sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?connectionAttributes=sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=VERIFY_IDENTITY_EXTRA",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslmode=VERIFY_IDENTITY",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=VERIFY_IDENTITY&sslMode=DISABLED",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=VERIFY_IDENTITY&sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=VERIFY_IDENTITY&useSSL=false",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=VERIFY_IDENTITY&requireSSL=true",
            "jdbc:mysql://db.kiemlai.example.test:25060/kiemlai?sslMode=VERIFY_IDENTITY&verifyServerCertificate=false",
            "not-a-jdbc-url",
            "jdbc:postgresql://db.kiemlai.example.test:5432/kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql:///kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://db.kiemlai.example.test:25060/?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://db.kiemlai.example.test:25060?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://localhost:3306/kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://localhost.:3306/kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://127.0.0.1:3306/kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://127.0.0.2:3306/kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://[::1]:3306/kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://[0:0:0:0:0:0:0:1]:3306/kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://[::ffff:127.0.0.1]:3306/kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://db1.example.test:3306,db2.example.test:3306/kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql:loadbalance://db1.example.test:3306/kiemlai?sslMode=VERIFY_IDENTITY",
            "jdbc:mysql://address=(protocol=tcp)(host=db.example.test)(port=3306)/kiemlai?sslMode=VERIFY_IDENTITY"
    })
    @DisplayName("DEF-01: Rejects unsafe, spoofed, ambiguous, legacy, loopback, and unsupported JDBC URLs without leaking URL")
    void rejectsInvalidJdbcUrlsWithoutLeakingRawValue(String badJdbcUrl) {
        MockEnvironment env = validProdEnvironment("prod").withProperty("spring.datasource.url", badJdbcUrl);
        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(env))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.url")
                .hasMessageNotContaining("db.kiemlai.example.test")
                .hasMessageNotContaining(badJdbcUrl);
    }

    @Test
    @DisplayName("DEF-01: Rejects unsafe datasource and Flyway connection overrides")
    void rejectsUnsafeDatasourceAndFlywayOverrides() {
        for (String overrideKey : new String[]{
                "spring.datasource.hikari.jdbc-url",
                "spring.datasource.hikari.data-source-class-name",
                "spring.datasource.jndi-name",
                "spring.flyway.url",
                "spring.flyway.user",
                "spring.flyway.password"
        }) {
            String sentinelValue = "synthetic-secret-override-do-not-leak";
            MockEnvironment env = validProdEnvironment("prod").withProperty(overrideKey, sentinelValue);
            assertThatThrownBy(() -> ProductionConfigurationGuard.validate(env))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(overrideKey)
                    .hasMessageNotContaining(sentinelValue);
        }

        MockEnvironment dsPropsOverride = validProdEnvironment("prod")
                .withProperty("spring.datasource.hikari.data-source-properties.useSSL", "false");
        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(dsPropsOverride))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.datasource.hikari.data-source-properties");
    }

    @Test
    @DisplayName("DEF-02: Enforces complete Flyway and schema safety policy including empty ignore-migration-patterns")
    void enforcesFlywayAndSchemaSafetyPolicy() {
        MockEnvironment unsetIgnore = validProdEnvironment("prod");
        unsetIgnore.withProperty("spring.flyway.ignore-migration-patterns", "");
        MockEnvironment reallyUnset = new MockEnvironment();
        reallyUnset.setActiveProfiles("prod");
        validProdEnvironment("prod").getPropertySources().forEach(ps -> {
            if (ps instanceof org.springframework.core.env.EnumerablePropertySource<?> eps) {
                for (String name : eps.getPropertyNames()) {
                    if (!"spring.flyway.ignore-migration-patterns".equals(name)) {
                        reallyUnset.setProperty(name, String.valueOf(eps.getProperty(name)));
                    }
                }
            }
        });
        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(reallyUnset))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway.ignore-migration-patterns");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.flyway.ignore-migration-patterns", "*:future")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway.ignore-migration-patterns");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.flyway.enabled", "false")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway.enabled");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.flyway.baseline-on-migrate", "true")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway.baseline-on-migrate");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.flyway.clean-disabled", "false")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway.clean-disabled");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.flyway.validate-on-migrate", "false")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway.validate-on-migrate");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.flyway.out-of-order", "true")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway.out-of-order");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.flyway.target", "111")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.flyway.target");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.jpa.hibernate.ddl-auto", "update")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.jpa.hibernate.ddl-auto");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.sql.init.mode", "always")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.sql.init.mode");

        assertThatCode(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.sql.init.mode", "never")))
                .doesNotThrowAnyException();
        assertThatCode(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.sql.init.mode", "embedded")))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("DEF-03: Enforces strict proxy validation matching TrustedClientIpResolver and blocks forward-headers-strategy")
    void enforcesProxyConsistencyAndForwardHeadersStrategy() {
        for (String validList : new String[]{
                "10.0.0.1",
                "10.0.0.0/8",
                "fd00::1, fc00::/7",
                "192.0.2.10, 198.51.100.0/24"
        }) {
            MockEnvironment env = validProdEnvironment("prod")
                    .withProperty("identity.password-reset.proxy.trust-forwarded-headers", "true")
                    .withProperty("identity.password-reset.proxy.trusted-proxies", validList);
            assertThatCode(() -> ProductionConfigurationGuard.validate(env)).doesNotThrowAnyException();
        }

        for (String invalidList : new String[]{
                "",
                "   ",
                ",",
                "0.0.0.0/0",
                "::/0",
                "*",
                "not-an-ip",
                "10.0.0.0/33",
                "10.0.0.0/abc",
                "proxy.internal.example.test",
                "10.0.0.1, invalid-entry",
                "10.0.0.1,"
        }) {
            MockEnvironment env = validProdEnvironment("prod")
                    .withProperty("identity.password-reset.proxy.trust-forwarded-headers", "true")
                    .withProperty("identity.password-reset.proxy.trusted-proxies", invalidList);
            assertThatThrownBy(() -> ProductionConfigurationGuard.validate(env))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("identity.password-reset.proxy.trusted-proxies");
        }

        for (String strategy : new String[]{"native", "framework"}) {
            MockEnvironment env = validProdEnvironment("prod")
                    .withProperty("server.forward-headers-strategy", strategy);
            assertThatThrownBy(() -> ProductionConfigurationGuard.validate(env))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("server.forward-headers-strategy");
        }
    }

    @Test
    @DisplayName("DEF-04: Enforces cookies, error disclosure, SMTP TLS overrides, origin loopback aliases, and Remember-Me key hygiene")
    void enforcesRemainingSecuritySettings() {
        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("server.servlet.session.cookie.http-only", "false")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("server.servlet.session.cookie.http-only");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("server.servlet.session.cookie.same-site", "strict")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("server.servlet.session.cookie.same-site");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("server.servlet.session.cookie.same-site", "none")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("server.servlet.session.cookie.same-site");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("server.error.include-binding-errors", "always")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("server.error.include-binding-errors");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.mail.properties.mail.smtp.ssl.trust", "*")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.mail.properties.mail.smtp.ssl.trust");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.mail.properties.mail.smtp.ssl.socketFactory.class", "com.example.TrustAll")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.mail.properties.mail.smtp.ssl.socketFactory.class");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.mail.properties.mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.mail.properties.mail.smtp.socketFactory.class");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.mail.properties.mail.smtp.ssl.protocols", "TLSv1.1 TLSv1.2")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.mail.properties.mail.smtp.ssl.protocols");

        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("spring.mail.properties.mail.debug", "true")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("spring.mail.properties.mail.debug");

        String repeatedKey = "a".repeat(40);
        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                validProdEnvironment("prod").withProperty("security.remember-me.key", repeatedKey)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("security.remember-me.key")
                .hasMessageNotContaining(repeatedKey);

        for (String badOrigin : new String[]{
                "http://kiemlai.example.test",
                "https://localhost.",
                "https://[0:0:0:0:0:0:0:1]",
                "https://[::ffff:127.0.0.1]",
                "https://kiemlai.example.test:0",
                "https://user:pass@kiemlai.example.test",
                "https://kiemlai.example.test/subpath",
                "https://kiemlai.example.test?a=1",
                "https://kiemlai.example.test#frag"
        }) {
            assertThatThrownBy(() -> ProductionConfigurationGuard.validate(
                    validProdEnvironment("prod").withProperty("app.base-url", badOrigin)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("app.base-url")
                    .hasMessageNotContaining("pass");
        }
    }

    @Test
    @DisplayName("SpringApplication loads ProductionConfigurationGuard from spring.factories before context, DataSource, and Flyway sentinels")
    void springApplicationFailsBeforeContextDataSourceAndFlywaySentinels() {
        AtomicBoolean contextInitReached = new AtomicBoolean(false);
        SentinelConfig.reset();

        SpringApplication app = new SpringApplication(SentinelConfig.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setAdditionalProfiles("prod");
        app.addInitializers(ctx -> contextInitReached.set(true));
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("app.base-url", "http://localhost:8080");
        app.setDefaultProperties(props);

        assertThatThrownBy(app::run)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Production configuration guard failed closed")
                .hasMessageContaining("app.base-url");

        assertThat(contextInitReached).isFalse();
        assertThat(SentinelConfig.dataSourceReached).isFalse();
        assertThat(SentinelConfig.flywayReached).isFalse();
    }

    @Test
    @DisplayName("SpringApplication passes spring.factories guard with valid synthetic prod configuration")
    void springApplicationPassesWithValidSyntheticProdConfig() {
        AtomicBoolean contextInitReached = new AtomicBoolean(false);
        SentinelConfig.reset();

        SpringApplication app = new SpringApplication(SentinelConfig.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setAdditionalProfiles("prod");
        app.addInitializers(ctx -> contextInitReached.set(true));
        String[] args = validProdPropertiesMap().entrySet().stream()
                .map(e -> "--" + e.getKey() + "=" + e.getValue())
                .toArray(String[]::new);

        try (var ctx = app.run(args)) {
            assertThat(contextInitReached).isTrue();
            assertThat(SentinelConfig.dataSourceReached).isTrue();
            assertThat(SentinelConfig.flywayReached).isTrue();
            assertThat(ctx.isActive()).isTrue();
        }
    }

    @Test
    @DisplayName("Hikari network allowlist permits validated connectTimeout/socketTimeout/tcpKeepAlive and rejects unsafe properties")
    void hikariDataSourcePropertiesAllowlistEnforcesStrictBoundsAndBlocksTlsOverrides() {
        MockEnvironment validEnv = validProdEnvironment("prod");
        validEnv.setProperty("spring.datasource.hikari.data-source-properties.connectTimeout", "15000");
        validEnv.setProperty("spring.datasource.hikari.data-source-properties.socketTimeout", "60000");
        validEnv.setProperty("spring.datasource.hikari.data-source-properties.tcpKeepAlive", "true");
        assertThatCode(() -> ProductionConfigurationGuard.validate(validEnv)).doesNotThrowAnyException();

        MockEnvironment tlsBypassEnv = validProdEnvironment("prod");
        tlsBypassEnv.setProperty("spring.datasource.hikari.data-source-properties.useSSL", "false");
        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(tlsBypassEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("non-allowlisted property");

        MockEnvironment outOfRangeEnv = validProdEnvironment("prod");
        outOfRangeEnv.setProperty("spring.datasource.hikari.data-source-properties.socketTimeout", "0");
        assertThatThrownBy(() -> ProductionConfigurationGuard.validate(outOfRangeEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("between 1 and 300000 ms");
    }

    private static MockEnvironment validProdEnvironment(String profile) {
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles(profile);
        validProdPropertiesMap().forEach((k, v) -> env.setProperty(k, String.valueOf(v)));
        return env;
    }

    private static Map<String, Object> validProdPropertiesMap() {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("app.base-url", "https://kiemlai.example.test");
        props.put("server.servlet.session.cookie.secure", "true");
        props.put("server.servlet.session.cookie.http-only", "true");
        props.put("server.servlet.session.cookie.same-site", "lax");
        props.put("security.remember-me.secure-cookie", "true");
        props.put("security.remember-me.key", SYNTHETIC_SECRET_KEY);
        props.put("spring.flyway.enabled", "true");
        props.put("spring.flyway.baseline-on-migrate", "false");
        props.put("spring.flyway.clean-disabled", "true");
        props.put("spring.flyway.validate-on-migrate", "true");
        props.put("spring.flyway.out-of-order", "false");
        props.put("spring.flyway.ignore-migration-patterns", "");
        props.put("spring.jpa.hibernate.ddl-auto", "validate");
        props.put("spring.sql.init.mode", "never");
        props.put("server.error.include-stacktrace", "never");
        props.put("server.error.include-message", "never");
        props.put("server.error.include-binding-errors", "never");
        props.put("server.error.include-exception", "false");
        props.put("spring.datasource.url", SYNTHETIC_DB_URL);
        props.put("server.forward-headers-strategy", "none");
        props.put("identity.password-reset.proxy.trust-forwarded-headers", "false");
        props.put("spring.mail.properties.mail.smtp.ssl.checkserveridentity", "true");
        props.put("spring.mail.properties.mail.smtp.starttls.enable", "true");
        props.put("spring.mail.properties.mail.smtp.starttls.required", "true");
        props.put("spring.mail.properties.mail.smtp.ssl.enable", "false");
        return props;
    }

    @Configuration
    static class SentinelConfig {
        static final AtomicBoolean dataSourceReached = new AtomicBoolean(false);
        static final AtomicBoolean flywayReached = new AtomicBoolean(false);

        static void reset() {
            dataSourceReached.set(false);
            flywayReached.set(false);
        }

        @Bean
        String syntheticDataSourceSentinel() {
            dataSourceReached.set(true);
            return "synthetic-ds";
        }

        @Bean
        String syntheticFlywaySentinel() {
            flywayReached.set(true);
            return "synthetic-flyway";
        }
    }
}
