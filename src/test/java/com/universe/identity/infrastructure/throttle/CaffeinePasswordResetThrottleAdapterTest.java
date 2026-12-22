package com.universe.identity.infrastructure.throttle;

import com.universe.identity.application.ports.PasswordResetThrottleDecision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("CaffeinePasswordResetThrottleAdapter Deterministic & Concurrency Tests")
class CaffeinePasswordResetThrottleAdapterTest {

    private static final Instant T0 = Instant.parse("2026-12-21T10:00:00Z");

    private CaffeinePasswordResetThrottleAdapter adapter;

    @BeforeEach
    void setUp() {
        adapter = new CaffeinePasswordResetThrottleAdapter(
                Duration.ofSeconds(60),
                5,
                Duration.ofMinutes(15),
                10,
                Duration.ofMinutes(5)
        );
    }

    @Test
    @DisplayName("Per-email 60s cooldown normalizes case/whitespace and re-allows cleanly after cooldown elapses")
    void enforcesPerEmailCooldown() {
        assertThat(adapter.checkAndRecordEmail("User@Example.COM", T0).allowed()).isTrue();

        PasswordResetThrottleDecision suppressed = adapter.checkAndRecordEmail("  user@example.com ", T0.plusSeconds(15));
        assertThat(suppressed.allowed()).isFalse();
        assertThat(suppressed.reason()).isEqualTo(PasswordResetThrottleDecision.Reason.EMAIL_COOLDOWN);
        assertThat(suppressed.retryAfterSeconds()).isEqualTo(45L);

        // Still suppressed at 59s
        assertThat(adapter.checkAndRecordEmail("user@example.com", T0.plusSeconds(59)).allowed()).isFalse();

        // Allowed again at exactly 60s
        assertThat(adapter.checkAndRecordEmail("user@example.com", T0.plusSeconds(60)).allowed()).isTrue();
    }

    @Test
    @DisplayName("Per-email rolling window caps at 5 requests per 15 minutes even when respecting 60s cooldowns")
    void enforcesPerEmailRollingWindowCap() {
        for (int i = 0; i < 5; i++) {
            Instant at = T0.plusSeconds(i * 65L);
            assertThat(adapter.checkAndRecordEmail("reader@example.test", at).allowed())
                    .as("Allowed attempt %d", i + 1)
                    .isTrue();
        }

        // 6th request after 65s cooldown (at T0 + 325s) -> rejected by 15m rolling window cap
        PasswordResetThrottleDecision sixth = adapter.checkAndRecordEmail("reader@example.test", T0.plusSeconds(325));
        assertThat(sixth.allowed()).isFalse();
        assertThat(sixth.reason()).isEqualTo(PasswordResetThrottleDecision.Reason.EMAIL_WINDOW_LIMITED);
        assertThat(sixth.retryAfterSeconds()).isGreaterThan(0L);

        // After 15m (901s) from oldest timestamp -> allowed again
        assertThat(adapter.checkAndRecordEmail("reader@example.test", T0.plusSeconds(901)).allowed()).isTrue();
    }

    @Test
    @DisplayName("Per-client-IP burst cap blocks after 10 requests in 5m while keeping other IPs independent")
    void enforcesPerIpBurstCapIndependently() {
        for (int i = 0; i < 10; i++) {
            assertThat(adapter.checkClientIp("198.51.100.10", T0.plusSeconds(i)).allowed()).isTrue();
        }

        PasswordResetThrottleDecision eleventh = adapter.checkClientIp("198.51.100.10", T0.plusSeconds(20));
        assertThat(eleventh.allowed()).isFalse();
        assertThat(eleventh.reason()).isEqualTo(PasswordResetThrottleDecision.Reason.IP_BURST_LIMITED);
        assertThat(eleventh.retryAfterSeconds()).isEqualTo(280L);

        // Independent IP is unaffected
        assertThat(adapter.checkClientIp("198.51.100.20", T0.plusSeconds(20)).allowed()).isTrue();

        // Original IP recovers after 5m window expires
        assertThat(adapter.checkClientIp("198.51.100.10", T0.plusSeconds(301)).allowed()).isTrue();
    }

    @Test
    @DisplayName("Concurrent duplicate email requests strictly allow only 1 and suppress 19 (prevents revocation storms)")
    void concurrentDuplicateEmailRequestsAllowStrictlyOne() throws Exception {
        int threads = 20;
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger denied = new AtomicInteger();
        List<Throwable> errors = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    PasswordResetThrottleDecision decision = adapter.checkAndRecordEmail("burst@example.test", T0);
                    if (decision.allowed()) {
                        allowed.incrementAndGet();
                    } else {
                        denied.incrementAndGet();
                    }
                } catch (Throwable t) {
                    errors.add(t);
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        pool.shutdownNow();

        assertThat(errors).isEmpty();
        assertThat(allowed.get()).isEqualTo(1);
        assertThat(denied.get()).isEqualTo(19);
    }

    @Test
    @DisplayName("Concurrent IP burst requests strictly allow 10 and deny 20")
    void concurrentIpBurstStrictlyAllowsTen() throws Exception {
        int threads = 30;
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger allowed = new AtomicInteger();
        AtomicInteger denied = new AtomicInteger();

        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    if (adapter.checkClientIp("203.0.113.5", T0).allowed()) {
                        allowed.incrementAndGet();
                    } else {
                        denied.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        pool.shutdownNow();

        assertThat(allowed.get()).isEqualTo(10);
        assertThat(denied.get()).isEqualTo(20);
    }
}
