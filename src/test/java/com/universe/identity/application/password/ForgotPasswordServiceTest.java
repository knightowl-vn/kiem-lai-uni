package com.universe.identity.application.password;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.universe.identity.application.ports.PasswordResetDeliveryOutcome;
import com.universe.identity.application.ports.PasswordResetDispatchSubmission;
import com.universe.identity.application.ports.PasswordResetEmailDispatcherPort;
import com.universe.identity.application.ports.PasswordResetEmailFailureCategory;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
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
    @DisplayName("DEF-03: Queue saturation rejects BEFORE lookup, email cooldown, and token revocation (existing token stays valid)")
    void queueSaturationRejectsBeforeTokenRevocationAndCooldown() {
        TestHarness h = new TestHarness();
        PasswordResetEmailDispatcherPort saturatedDispatcher = mock(PasswordResetEmailDispatcherPort.class);
        when(saturatedDispatcher.tryReserve()).thenReturn(Optional.empty());

        ForgotPasswordService service = new ForgotPasswordService(
                h.tokenIssuer, saturatedDispatcher, h.healthGate, h.throttle, h.clock
        );

        assertThatThrownBy(() -> service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.1", "UA"))
                .isInstanceOf(PasswordResetDeliveryUnavailableException.class);
        assertThatThrownBy(() -> service.requestPasswordReset(MISSING_EMAIL, "198.51.100.2", "UA"))
                .isInstanceOf(PasswordResetDeliveryUnavailableException.class);

        // Zero DB reads, zero token revocations, zero new tokens, AND email cooldown was NOT burned!
        verify(h.userRepo, never()).findByEmail(any());
        verify(h.tokenRepo, never()).revokeAllActiveByUserId(any(), any());
        verify(h.tokenRepo, never()).create(any());

        // Immediately afterwards when capacity frees up, the user is NOT blocked by a burned 60s cooldown!
        assertThat(h.service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.3", "UA"))
                .isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_QUEUED);
        verify(h.tokenRepo, times(1)).create(any());
    }

    @Test
    @DisplayName("DEF-03: Concurrent requests racing for the last dispatch slot admit strictly one; losers never revoke existing tokens and zero slots leak")
    void concurrentQueueFillProtectsExistingTokensAndReleasesReservations() throws Exception {
        TestHarness h = new TestHarness();
        User secondUser = User.createLocal(
                UUID.randomUUID(),
                new Email("second.reader@kiemlai.test"),
                "$2a$10$hashedPasswordForTestOnly12345678901234567890123456",
                "Second Reader",
                "secondreader",
                T0.minusSeconds(3600)
        );
        when(h.userRepo.findByEmail(new Email("second.reader@kiemlai.test"))).thenReturn(Optional.of(secondUser));

        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        doAnswer(inv -> {
            workerEntered.countDown();
            releaseWorker.await(5, TimeUnit.SECONDS);
            return null;
        }).when(h.mailSender).send(any(SimpleMailMessage.class));

        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2),
                new ThreadPoolExecutor.AbortPolicy()
        );
        BoundedPasswordResetEmailDispatcher bounded = new BoundedPasswordResetEmailDispatcher(
                h.mailAdapter, h.healthGate, h.tokenIssuer, h.clock, pool, 1, 0, 0L, h.deliveryOutcomes::add
        );
        ForgotPasswordService service = new ForgotPasswordService(
                h.tokenIssuer, bounded, h.healthGate, h.throttle, h.clock
        );

        CyclicBarrier barrier = new CyclicBarrier(2);
        ExecutorService callers = Executors.newFixedThreadPool(2);
        AtomicInteger acceptedCount = new AtomicInteger();
        AtomicInteger unavailableCount = new AtomicInteger();
        try {
            Future<?> f1 = callers.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    if (service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.1", "UA") == ForgotPasswordRequestOutcome.ACCEPTED_QUEUED) {
                        acceptedCount.incrementAndGet();
                    }
                } catch (PasswordResetDeliveryUnavailableException ex) {
                    unavailableCount.incrementAndGet();
                }
                return null;
            });
            Future<?> f2 = callers.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                try {
                    if (service.requestPasswordReset("second.reader@kiemlai.test", "198.51.100.2", "UA") == ForgotPasswordRequestOutcome.ACCEPTED_QUEUED) {
                        acceptedCount.incrementAndGet();
                    }
                } catch (PasswordResetDeliveryUnavailableException ex) {
                    unavailableCount.incrementAndGet();
                }
                return null;
            });

            f1.get(5, TimeUnit.SECONDS);
            f2.get(5, TimeUnit.SECONDS);

            assertThat(acceptedCount.get()).isEqualTo(1);
            assertThat(unavailableCount.get()).isEqualTo(1);
            // Strictly 1 revocation + 1 token created; the rejected user's existing token was NEVER revoked!
            verify(h.tokenRepo, times(1)).revokeAllActiveByUserId(any(), any());
            verify(h.tokenRepo, times(1)).create(any());

            assertThat(workerEntered.await(3, TimeUnit.SECONDS)).isTrue();
            releaseWorker.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();

            assertThat(bounded.getInFlightSlots()).isZero();
            assertThat(bounded.getPendingReservations()).isZero();
        } finally {
            releaseWorker.countDown();
            callers.shutdownNow();
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("DEF-03: Token issuance DB failure, duplicate concurrent requests, and shutdown cleanly release reservations and probes")
    void dbFailureDuplicateRequestsAndShutdownNeverLeakCapacityOrRevokeTokens() throws Exception {
        TestHarness h = new TestHarness();
        BoundedPasswordResetEmailDispatcher bounded = new BoundedPasswordResetEmailDispatcher(
                h.mailAdapter, h.healthGate, h.tokenIssuer, h.clock, Runnable::run, 2, 0, 0L, h.deliveryOutcomes::add
        );
        ForgotPasswordService service = new ForgotPasswordService(
                h.tokenIssuer, bounded, h.healthGate, h.throttle, h.clock
        );

        // 1. DB failure inside issueResetToken -> reservation & probe released cleanly (inFlightSlots == 0)
        h.healthGate.recordProviderFailure(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0);
        h.clockRef.set(T0.plusSeconds(60));
        doThrow(new RuntimeException("Simulated DB write failure"))
                .when(h.tokenRepo).create(any());

        assertThatThrownBy(() -> service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.1", "UA"))
                .isInstanceOf(RuntimeException.class);
        assertThat(bounded.getInFlightSlots()).isZero();
        assertThat(bounded.getPendingReservations()).isZero();
        // Probe released cleanly -> next request can probe immediately!
        assertThat(h.healthGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(h.healthGate.getSnapshot().activeProbeGeneration()).isZero();

        // 2. Duplicate concurrent requests for same email (after cooldown clears & DB healthy) -> 1 queued, 1 throttled, 0 leaks
        org.mockito.Mockito.reset(h.tokenRepo);
        when(h.tokenRepo.isTokenActive(any(), any())).thenReturn(true);
        h.clockRef.set(T0.plusSeconds(125));
        int dupes = 4;
        CyclicBarrier barrier = new CyclicBarrier(dupes);
        ExecutorService pool = Executors.newFixedThreadPool(dupes);
        List<ForgotPasswordRequestOutcome> results = new CopyOnWriteArrayList<>();
        try {
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < dupes; i++) {
                final String ip = "198.51.100." + (10 + i);
                fs.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        results.add(service.requestPasswordReset(EXISTING_EMAIL, ip, "UA"));
                    } catch (PasswordResetDeliveryUnavailableException ignored) {
                        // Acceptable for non-probe contenders while single-flight probe is in progress
                    }
                    return null;
                }));
            }
            for (Future<?> f : fs) {
                f.get(5, TimeUnit.SECONDS);
            }
            assertThat(results.stream().filter(o -> o == ForgotPasswordRequestOutcome.ACCEPTED_QUEUED).count()).isEqualTo(1L);
            verify(h.tokenRepo, times(1)).create(any());
            assertThat(bounded.getInFlightSlots()).isZero();
            assertThat(bounded.getPendingReservations()).isZero();
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(3, TimeUnit.SECONDS);
        }

        // 3. Executor shutdown -> fails closed BEFORE token revocation
        bounded.destroy();
        h.clockRef.set(T0.plusSeconds(300));
        assertThatThrownBy(() -> service.requestPasswordReset(EXISTING_EMAIL, "198.51.100.99", "UA"))
                .isInstanceOf(PasswordResetDeliveryUnavailableException.class);
        verify(h.tokenRepo, times(1)).create(any()); // still 1 — zero revocations after shutdown!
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
