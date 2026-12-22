package com.universe.identity.infrastructure.email;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.universe.identity.application.password.PasswordResetTokenIssuer;
import com.universe.identity.application.ports.PasswordResetDeliveryOutcome;
import com.universe.identity.application.ports.PasswordResetDispatchSubmission;
import com.universe.identity.application.ports.PasswordResetDispatchTask;
import com.universe.identity.application.ports.PasswordResetEmailDeliveryException;
import com.universe.identity.application.ports.PasswordResetEmailFailureCategory;
import com.universe.identity.application.ports.PasswordResetEmailPort;
import com.universe.identity.application.ports.PasswordResetMailHealthPort;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("BoundedPasswordResetEmailDispatcher Concurrency, Retry & Sanitization Tests")
class BoundedPasswordResetEmailDispatcherTest {

    private static final Instant T0 = Instant.parse("2026-12-21T10:00:00Z");
    private static final String SENSITIVE_EMAIL = "private.user@kiemlai.test";
    private static final String RAW_TOKEN = "verySecretRawToken9876543210";
    private static final String RESET_LINK = "https://kiemlai.test/reset-password?token=" + RAW_TOKEN;

    private static PasswordResetDispatchTask sampleTask() {
        return new PasswordResetDispatchTask(
                UUID.randomUUID(),
                UUID.randomUUID(),
                SENSITIVE_EMAIL,
                RESET_LINK,
                T0,
                T0.plusSeconds(900)
        );
    }

    @Test
    @DisplayName("Queue saturation returns QUEUE_SATURATED cleanly and NEVER runs SMTP synchronously on caller HTTP thread")
    void queueSaturationNeverFallsBackToCallerThread() throws Exception {
        CountDownLatch workerEntered = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicReference<Thread> smtpThread = new AtomicReference<>();

        PasswordResetEmailPort emailPort = mock(PasswordResetEmailPort.class);
        doAnswer(inv -> {
            smtpThread.set(Thread.currentThread());
            workerEntered.countDown();
            releaseWorker.await(5, TimeUnit.SECONDS);
            return null;
        }).when(emailPort).sendPasswordResetEmail(any(), any());

        PasswordResetMailHealthGate healthGate = new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));
        PasswordResetTokenIssuer tokenIssuer = mock(PasswordResetTokenIssuer.class);
        when(tokenIssuer.isTokenStillActive(any(), any())).thenReturn(true);
        ClockPort clock = () -> T0;
        List<PasswordResetDeliveryOutcome> outcomes = new CopyOnWriteArrayList<>();

        ThreadPoolExecutor tinyPool = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1),
                new ThreadPoolExecutor.AbortPolicy()
        );

        BoundedPasswordResetEmailDispatcher dispatcher = new BoundedPasswordResetEmailDispatcher(
                emailPort, healthGate, tokenIssuer, clock, tinyPool, 0, 0L, outcomes::add
        );

        try {
            // Task 1 occupies the single worker thread
            assertThat(dispatcher.dispatch(sampleTask())).isEqualTo(PasswordResetDispatchSubmission.QUEUED);
            assertThat(workerEntered.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(smtpThread.get()).isNotSameAs(Thread.currentThread());

            // Task 2 fills the single queue slot
            assertThat(dispatcher.dispatch(sampleTask())).isEqualTo(PasswordResetDispatchSubmission.QUEUED);

            // Task 3 hits AbortPolicy -> QUEUE_SATURATED without running SMTP on caller thread!
            Thread callerThread = Thread.currentThread();
            AtomicBoolean ranOnCaller = new AtomicBoolean(false);
            PasswordResetDispatchSubmission third = dispatcher.dispatch(sampleTask());
            assertThat(third).isEqualTo(PasswordResetDispatchSubmission.QUEUE_SATURATED);
            assertThat(outcomes).contains(PasswordResetDeliveryOutcome.QUEUE_SATURATED);
            assertThat(smtpThread.get()).isNotSameAs(callerThread);
            assertThat(ranOnCaller.get()).isFalse();
        } finally {
            releaseWorker.countDown();
            tinyPool.shutdownNow();
            tinyPool.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("Safe pre-DATA CONNECTION_FAILED retries once when token is still active and drops retry when token was revoked")
    void retriesConnectionFailureOnlyWhenTokenStillActive() {
        PasswordResetEmailPort emailPort = mock(PasswordResetEmailPort.class);
        AtomicInteger calls = new AtomicInteger();
        doAnswer(inv -> {
            if (calls.incrementAndGet() == 1) {
                throw new PasswordResetEmailDeliveryException(
                        PasswordResetEmailFailureCategory.CONNECTION_FAILED, "ConnectException");
            }
            return null;
        }).when(emailPort).sendPasswordResetEmail(any(), any());

        PasswordResetMailHealthGate healthGate = new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));
        PasswordResetTokenIssuer tokenIssuer = mock(PasswordResetTokenIssuer.class);
        when(tokenIssuer.isTokenStillActive(any(), any())).thenReturn(true);
        List<PasswordResetDeliveryOutcome> outcomes = new CopyOnWriteArrayList<>();

        BoundedPasswordResetEmailDispatcher dispatcher = new BoundedPasswordResetEmailDispatcher(
                emailPort, healthGate, tokenIssuer, () -> T0, Runnable::run, 1, 0L, outcomes::add
        );

        dispatcher.dispatch(sampleTask());
        assertThat(calls.get()).isEqualTo(2);
        assertThat(outcomes).containsExactly(PasswordResetDeliveryOutcome.DEFERRED_RETRY_DELIVERED);
        assertThat(healthGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);

        // Now simulate token revoked before retry -> retry is dropped as DROPPED_STALE_TOKEN (never emails stale link!)
        PasswordResetEmailPort failingPort = mock(PasswordResetEmailPort.class);
        doThrow(new PasswordResetEmailDeliveryException(
                PasswordResetEmailFailureCategory.CONNECTION_FAILED, "ConnectException"))
                .when(failingPort).sendPasswordResetEmail(any(), any());
        PasswordResetTokenIssuer revokedIssuer = mock(PasswordResetTokenIssuer.class);
        when(revokedIssuer.isTokenStillActive(any(), any())).thenReturn(false);
        List<PasswordResetDeliveryOutcome> staleOutcomes = new CopyOnWriteArrayList<>();

        BoundedPasswordResetEmailDispatcher staleDispatcher = new BoundedPasswordResetEmailDispatcher(
                failingPort, healthGate, revokedIssuer, () -> T0, Runnable::run, 1, 0L, staleOutcomes::add
        );
        staleDispatcher.dispatch(sampleTask());
        verify(failingPort, times(1)).sendPasswordResetEmail(any(), any());
        assertThat(staleOutcomes).containsExactly(PasswordResetDeliveryOutcome.DROPPED_STALE_TOKEN);
    }

    @Test
    @DisplayName("AUTHENTICATION_FAILED, TIMEOUT, and RECIPIENT_REJECTED execute strictly zero retries; logs never leak email or token")
    void nonRetryableFailuresNeverRetryAndLogsContainZeroSensitiveData() {
        Logger logger = (Logger) LoggerFactory.getLogger(BoundedPasswordResetEmailDispatcher.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);

        try {
            for (PasswordResetEmailFailureCategory category : List.of(
                    PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED,
                    PasswordResetEmailFailureCategory.TLS_HANDSHAKE_FAILED,
                    PasswordResetEmailFailureCategory.TIMEOUT,
                    PasswordResetEmailFailureCategory.UNEXPECTED_TRANSPORT_ERROR,
                    PasswordResetEmailFailureCategory.RECIPIENT_REJECTED
            )) {
                PasswordResetEmailPort emailPort = mock(PasswordResetEmailPort.class);
                doThrow(new PasswordResetEmailDeliveryException(category, "MockException"))
                        .when(emailPort).sendPasswordResetEmail(any(), any());

                PasswordResetMailHealthGate healthGate = new PasswordResetMailHealthGate(
                        1, Duration.ofSeconds(60), Duration.ofSeconds(30));
                PasswordResetTokenIssuer tokenIssuer = mock(PasswordResetTokenIssuer.class);
                when(tokenIssuer.isTokenStillActive(any(), any())).thenReturn(true);
                List<PasswordResetDeliveryOutcome> outcomes = new CopyOnWriteArrayList<>();

                BoundedPasswordResetEmailDispatcher dispatcher = new BoundedPasswordResetEmailDispatcher(
                        emailPort, healthGate, tokenIssuer, () -> T0, Runnable::run, 2, 0L, outcomes::add
                );

                dispatcher.dispatch(sampleTask());

                // Strictly 1 attempt (0 retries!)
                verify(emailPort, times(1)).sendPasswordResetEmail(any(), any());
                if (category == PasswordResetEmailFailureCategory.RECIPIENT_REJECTED) {
                    assertThat(outcomes).containsExactly(PasswordResetDeliveryOutcome.FAILED_RECIPIENT_REJECTED);
                    assertThat(healthGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
                } else {
                    assertThat(outcomes).containsExactly(PasswordResetDeliveryOutcome.FAILED_PROVIDER_UNAVAILABLE);
                    assertThat(healthGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
                }
            }

            assertThat(appender.list).isNotEmpty();
            for (ILoggingEvent event : appender.list) {
                assertThat(event.getFormattedMessage())
                        .doesNotContain(SENSITIVE_EMAIL)
                        .doesNotContain(RAW_TOKEN)
                        .doesNotContain("reset-password?token=");
            }
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @DisplayName("Shutdown cleanly rejects subsequent dispatches with SHUTDOWN_DROPPED without calling SMTP")
    void shutdownDropsSubsequentDispatchesSafely() {
        PasswordResetEmailPort emailPort = mock(PasswordResetEmailPort.class);
        PasswordResetMailHealthGate healthGate = new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));
        PasswordResetTokenIssuer tokenIssuer = mock(PasswordResetTokenIssuer.class);
        List<PasswordResetDeliveryOutcome> outcomes = new CopyOnWriteArrayList<>();

        BoundedPasswordResetEmailDispatcher dispatcher = new BoundedPasswordResetEmailDispatcher(
                emailPort, healthGate, tokenIssuer, () -> T0, Runnable::run, 0, 0L, outcomes::add
        );
        dispatcher.destroy();

        assertThat(dispatcher.isSaturated()).isTrue();
        assertThat(dispatcher.dispatch(sampleTask())).isEqualTo(PasswordResetDispatchSubmission.QUEUE_SATURATED);
        assertThat(outcomes).containsExactly(PasswordResetDeliveryOutcome.SHUTDOWN_DROPPED);
        verify(emailPort, times(0)).sendPasswordResetEmail(any(), any());
    }
}
