package com.universe.identity.infrastructure.maintenance;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.universe.identity.application.password.CleanupPasswordResetTokensUseCase;
import com.universe.identity.application.password.PasswordResetTokenCleanupResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("PasswordResetTokenCleanupScheduler (AUTH-SEC02 / SEC-11)")
class PasswordResetTokenCleanupSchedulerTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withUserConfiguration(
                    IdentityMaintenanceSchedulingConfig.class,
                    PasswordResetTokenCleanupScheduler.class
            )
            .withBean(CleanupPasswordResetTokensUseCase.class, () -> mock(CleanupPasswordResetTokensUseCase.class));

    @Test
    @DisplayName("scheduler and scheduling config are DISABLED by default when property is absent")
    void disabledByDefaultWhenPropertyAbsent() {
        contextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(IdentityMaintenanceSchedulingConfig.class);
            assertThat(context).doesNotHaveBean(PasswordResetTokenCleanupScheduler.class);
        });
    }

    @Test
    @DisplayName("scheduler and scheduling config remain DISABLED when property is explicitly false")
    void disabledWhenPropertyFalse() {
        contextRunner
                .withPropertyValues("identity.password-reset.token-cleanup.schedule.enabled=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(IdentityMaintenanceSchedulingConfig.class);
                    assertThat(context).doesNotHaveBean(PasswordResetTokenCleanupScheduler.class);
                });
    }

    @Test
    @DisplayName("scheduler and scheduling config activate only when explicitly enabled")
    void enabledOnlyWhenPropertyTrue() {
        contextRunner
                .withPropertyValues(
                        "identity.password-reset.token-cleanup.schedule.enabled=true",
                        "identity.password-reset.token-cleanup.retention-hours=24",
                        "identity.password-reset.token-cleanup.batch-size=100",
                        "identity.password-reset.token-cleanup.max-batches-per-run=10"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(IdentityMaintenanceSchedulingConfig.class);
                    assertThat(context).hasSingleBean(PasswordResetTokenCleanupScheduler.class);
                });
    }

    @Test
    @DisplayName("catches database unavailability exceptions fail-safely without throwing")
    void catchesDatabaseFailureFailSafely() {
        CleanupPasswordResetTokensUseCase useCase = mock(CleanupPasswordResetTokensUseCase.class);
        when(useCase.execute(any(), anyInt(), anyInt()))
                .thenThrow(new RuntimeException("Simulated MySQL unavailable"));

        PasswordResetTokenCleanupScheduler scheduler =
                new PasswordResetTokenCleanupScheduler(useCase, 24, 100, 10);

        scheduler.runTokenCleanup();

        verify(useCase, times(1)).execute(Duration.ofHours(24), 100, 10);
    }

    @Test
    @DisplayName("sanitizes cleanup failure logs and never logs raw exception messages, SQL, or sensitive identifiers")
    void sanitizesFailureLogsWithoutLeakingRawExceptionMessage() {
        CleanupPasswordResetTokensUseCase useCase = mock(CleanupPasswordResetTokensUseCase.class);
        SQLException innerSql = new SQLException(
                "INNER_SECRET_SQL_BINDING token_hash=deadbeef0123456789 user@secret.example"
        );
        DataAccessResourceFailureException outer = new DataAccessResourceFailureException(
                "OUTER_SECRET_JDBC jdbc:mysql://aiven-secret-host:3306/prod?password=supersecret",
                innerSql
        );
        when(useCase.execute(any(), anyInt(), anyInt())).thenThrow(outer);

        Logger schedulerLogger = (Logger) LoggerFactory.getLogger(PasswordResetTokenCleanupScheduler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        schedulerLogger.addAppender(appender);

        try {
            PasswordResetTokenCleanupScheduler scheduler =
                    new PasswordResetTokenCleanupScheduler(useCase, 24, 100, 10);
            scheduler.runTokenCleanup();

            assertThat(appender.list)
                    .anySatisfy(event -> {
                        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                        assertThat(event.getFormattedMessage())
                                .contains("failureCategory=DATABASE_UNAVAILABLE")
                                .contains("exceptionType=DataAccessResourceFailureException")
                                .contains("rootCauseType=SQLException")
                                .doesNotContain("OUTER_SECRET_JDBC")
                                .doesNotContain("aiven-secret-host")
                                .doesNotContain("supersecret")
                                .doesNotContain("INNER_SECRET_SQL_BINDING")
                                .doesNotContain("deadbeef0123456789")
                                .doesNotContain("user@secret.example");
                        assertThat(event.getThrowableProxy()).isNull();
                    });

            // Also verify timeout classification without raw message exposure
            appender.list.clear();
            doThrow(new QueryTimeoutException("SENSITIVE_LOCK_QUERY_TEXT_999"))
                    .when(useCase).execute(any(), anyInt(), anyInt());
            scheduler.runTokenCleanup();

            assertThat(appender.list)
                    .anySatisfy(event -> {
                        assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                        assertThat(event.getFormattedMessage())
                                .contains("failureCategory=DATABASE_TIMEOUT")
                                .contains("exceptionType=QueryTimeoutException")
                                .doesNotContain("SENSITIVE_LOCK_QUERY_TEXT_999");
                        assertThat(event.getThrowableProxy()).isNull();
                    });
        } finally {
            schedulerLogger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    @DisplayName("single-flight guard skips overlapping trigger while a cleanup run is still in progress")
    void skipsOverlappingRunWithinSameJvm() throws Exception {
        CleanupPasswordResetTokensUseCase useCase = mock(CleanupPasswordResetTokensUseCase.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger invocations = new AtomicInteger();

        when(useCase.execute(any(), anyInt(), anyInt())).thenAnswer(invocation -> {
            invocations.incrementAndGet();
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new PasswordResetTokenCleanupResult(
                    Instant.parse("2026-12-21T04:15:00Z"),
                    1,
                    10,
                    10,
                    false,
                    false
            );
        });

        PasswordResetTokenCleanupScheduler scheduler =
                new PasswordResetTokenCleanupScheduler(useCase, 24, 100, 10);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = pool.submit(scheduler::runTokenCleanup);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            // Overlapping invocation must return immediately without calling useCase concurrently
            scheduler.runTokenCleanup();
            assertThat(invocations.get()).isEqualTo(1);

            release.countDown();
            first.get(5, TimeUnit.SECONDS);

            // Next sequential run succeeds once guard is released
            scheduler.runTokenCleanup();
            assertThat(invocations.get()).isEqualTo(2);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
