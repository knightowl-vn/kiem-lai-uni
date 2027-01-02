package com.universe.identity.infrastructure.email;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.mail.autoconfigure.MailProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.ResourcePropertySource;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Spring Mail Provider-Agnostic Configuration Binding Tests (Resend & Gmail)")
class MailConfigurationBindingTest {

    @Test
    @DisplayName("Resend port 587 with SPRING_MAIL_* and MAIL_FROM binds cleanly without hardcoded Gmail ssl.trust or implicit SSL")
    void bindsResendPort587ViaSpringMailEnvAndMailFrom() throws IOException {
        StandardEnvironment env = environmentWithSystemEnv(Map.ofEntries(
                Map.entry("SPRING_MAIL_HOST", "smtp.resend.com"),
                Map.entry("SPRING_MAIL_PORT", "587"),
                Map.entry("SPRING_MAIL_USERNAME", "resend"),
                Map.entry("SPRING_MAIL_PASSWORD", "synthetic-resend-key-not-real"),
                Map.entry("SPRING_MAIL_PROPERTIES_MAIL_SMTP_AUTH", "true"),
                Map.entry("SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_ENABLE", "true"),
                Map.entry("SPRING_MAIL_PROPERTIES_MAIL_SMTP_STARTTLS_REQUIRED", "true"),
                Map.entry("MAIL_FROM", "support@kiemlaiuni.com")
        ));

        MailProperties mailProps = Binder.get(env).bind("spring.mail", MailProperties.class).get();

        assertThat(mailProps.getHost()).isEqualTo("smtp.resend.com");
        assertThat(mailProps.getPort()).isEqualTo(587);
        assertThat(mailProps.getUsername()).isEqualTo("resend");
        assertThat(mailProps.getPassword()).isEqualTo("synthetic-resend-key-not-real");
        assertThat(env.getProperty("app.mail.from")).isEqualTo("support@kiemlaiuni.com");
        assertThat(mailProps.getProperties().get("mail.smtp.auth")).isEqualTo("true");
        assertThat(mailProps.getProperties().get("mail.smtp.starttls.enable")).isEqualTo("true");
        assertThat(mailProps.getProperties().get("mail.smtp.starttls.required")).isEqualTo("true");
        assertThat(mailProps.getProperties().get("mail.smtp.ssl.enable")).isEqualTo("false");
        assertThat(mailProps.getProperties().get("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
        assertThat(mailProps.getProperties().get("mail.smtp.ssl.protocols")).isEqualTo("TLSv1.2 TLSv1.3");
        assertThat(mailProps.getProperties()).doesNotContainKey("mail.smtp.ssl.trust");
        assertThat(mailProps.getProperties().get("mail.smtp.connectiontimeout")).isEqualTo("5000");
        assertThat(mailProps.getProperties().get("mail.smtp.timeout")).isEqualTo("10000");
        assertThat(mailProps.getProperties().get("mail.smtp.writetimeout")).isEqualTo("10000");
    }

    @Test
    @DisplayName("Resend port 587 with MAIL_* env vars binds identically without source changes")
    void bindsResendPort587ViaMailPlaceholders() throws IOException {
        StandardEnvironment env = environmentWithSystemEnv(Map.ofEntries(
                Map.entry("MAIL_HOST", "smtp.resend.com"),
                Map.entry("MAIL_PORT", "587"),
                Map.entry("MAIL_USERNAME", "resend"),
                Map.entry("MAIL_PASSWORD", "synthetic-resend-key-not-real"),
                Map.entry("MAIL_FROM", "support@kiemlaiuni.com")
        ));

        MailProperties mailProps = Binder.get(env).bind("spring.mail", MailProperties.class).get();

        assertThat(mailProps.getHost()).isEqualTo("smtp.resend.com");
        assertThat(mailProps.getPort()).isEqualTo(587);
        assertThat(mailProps.getUsername()).isEqualTo("resend");
        assertThat(mailProps.getPassword()).isEqualTo("synthetic-resend-key-not-real");
        assertThat(env.getProperty("app.mail.from")).isEqualTo("support@kiemlaiuni.com");
        assertThat(mailProps.getProperties()).doesNotContainKey("mail.smtp.ssl.trust");
    }

    @Test
    @DisplayName("APP_MAIL_FROM takes precedence over MAIL_FROM when both are provided")
    void appMailFromOverridesMailFrom() throws IOException {
        StandardEnvironment env = environmentWithSystemEnv(Map.ofEntries(
                Map.entry("SPRING_MAIL_HOST", "smtp.resend.com"),
                Map.entry("SPRING_MAIL_USERNAME", "resend"),
                Map.entry("SPRING_MAIL_PASSWORD", "synthetic-resend-key-not-real"),
                Map.entry("MAIL_FROM", "fallback@kiemlaiuni.com"),
                Map.entry("APP_MAIL_FROM", "support@kiemlaiuni.com")
        ));

        assertThat(env.getProperty("app.mail.from")).isEqualTo("support@kiemlaiuni.com");
    }

    @Test
    @DisplayName("Gmail switching remains pure configuration and falls back app.mail.from to spring.mail.username when MAIL_FROM is absent")
    void bindsGmailDefaultsAndFallbackSenderWithoutCodeChanges() throws IOException {
        StandardEnvironment env = environmentWithSystemEnv(Map.ofEntries(
                Map.entry("MAIL_USERNAME", "synthetic.gmail.sender@example.test"),
                Map.entry("MAIL_PASSWORD", "synthetic-gmail-app-password")
        ));

        MailProperties mailProps = Binder.get(env).bind("spring.mail", MailProperties.class).get();

        assertThat(mailProps.getHost()).isEqualTo("smtp.gmail.com");
        assertThat(mailProps.getPort()).isEqualTo(587);
        assertThat(mailProps.getUsername()).isEqualTo("synthetic.gmail.sender@example.test");
        assertThat(env.getProperty("app.mail.from")).isEqualTo("synthetic.gmail.sender@example.test");
        assertThat(mailProps.getProperties().get("mail.smtp.auth")).isEqualTo("true");
        assertThat(mailProps.getProperties().get("mail.smtp.starttls.enable")).isEqualTo("true");
        assertThat(mailProps.getProperties().get("mail.smtp.starttls.required")).isEqualTo("true");
        assertThat(mailProps.getProperties().get("mail.smtp.ssl.enable")).isEqualTo("false");
        assertThat(mailProps.getProperties().get("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
        assertThat(mailProps.getProperties()).doesNotContainKey("mail.smtp.ssl.trust");
    }

    @Test
    @DisplayName("Port 465 implicit SSL mode is configurable via env without leaving STARTTLS required")
    void bindsPort465ImplicitSslViaConfigurationOnly() throws IOException {
        StandardEnvironment env = environmentWithSystemEnv(Map.ofEntries(
                Map.entry("MAIL_HOST", "smtp.resend.com"),
                Map.entry("MAIL_PORT", "465"),
                Map.entry("MAIL_USERNAME", "resend"),
                Map.entry("MAIL_PASSWORD", "synthetic-resend-key-not-real"),
                Map.entry("MAIL_FROM", "support@kiemlaiuni.com"),
                Map.entry("MAIL_SMTP_SSL_ENABLE", "true"),
                Map.entry("MAIL_SMTP_STARTTLS_ENABLE", "false"),
                Map.entry("MAIL_SMTP_STARTTLS_REQUIRED", "false")
        ));

        MailProperties mailProps = Binder.get(env).bind("spring.mail", MailProperties.class).get();

        assertThat(mailProps.getHost()).isEqualTo("smtp.resend.com");
        assertThat(mailProps.getPort()).isEqualTo(465);
        assertThat(mailProps.getProperties().get("mail.smtp.ssl.enable")).isEqualTo("true");
        assertThat(mailProps.getProperties().get("mail.smtp.starttls.enable")).isEqualTo("false");
        assertThat(mailProps.getProperties().get("mail.smtp.starttls.required")).isEqualTo("false");
        assertThat(mailProps.getProperties().get("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
        assertThat(mailProps.getProperties()).doesNotContainKey("mail.smtp.ssl.trust");
    }

    private static StandardEnvironment environmentWithSystemEnv(Map<String, Object> envVars) throws IOException {
        StandardEnvironment env = new StandardEnvironment() {
            @Override
            protected void customizePropertySources(MutablePropertySources propertySources) {
                propertySources.addLast(new SystemEnvironmentPropertySource("systemEnvironment", envVars));
            }
        };
        env.getPropertySources().addLast(new ResourcePropertySource(new ClassPathResource("application.properties")));
        return env;
    }
}
