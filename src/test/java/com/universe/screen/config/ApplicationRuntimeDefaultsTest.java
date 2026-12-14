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
    @DisplayName("Safe defaults disable mail debugging, verbose SQL logging, and enable Thymeleaf template caching")
    void shouldUseSafeProductionDefaultsWithoutEnvironmentOverrides() throws IOException {
        StandardEnvironment env = isolatedEnvironment();
        env.getPropertySources().addLast(new ResourcePropertySource(new ClassPathResource("application.properties")));

        assertThat(env.getProperty("spring.mail.properties.mail.debug")).isEqualTo("false");
        assertThat(env.getProperty("logging.level.org.springframework.mail")).isEqualTo("INFO");
        assertThat(env.getProperty("logging.level.com.sun.mail")).isEqualTo("INFO");
        assertThat(env.getProperty("spring.jpa.show-sql")).isEqualTo("false");
        assertThat(env.getProperty("spring.jpa.properties.hibernate.format_sql")).isEqualTo("false");
        assertThat(env.getProperty("spring.thymeleaf.cache")).isEqualTo("true");
    }

    @Test
    @DisplayName("Explicit developer environment overrides remain supported for debugging and local template reload")
    void shouldAllowExplicitEnvironmentOverrides() throws IOException {
        StandardEnvironment env = isolatedEnvironment();
        env.getPropertySources().addFirst(new MapPropertySource("devOverrides", Map.of(
                "SPRING_MAIL_DEBUG", "true",
                "LOGGING_LEVEL_SPRING_MAIL", "DEBUG",
                "LOGGING_LEVEL_SUN_MAIL", "DEBUG",
                "SPRING_JPA_SHOW_SQL", "true",
                "SPRING_JPA_FORMAT_SQL", "true",
                "SPRING_THYMELEAF_CACHE", "false"
        )));
        env.getPropertySources().addLast(new ResourcePropertySource(new ClassPathResource("application.properties")));

        assertThat(env.getProperty("spring.mail.properties.mail.debug")).isEqualTo("true");
        assertThat(env.getProperty("logging.level.org.springframework.mail")).isEqualTo("DEBUG");
        assertThat(env.getProperty("logging.level.com.sun.mail")).isEqualTo("DEBUG");
        assertThat(env.getProperty("spring.jpa.show-sql")).isEqualTo("true");
        assertThat(env.getProperty("spring.jpa.properties.hibernate.format_sql")).isEqualTo("true");
        assertThat(env.getProperty("spring.thymeleaf.cache")).isEqualTo("false");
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
