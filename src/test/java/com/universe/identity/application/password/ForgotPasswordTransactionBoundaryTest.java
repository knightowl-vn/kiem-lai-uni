package com.universe.identity.application.password;

import com.universe.identity.application.ports.PasswordResetDeliveryOutcome;
import com.universe.identity.application.ports.PasswordResetEmailDispatcherPort;
import com.universe.identity.application.ports.PasswordResetEmailPort;
import com.universe.identity.application.ports.PasswordResetMailHealthPort;
import com.universe.identity.application.ports.PasswordResetThrottlePort;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.identity.application.ports.UserRepositoryPort;
import com.universe.identity.domain.Email;
import com.universe.identity.domain.PasswordResetToken;
import com.universe.identity.domain.User;
import com.universe.identity.infrastructure.email.BoundedPasswordResetEmailDispatcher;
import com.universe.identity.infrastructure.email.PasswordResetMailHealthGate;
import com.universe.identity.infrastructure.email.SpringMailPasswordResetAdapter;
import com.universe.identity.infrastructure.throttle.CaffeinePasswordResetThrottleAdapter;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

/**
 * Real Spring AOP + PlatformTransactionManager boundary proof (NOT Mockito-only).
 *
 * <p>Verifies actual Spring {@code @EnableTransactionManagement} proxy semantics:
 * <ol>
 *   <li>Database transaction commits strictly BEFORE SMTP dispatch executes.</li>
 *   <li>No active DB transaction exists during SMTP invocation ({@code isActualTransactionActive == false}).</li>
 *   <li>Database commit failure results in ZERO SMTP invocations (no dead emailed links).</li>
 *   <li>Post-commit SMTP failure cannot roll back an already-committed token transaction.</li>
 *   <li>Asynchronous background worker observes committed state strictly after commit completes.</li>
 * </ol>
 */
@DisplayName("ForgotPassword Real Spring Transaction Boundary Integration Tests")
class ForgotPasswordTransactionBoundaryTest {

    private static final Instant T0 = Instant.parse("2026-12-21T10:00:00Z");
    private static final String USER_EMAIL = "tx.reader@kiemlai.test";

    @Test
    @DisplayName("1. DB commit strictly precedes async SMTP send and SMTP runs with NO active DB transaction")
    void commitStrictlyPrecedesAsyncSmtpAndRunsOutsideTransaction() throws Exception {
        ExecutorService workerPool = Executors.newSingleThreadExecutor();
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean("workerPool", ExecutorService.class, () -> workerPool);
            ctx.register(TxBoundaryTestConfig.class);
            ctx.refresh();

            TxProbeState state = ctx.getBean(TxProbeState.class);
            JavaMailSender mailSender = ctx.getBean(JavaMailSender.class);
            ForgotPasswordService service = ctx.getBean(ForgotPasswordService.class);

            CountDownLatch smtpDone = new CountDownLatch(1);
            AtomicBoolean txActiveInsideSmtp = new AtomicBoolean(true);
            AtomicBoolean committedBeforeSmtp = new AtomicBoolean(false);
            AtomicReference<Thread> smtpWorkerThread = new AtomicReference<>();

            doAnswer(inv -> {
                txActiveInsideSmtp.set(TransactionSynchronizationManager.isActualTransactionActive());
                committedBeforeSmtp.set(state.commitCount.get() == 1);
                smtpWorkerThread.set(Thread.currentThread());
                state.events.add("SMTP_SEND");
                smtpDone.countDown();
                return null;
            }).when(mailSender).send(any(SimpleMailMessage.class));

            ForgotPasswordRequestOutcome outcome = service.requestPasswordReset(USER_EMAIL, "198.51.100.1", "Browser");
            assertThat(outcome).isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_QUEUED);
            assertThat(smtpDone.await(5, TimeUnit.SECONDS)).isTrue();

            assertThat(state.commitCount.get()).isEqualTo(1);
            assertThat(state.rollbackCount.get()).isZero();
            assertThat(txActiveInsideSmtp.get())
                    .as("SMTP must NEVER execute inside an active DB transaction")
                    .isFalse();
            assertThat(committedBeforeSmtp.get())
                    .as("Async SMTP worker must observe DB commit already completed")
                    .isTrue();
            assertThat(smtpWorkerThread.get())
                    .as("SMTP must run on background worker, not caller HTTP thread")
                    .isNotSameAs(Thread.currentThread());
            assertThat(state.events).containsExactly(
                    "TX_BEGIN",
                    "REVOKE_ACTIVE",
                    "CREATE_TOKEN",
                    "TX_COMMIT",
                    "SMTP_SEND"
            );
        } finally {
            workerPool.shutdownNow();
            workerPool.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("2. Database commit failure rolls back and triggers strictly ZERO SMTP invocations")
    void commitFailureTriggersZeroSmtpSends() throws Exception {
        ExecutorService workerPool = Executors.newSingleThreadExecutor();
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean("workerPool", ExecutorService.class, () -> workerPool);
            ctx.register(TxBoundaryTestConfig.class);
            ctx.refresh();

            TxProbeState state = ctx.getBean(TxProbeState.class);
            state.failOnCommit.set(true);
            JavaMailSender mailSender = ctx.getBean(JavaMailSender.class);
            ForgotPasswordService service = ctx.getBean(ForgotPasswordService.class);

            assertThatThrownBy(() -> service.requestPasswordReset(USER_EMAIL, "198.51.100.1", "Browser"))
                    .isInstanceOf(TransactionSystemException.class);

            workerPool.shutdown();
            assertThat(workerPool.awaitTermination(3, TimeUnit.SECONDS)).isTrue();

            assertThat(state.commitCount.get()).isZero();
            verify(mailSender, never()).send(any(SimpleMailMessage.class));
            assertThat(state.events).contains("TX_BEGIN", "REVOKE_ACTIVE", "CREATE_TOKEN", "TX_COMMIT_FAILED");
            assertThat(state.events).doesNotContain("SMTP_SEND");
        } finally {
            workerPool.shutdownNow();
        }
    }

    @Test
    @DisplayName("3. Post-commit SMTP authentication failure cannot roll back committed token and opens health gate")
    void smtpFailureCannotRollBackCommittedToken() throws Exception {
        ExecutorService workerPool = Executors.newSingleThreadExecutor();
        try (AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext()) {
            ctx.registerBean("workerPool", ExecutorService.class, () -> workerPool);
            ctx.register(TxBoundaryTestConfig.class);
            ctx.refresh();

            TxProbeState state = ctx.getBean(TxProbeState.class);
            JavaMailSender mailSender = ctx.getBean(JavaMailSender.class);
            PasswordResetMailHealthPort healthPort = ctx.getBean(PasswordResetMailHealthPort.class);
            ForgotPasswordService service = ctx.getBean(ForgotPasswordService.class);

            CountDownLatch outcomeLatch = new CountDownLatch(1);
            state.outcomeListener.set(outcome -> outcomeLatch.countDown());
            doThrow(new MailAuthenticationException("Authentication failed"))
                    .when(mailSender).send(any(SimpleMailMessage.class));

            ForgotPasswordRequestOutcome outcome = service.requestPasswordReset(USER_EMAIL, "198.51.100.1", "Browser");
            assertThat(outcome).isEqualTo(ForgotPasswordRequestOutcome.ACCEPTED_QUEUED);
            assertThat(outcomeLatch.await(5, TimeUnit.SECONDS)).isTrue();

            verify(mailSender, times(1)).send(any(SimpleMailMessage.class));
            assertThat(state.commitCount.get()).isEqualTo(1);
            assertThat(state.rollbackCount.get()).isZero();
            assertThat(state.persistedTokens).hasSize(1);
            assertThat(healthPort.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        } finally {
            workerPool.shutdownNow();
            workerPool.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    static final class TxProbeState {
        final List<String> events = new CopyOnWriteArrayList<>();
        final List<PasswordResetToken> persistedTokens = new CopyOnWriteArrayList<>();
        final AtomicInteger commitCount = new AtomicInteger();
        final AtomicInteger rollbackCount = new AtomicInteger();
        final AtomicBoolean failOnCommit = new AtomicBoolean(false);
        final AtomicReference<java.util.function.Consumer<PasswordResetDeliveryOutcome>> outcomeListener =
                new AtomicReference<>(o -> {});
    }

    @Configuration
    @EnableTransactionManagement
    static class TxBoundaryTestConfig {

        @Bean
        TxProbeState txProbeState() {
            return new TxProbeState();
        }

        @Bean
        PlatformTransactionManager transactionManager(TxProbeState state) {
            return new AbstractPlatformTransactionManager() {
                @Override
                protected Object doGetTransaction() {
                    return new Object();
                }

                @Override
                protected void doBegin(Object transaction, TransactionDefinition definition) {
                    state.events.add("TX_BEGIN");
                }

                @Override
                protected void doCommit(DefaultTransactionStatus status) {
                    if (state.failOnCommit.get()) {
                        state.events.add("TX_COMMIT_FAILED");
                        throw new TransactionSystemException("Simulated Aiven commit failure");
                    }
                    state.commitCount.incrementAndGet();
                    state.events.add("TX_COMMIT");
                }

                @Override
                protected void doRollback(DefaultTransactionStatus status) {
                    state.rollbackCount.incrementAndGet();
                    state.events.add("TX_ROLLBACK");
                }
            };
        }

        @Bean
        ClockPort clockPort() {
            return () -> T0;
        }

        @Bean
        UserRepositoryPort userRepositoryPort() {
            UserRepositoryPort repo = mock(UserRepositoryPort.class);
            User user = User.createLocal(
                    UUID.randomUUID(),
                    new Email(USER_EMAIL),
                    "$2a$10$hashedPasswordForTxBoundaryTest123456789012345678901",
                    "Tx Reader",
                    "txreader",
                    T0.minusSeconds(3600)
            );
            when(repo.findByEmail(new Email(USER_EMAIL))).thenReturn(Optional.of(user));
            return repo;
        }

        @Bean
        PasswordResetTokenRepositoryPort tokenRepositoryPort(TxProbeState state) {
            return new PasswordResetTokenRepositoryPort() {
                @Override
                public Optional<PasswordResetToken> findActiveByTokenHash(String tokenHash) {
                    return Optional.empty();
                }

                @Override
                public void save(PasswordResetToken token) {
                    create(token);
                }

                @Override
                public void create(PasswordResetToken token) {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                            .as("Token creation must execute inside active REQUIRES_NEW transaction")
                            .isTrue();
                    state.persistedTokens.add(token);
                    state.events.add("CREATE_TOKEN");
                }

                @Override
                public void revokeAllActiveByUserId(UUID userId, Instant revokedAt) {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                            .as("Active token revocation must execute inside active REQUIRES_NEW transaction")
                            .isTrue();
                    state.events.add("REVOKE_ACTIVE");
                }
            };
        }

        @Bean
        PasswordResetTokenHasher tokenHasher() {
            return new PasswordResetTokenHasher();
        }

        @Bean
        PasswordResetTokenIssuer tokenIssuer(
                UserRepositoryPort userRepository,
                PasswordResetTokenRepositoryPort tokenRepository,
                PasswordResetTokenHasher tokenHasher
        ) {
            return new PasswordResetTokenIssuer(userRepository, tokenRepository, tokenHasher, "https://kiemlai.test");
        }

        @Bean
        JavaMailSender javaMailSender() {
            return mock(JavaMailSender.class);
        }

        @Bean
        PasswordResetEmailPort emailPort(JavaMailSender mailSender) {
            return new SpringMailPasswordResetAdapter(mailSender, "noreply@kiemlai.test");
        }

        @Bean
        PasswordResetMailHealthPort mailHealthPort() {
            return new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));
        }

        @Bean
        PasswordResetEmailDispatcherPort emailDispatcher(
                PasswordResetEmailPort emailPort,
                PasswordResetMailHealthPort healthPort,
                PasswordResetTokenIssuer tokenIssuer,
                ClockPort clockPort,
                ExecutorService workerPool,
                TxProbeState state
        ) {
            return new BoundedPasswordResetEmailDispatcher(
                    emailPort, healthPort, tokenIssuer, clockPort, workerPool, 0, 0L,
                    outcome -> state.outcomeListener.get().accept(outcome)
            );
        }

        @Bean
        PasswordResetThrottlePort throttlePort() {
            return new CaffeinePasswordResetThrottleAdapter(
                    Duration.ofSeconds(60), 5, Duration.ofMinutes(15), 10, Duration.ofMinutes(5)
            );
        }

        @Bean
        ForgotPasswordService forgotPasswordService(
                PasswordResetTokenIssuer tokenIssuer,
                PasswordResetEmailDispatcherPort emailDispatcher,
                PasswordResetMailHealthPort mailHealthPort,
                PasswordResetThrottlePort throttlePort,
                ClockPort clockPort
        ) {
            return new ForgotPasswordService(tokenIssuer, emailDispatcher, mailHealthPort, throttlePort, clockPort);
        }
    }
}
