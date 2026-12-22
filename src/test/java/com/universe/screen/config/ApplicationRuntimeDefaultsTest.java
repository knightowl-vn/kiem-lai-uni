package com.universe.screen.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies safe production-oriented runtime defaults in {@code application.properties}
 * (MS08-RELEASE-SAFETY-FIX01 / AUD-01) while confirming explicit developer overrides remain supported.
 */
@DisplayName("Application Runtime Defaults (AUD-01)")
class ApplicationRuntimeDefaultsTest {

    @Test
    @DisplayName("Safe defaults disable mail debugging, verbose SQL logging, stack-trace disclosure, bound SMTP timeouts, and enable Thymeleaf template caching")
    void shouldUseSafeProductionDefaultsWithoutEnvironmentOverrides() throws IOException {
        StandardEnvironment env = isolatedEnvironment();
        env.getPropertySources().addLast(new ResourcePropertySource(new ClassPathResource("application.properties")));
        // Simulate spring-boot-devtools addLast unsafe local defaults to prove application.properties overrides them
        env.getPropertySources().addLast(new MapPropertySource("devtoolsDefaults", Map.of(
                "server.error.include-stacktrace", "always",
                "server.error.include-message", "always",
                "server.error.include-binding-errors", "always",
                "server.error.include-exception", "true"
        )));

        assertThat(env.getProperty("spring.mail.properties.mail.debug")).isEqualTo("false");
        assertThat(env.getProperty("logging.level.org.springframework.mail")).isEqualTo("INFO");
        assertThat(env.getProperty("logging.level.com.sun.mail")).isEqualTo("INFO");
        assertThat(env.getProperty("logging.level.org.eclipse.angus.mail")).isEqualTo("INFO");
        assertThat(env.getProperty("spring.mail.properties.mail.smtp.ssl.enable")).isEqualTo("false");
        assertThat(env.getProperty("spring.mail.properties.mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
        assertThat(env.getProperty("spring.mail.properties.mail.smtp.ssl.protocols")).isEqualTo("TLSv1.2 TLSv1.3");
        assertThat(env.getProperty("spring.mail.properties.mail.smtp.ssl.trust")).isNull();
        assertThat(env.getProperty("identity.password-reset.mail.health.failure-window-seconds")).isEqualTo("300");
        assertThat(env.getProperty("identity.password-reset.proxy.trust-forwarded-headers")).isEqualTo("false");
        assertThat(env.getProperty("identity.password-reset.proxy.trusted-proxies")).isEqualTo("");
        assertThat(env.getProperty("identity.password-reset.token-cleanup.schedule.enabled")).isEqualTo("false");
        assertThat(env.getProperty("identity.password-reset.token-cleanup.schedule.cron")).isEqualTo("0 15 4 * * *");
        assertThat(env.getProperty("identity.password-reset.token-cleanup.schedule.zone")).isEqualTo("Asia/Ho_Chi_Minh");
        assertThat(env.getProperty("identity.password-reset.token-cleanup.retention-hours")).isEqualTo("24");
        assertThat(env.getProperty("identity.password-reset.token-cleanup.batch-size")).isEqualTo("100");
        assertThat(env.getProperty("identity.password-reset.token-cleanup.max-batches-per-run")).isEqualTo("10");
        assertThat(env.getProperty("server.forward-headers-strategy")).isEqualTo("none");
        assertThat(env.getProperty("spring.mail.properties.mail.smtp.connectiontimeout")).isEqualTo("5000");
        assertThat(env.getProperty("spring.mail.properties.mail.smtp.timeout")).isEqualTo("10000");
        assertThat(env.getProperty("spring.mail.properties.mail.smtp.writetimeout")).isEqualTo("10000");
        assertThat(env.getProperty("server.error.include-stacktrace")).isEqualTo("never");
        assertThat(env.getProperty("server.error.include-message")).isEqualTo("never");
        assertThat(env.getProperty("server.error.include-binding-errors")).isEqualTo("never");
        assertThat(env.getProperty("server.error.include-exception")).isEqualTo("false");
        assertThat(env.getProperty("spring.jpa.show-sql")).isEqualTo("false");
        assertThat(env.getProperty("spring.jpa.properties.hibernate.format_sql")).isEqualTo("false");
        assertThat(env.getProperty("spring.thymeleaf.cache")).isEqualTo("true");
    }

    @Test
    @DisplayName("Explicit developer environment overrides remain supported for debugging, timeouts, error details, and local template reload")
    void shouldAllowExplicitEnvironmentOverrides() throws IOException {
        StandardEnvironment env = isolatedEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("devOverrides", Map.ofEntries(
                Map.entry("SPRING_MAIL_DEBUG", "true"),
                Map.entry("LOGGING_LEVEL_SPRING_MAIL", "DEBUG"),
                Map.entry("LOGGING_LEVEL_SUN_MAIL", "DEBUG"),
                Map.entry("LOGGING_LEVEL_ANGUS_MAIL", "DEBUG"),
                Map.entry("SPRING_MAIL_CONNECTION_TIMEOUT_MS", "3000"),
                Map.entry("SPRING_MAIL_READ_TIMEOUT_MS", "7000"),
                Map.entry("SPRING_MAIL_WRITE_TIMEOUT_MS", "7000"),
                Map.entry("SERVER_ERROR_INCLUDE_STACKTRACE", "on_param"),
                Map.entry("SERVER_ERROR_INCLUDE_MESSAGE", "always"),
                Map.entry("SERVER_ERROR_INCLUDE_BINDING_ERRORS", "always"),
                Map.entry("SERVER_ERROR_INCLUDE_EXCEPTION", "true"),
                Map.entry("SPRING_JPA_SHOW_SQL", "true"),
                Map.entry("SPRING_JPA_FORMAT_SQL", "true"),
                Map.entry("SPRING_THYMELEAF_CACHE", "false"),
                Map.entry("IDENTITY_PASSWORD_RESET_TOKEN_CLEANUP_ENABLED", "true"),
                Map.entry("IDENTITY_PASSWORD_RESET_TOKEN_CLEANUP_RETENTION_HOURS", "48"),
                Map.entry("IDENTITY_PASSWORD_RESET_TOKEN_CLEANUP_BATCH_SIZE", "50"),
                Map.entry("IDENTITY_PASSWORD_RESET_TOKEN_CLEANUP_MAX_BATCHES_PER_RUN", "5")
        )));
        env.getPropertySources().addLast(new ResourcePropertySource(new ClassPathResource("application.properties")));

        assertThat(env.getProperty("spring.mail.properties.mail.debug")).isEqualTo("true");
        assertThat(env.getProperty("logging.level.org.springframework.mail")).isEqualTo("DEBUG");
        assertThat(env.getProperty("logging.level.com.sun.mail")).isEqualTo("DEBUG");
        assertThat(env.getProperty("logging.level.org.eclipse.angus.mail")).isEqualTo("DEBUG");
        assertThat(env.getProperty("spring.mail.properties.mail.smtp.connectiontimeout")).isEqualTo("3000");
        assertThat(env.getProperty("spring.mail.properties.mail.smtp.timeout")).isEqualTo("7000");
        assertThat(env.getProperty("spring.mail.properties.mail.smtp.writetimeout")).isEqualTo("7000");
        assertThat(env.getProperty("server.error.include-stacktrace")).isEqualTo("on_param");
        assertThat(env.getProperty("server.error.include-message")).isEqualTo("always");
        assertThat(env.getProperty("server.error.include-binding-errors")).isEqualTo("always");
        assertThat(env.getProperty("server.error.include-exception")).isEqualTo("true");
        assertThat(env.getProperty("spring.jpa.show-sql")).isEqualTo("true");
        assertThat(env.getProperty("spring.jpa.properties.hibernate.format_sql")).isEqualTo("true");
        assertThat(env.getProperty("spring.thymeleaf.cache")).isEqualTo("false");
        assertThat(env.getProperty("identity.password-reset.token-cleanup.schedule.enabled")).isEqualTo("true");
        assertThat(env.getProperty("identity.password-reset.token-cleanup.retention-hours")).isEqualTo("48");
        assertThat(env.getProperty("identity.password-reset.token-cleanup.batch-size")).isEqualTo("50");
        assertThat(env.getProperty("identity.password-reset.token-cleanup.max-batches-per-run")).isEqualTo("5");
    }

    private static StandardEnvironment isolatedEnvironment() {
        return new StandardEnvironment() {
            @Override
            protected void customizePropertySources(MutablePropertySources propertySources) {
                // Intentionally empty so host OS environment variables do not mask default fallback verification.
            }
        };
    }
}
