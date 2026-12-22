package com.universe.identity.application.password;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.universe.identity.application.ports.PasswordResetDeliveryOutcome;
import com.universe.identity.application.ports.PasswordResetDispatchSubmission;
import com.universe.identity.application.ports.PasswordResetEmailDispatcherPort;
import com.universe.identity.application.ports.PasswordResetMailHealthPort;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.identity.application.ports.UserRepositoryPort;
import com.universe.identity.domain.Email;
import com.universe.identity.domain.PasswordResetToken;
import com.universe.identity.domain.User;
import com.universe.identity.domain.exceptions.InvalidEmailException;
import com.universe.identity.infrastructure.email.BoundedPasswordResetEmailDispatcher;
import com.universe.identity.infrastructure.email.PasswordResetMailHealthGate;
import com.universe.identity.infrastructure.email.SpringMailPasswordResetAdapter;
import com.universe.identity.infrastructure.throttle.CaffeinePasswordResetThrottleAdapter;
import com.universe.shared.time.ClockPort;
import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.InternetAddress;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ForgotPasswordService Security, Non-Enumeration & Throttle Matrix Tests")
class ForgotPasswordServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-21T10:00:00Z");
    private static final String EXISTING_EMAIL = "registered.reader@kiemlai.test";
    private static final String MISSING_EMAIL = "missing.reader@kiemlai.test";
    private static final String BASE_URL = "https://kiemlai.test";

    private static final class TestHarness {
        final UserRepositoryPort userRepo = mock(UserRepositoryPort.class);
        final PasswordResetTokenRepositoryPort tokenRepo = mock(PasswordResetTokenRepositoryPort.class);
        final JavaMailSender mailSender = mock(JavaMailSender.class);
        final SpringMailPasswordResetAdapter mailAdapter =
                new SpringMailPasswordResetAdapter(mailSender, "noreply@kiemlai.test");
        final PasswordResetTokenHasher tokenHasher = new PasswordResetTokenHasher();
        final PasswordResetTokenIssuer tokenIssuer =
                new PasswordResetTokenIssuer(userRepo, tokenRepo, tokenHasher, BASE_URL);
        final AtomicReference<Instant> clockRef = new AtomicReference<>(T0);
        final ClockPort clock = clockRef::get;
        final PasswordResetMailHealthGate healthGate =
                new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));
        final List<PasswordResetDeliveryOutcome> deliveryOutcomes = new CopyOnWriteArrayList<>();
        final BoundedPasswordResetEmailDispatcher dispatcher = new BoundedPasswordResetEmailDispatcher(
                mailAdapter, healthGate, tokenIssuer, clock, Runnable::run, 1, 0L, deliveryOutcomes::add
        );
        final CaffeinePasswordResetThrottleAdapter throttle = new CaffeinePasswordResetThrottleAdapter(
                Duration.ofSeconds(60), 5, Duration.ofMinutes(15), 10, Duration.ofMinutes(5)
        );
        final ForgotPasswordService service = new ForgotPasswordService(
                tokenIssuer, dispatcher, healthGate, throttle, clock
        );
        final User existingUser = User.createLocal(
                UUID.randomUUID(),
                new Email(EXISTING_EMAIL),
                "$2a$10$hashedPasswordForTestOnly12345678901234567890123456",
                "Tran Binh An",
                "tranbinhan",
                T0.minusSeconds(3600)
        );

        TestHarness() {
            when(userRepo.findByEmail(new Email(EXISTING_EMAIL))).thenReturn(Optional.of(existingUser));
            when(userRepo.findByEmail(new Email(MISSING_EMAIL))).thenReturn(Optional.empty());
            when(tokenRepo.isTokenActive(any(), any())).thenReturn(true);
        }
    }

    @Test
    @DisplayName("Healthy provider: preserves 32-byte Base64URL token, SHA-256 hash at rest, 15m TTL, create(), and neutral parity")
    void healthyProviderPreservesTokenInvariantsAndParity() {
        TestHarness h = new TestHarness();

        ForgotPasswordRequestOutcome existingOutcome =
                h.service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.1", "ChromeTest");
        ForgotPasswordRequestOutcome missingOutcome =
                h.service.requestPasswordReset(MISSING_EMAIL, "198.51.100.2", "ChromeTest");

        assertThat(existingOutcome).isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_QUEUED);
        assertThat(missingOutcome).isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_NO_ACCOUNT);
        assertThat(h.deliveryOutcomes).containsExactly(PasswordResetDeliveryOutcome.DELIVERED);

        ArgumentCaptor<PasswordResetToken> tokenCaptor = ArgumentCaptor.forClass(PasswordResetToken.class);
        verify(h.tokenRepo).revokeAllActiveByUserId(h.existingUser.getId(), T0);
        verify(h.tokenRepo).create(tokenCaptor.capture());
        verify(h.tokenRepo, never()).save(any());

        ArgumentCaptor<SimpleMailMessage> mailCaptor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(h.mailSender, times(1)).send(mailCaptor.capture());

        PasswordResetToken saved = tokenCaptor.getValue();
        String body = mailCaptor.getValue().getText();
        String prefix = BASE_URL + "/reset-password?token=";
        int idx = body.indexOf(prefix);
        assertThat(idx).isGreaterThan(0);
        String rawToken = body.substring(idx + prefix.length()).split("\\R")[0];

        assertThat(rawToken).hasSize(43); // 32 SecureRandom bytes in Base64URL without padding
        assertThat(saved.getTokenHash()).isEqualTo(h.tokenHasher.hash(rawToken)).doesNotContain(rawToken);
        assertThat(saved.getExpiresAt()).isEqualTo(T0.plusSeconds(15 * 60));
    }

    @Test
    @DisplayName("Auth failure: first request never throws HTTP 500 or leaks account existence; health gate opens and blocks subsequent existing & nonexistent identically")
    void authFailureNeverThrowsForExistingAndOpensGateUniformly() {
        TestHarness h = new TestHarness();
        doThrow(new MailAuthenticationException("Authentication failed"))
                .when(h.mailSender).send(any(SimpleMailMessage.class));

        // First request on healthy gate -> accepted neutrally, background failure opens gate
        ForgotPasswordRequestOutcome firstExisting =
                h.service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.1", "UA");
        assertThat(firstExisting).isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_QUEUED);
        assertThat(h.deliveryOutcomes).containsExactly(PasswordResetDeliveryOutcome.FAILED_PROVIDER_UNAVAILABLE);
        assertThat(h.healthGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);

        // Subsequent requests for BOTH existing and nonexistent throw PasswordResetDeliveryUnavailableException BEFORE user lookup!
        h.clockRef.set(T0.plusSeconds(5));
        assertThatThrownBy(() -> h.service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.2", "UA"))
                .isInstanceOf(PasswordResetDeliveryUnavailableException.class);
        assertThatThrownBy(() -> h.service.requestPasswordReset(MISSING_EMAIL, "198.51.100.3", "UA"))
                .isInstanceOf(PasswordResetDeliveryUnavailableException.class);

        // Neither of the post-outage requests touched userRepo!
        verify(h.userRepo, times(1)).findByEmail(new Email(EXISTING_EMAIL));
        verify(h.userRepo, never()).findByEmail(new Email(MISSING_EMAIL));
    }

    @Test
    @DisplayName("Connection failure and Timeout never fail caller HTTP thread and open health gate uniformly after threshold")
    void connectionFailureAndTimeoutParity() {
        TestHarness h = new TestHarness();
        doThrow(new MailSendException("connect refused", new ConnectException("refused")))
                .when(h.mailSender).send(any(SimpleMailMessage.class));

        // 1st failure (after 1 safe pre-DATA retry) -> records 1st provider failure
        assertThat(h.service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.1", "UA"))
                .isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_QUEUED);
        verify(h.mailSender, times(2)).send(any(SimpleMailMessage.class)); // 1 initial + 1 pre-DATA retry

        // Advance past 60s email cooldown; switch failure to TIMEOUT -> 2nd provider failure opens gate!
        h.clockRef.set(T0.plusSeconds(65));
        doThrow(new MailSendException(Map.of("msg", new MessagingException("timeout", new SocketTimeoutException("read timeout")))))
                .when(h.mailSender).send(any(SimpleMailMessage.class));

        assertThat(h.service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.1", "UA"))
                .isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_QUEUED);
        verify(h.mailSender, times(3)).send(any(SimpleMailMessage.class)); // 0 retries for TIMEOUT!
        assertThat(h.healthGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);

        // Now BOTH existing & missing fail closed identically before user lookup
        h.clockRef.set(T0.plusSeconds(70));
        assertThatThrownBy(() -> h.service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.2", "UA"))
                .isInstanceOf(PasswordResetDeliveryUnavailableException.class);
        assertThatThrownBy(() -> h.service.requestPasswordReset(MISSING_EMAIL, "198.51.100.3", "UA"))
                .isInstanceOf(PasswordResetDeliveryUnavailableException.class);
    }

    @Test
    @DisplayName("Recipient rejection never opens global health gate and returns neutral acceptance parity")
    void recipientRejectionDoesNotOpenGateOrAlterPublicResponse() throws Exception {
        TestHarness h = new TestHarness();
        SendFailedException sfe = new SendFailedException(
                "550 User unknown <" + EXISTING_EMAIL + ">",
                null, new Address[0], new Address[0], new Address[]{new InternetAddress(EXISTING_EMAIL)}
        );
        doThrow(new MailSendException(Map.of("msg", sfe)))
                .when(h.mailSender).send(any(SimpleMailMessage.class));

        assertThat(h.service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.1", "UA"))
                .isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_QUEUED);
        assertThat(h.deliveryOutcomes).containsExactly(PasswordResetDeliveryOutcome.FAILED_RECIPIENT_REJECTED);
        assertThat(h.healthGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);

        assertThat(h.service.requestPasswordReset(MISSING_EMAIL, "198.51.100.2", "UA"))
                .isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_NO_ACCOUNT);
    }

    @Test
    @DisplayName("Per-email cooldown suppresses rapid repeat without revoking active token, querying DB, or sending mail")
    void cooldownSuppressesWithoutRevokingOrSending() {
        TestHarness h = new TestHarness();

        assertThat(h.service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.1", "UA"))
                .isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_QUEUED);

        // Rapid second submission within 60s cooldown -> neutral acceptance, ZERO DB calls / revocations / emails!
        h.clockRef.set(T0.plusSeconds(10));
        assertThat(h.service.requestPasswordReset("  REGISTERED.READER@KIEMLAI.TEST ", "198.51.100.2", "UA"))
                .isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_EMAIL_THROTTLED);

        verify(h.userRepo, times(1)).findByEmail(any());
        verify(h.tokenRepo, times(1)).revokeAllActiveByUserId(any(), any());
        verify(h.tokenRepo, times(1)).create(any());
        verify(h.mailSender, times(1)).send(any(SimpleMailMessage.class));
    }

    @Test
    @DisplayName("Per-IP burst cap blocks both existing and nonexistent emails identically before user lookup")
    void ipBurstCapIsAccountAgnostic() {
        TestHarness h = new TestHarness();
        String floodingIp = "203.0.113.77";

        for (int i = 0; i < 10; i++) {
            h.service.requestPasswordReset("probe" + i + "@example.test", floodingIp, "UA");
        }

        // 11th & 12th from same IP -> BOTH existing & missing blocked identically before DB lookup
        assertThatThrownBy(() -> h.service.requestPasswordReset(EXISTING_EMAIL, floodingIp, "UA"))
                .isInstanceOf(PasswordResetRateLimitedException.class);
        assertThatThrownBy(() -> h.service.requestPasswordReset(MISSING_EMAIL, floodingIp, "UA"))
                .isInstanceOf(PasswordResetRateLimitedException.class);

        verify(h.userRepo, never()).findByEmail(new Email(EXISTING_EMAIL));
    }

    @Test
    @DisplayName("Pre-lookup queue saturation blocks existing & nonexistent identically; post-commit race saturation returns neutral acceptance")
    void queueSaturationHandledWithoutAccountOracle() {
        TestHarness h = new TestHarness();
        PasswordResetEmailDispatcherPort saturatedDispatcher = mock(PasswordResetEmailDispatcherPort.class);
        when(saturatedDispatcher.isSaturated()).thenReturn(true);

        ForgotPasswordService preCheckService = new ForgotPasswordService(
                h.tokenIssuer, saturatedDispatcher, h.healthGate, h.throttle, h.clock
        );
        assertThatThrownBy(() -> preCheckService.requestPasswordReset(EXISTING_EMAIL, "198.51.100.1", "UA"))
                .isInstanceOf(PasswordResetDeliveryUnavailableException.class);
        assertThatThrownBy(() -> preCheckService.requestPasswordReset(MISSING_EMAIL, "198.51.100.2", "UA"))
                .isInstanceOf(PasswordResetDeliveryUnavailableException.class);
        verify(h.userRepo, never()).findByEmail(any());

        // Race saturation (passes pre-check, queue fills right before dispatch) -> neutral outcome, no HTTP 500
        PasswordResetEmailDispatcherPort raceDispatcher = mock(PasswordResetEmailDispatcherPort.class);
        when(raceDispatcher.isSaturated()).thenReturn(false);
        when(raceDispatcher.dispatch(any())).thenReturn(PasswordResetDispatchSubmission.QUEUE_SATURATED);
        ForgotPasswordService raceService = new ForgotPasswordService(
                h.tokenIssuer, raceDispatcher, h.healthGate, h.throttle, h.clock
        );
        assertThat(raceService.requestPasswordReset(EXISTING_EMAIL, "198.51.100.3", "UA"))
                .isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_QUEUE_SATURATED);
    }

    @Test
    @DisplayName("Invalid email throws InvalidEmailException and logs never contain raw email or raw token")
    void invalidEmailAndZeroLogLeakage() {
        TestHarness h = new TestHarness();
        Logger serviceLog = (Logger) LoggerFactory.getLogger(ForgotPasswordService.class);
        Logger issuerLog = (Logger) LoggerFactory.getLogger(PasswordResetTokenIssuer.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        serviceLog.addAppender(appender);
        issuerLog.addAppender(appender);

        try {
            assertThatThrownBy(() -> h.service.requestPasswordReset("not-an-email", "198.51.100.1", "UA"))
                    .isInstanceOf(InvalidEmailException.class);

            h.service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.2", "UA");
            h.service.requestPasswordReset(MISSING_EMAIL, "198.51.100.3", "UA");

            assertThat(appender.list).isNotEmpty();
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getFormattedMessage())
                        .doesNotContain(EXISTING_EMAIL)
                        .doesNotContain(MISSING_EMAIL)
                        .doesNotContain("reset-password?token=");
            }
        } finally {
            serviceLog.detachAppender(appender);
            issuerLog.detachAppender(appender);
        }
    }
}
