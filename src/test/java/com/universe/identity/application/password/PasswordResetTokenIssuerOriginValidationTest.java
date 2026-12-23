package com.universe.identity.application.password;

import com.universe.identity.application.ports.PasswordResetDispatchTask;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.identity.application.ports.UserRepositoryPort;
import com.universe.identity.domain.Email;
import com.universe.identity.domain.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("PasswordResetTokenIssuer Origin Validation Tests (PROD01C)")
class PasswordResetTokenIssuerOriginValidationTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "http://localhost:8080",
            "https://kiemlai.example.test/",
            "https://kiemlai.example.test///"
    })
    @DisplayName("Accepts valid http/https root origins and strips trailing slashes")
    void acceptsValidOriginsAndStripsTrailingSlashes(String configuredBaseUrl) {
        UserRepositoryPort userRepo = mock(UserRepositoryPort.class);
        PasswordResetTokenRepositoryPort tokenRepo = mock(PasswordResetTokenRepositoryPort.class);
        PasswordResetTokenHasher hasher = new PasswordResetTokenHasher();

        User user = mock(User.class);
        UUID userId = UUID.randomUUID();
        Email email = new Email("reader@example.test");
        when(user.getId()).thenReturn(userId);
        when(user.getEmail()).thenReturn(email);
        when(userRepo.findByEmail(email)).thenReturn(Optional.of(user));

        PasswordResetTokenIssuer issuer = new PasswordResetTokenIssuer(userRepo, tokenRepo, hasher, configuredBaseUrl);
        Optional<PasswordResetDispatchTask> task = issuer.issueResetToken(email, "127.0.0.1", "JUnit", Instant.now());

        assertThat(task).isPresent();
        String expectedOrigin = configuredBaseUrl.replaceAll("/+$", "");
        assertThat(task.get().resetLink()).startsWith(expectedOrigin + "/reset-password?token=");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "",
            "   ",
            "///",
            "javascript:alert(1)",
            "ftp://kiemlai.example.test",
            "https://user:pass@kiemlai.example.test",
            "https://kiemlai.example.test/app",
            "https://kiemlai.example.test?next=/home",
            "https://kiemlai.example.test#section",
            "https://"
    })
    @DisplayName("Rejects blank, non-http(s), embedded-credential, path, query, and fragment base URLs")
    void rejectsInvalidOrigins(String invalidBaseUrl) {
        UserRepositoryPort userRepo = mock(UserRepositoryPort.class);
        PasswordResetTokenRepositoryPort tokenRepo = mock(PasswordResetTokenRepositoryPort.class);
        PasswordResetTokenHasher hasher = new PasswordResetTokenHasher();

        assertThatThrownBy(() -> new PasswordResetTokenIssuer(userRepo, tokenRepo, hasher, invalidBaseUrl))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("Rejects null app.base-url")
    void rejectsNullOrigin() {
        UserRepositoryPort userRepo = mock(UserRepositoryPort.class);
        PasswordResetTokenRepositoryPort tokenRepo = mock(PasswordResetTokenRepositoryPort.class);
        PasswordResetTokenHasher hasher = new PasswordResetTokenHasher();

        assertThatThrownBy(() -> new PasswordResetTokenIssuer(userRepo, tokenRepo, hasher, null))
                .isInstanceOf(IllegalStateException.class);
    }
}
