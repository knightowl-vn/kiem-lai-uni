package com.universe.identity.infrastructure.email;

import com.universe.identity.application.ports.PasswordResetEmailFailureCategory;
import com.universe.identity.application.ports.PasswordResetMailHealthPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PasswordResetMailHealthGate State-Machine Tests")
class PasswordResetMailHealthGateTest {

    private static final Instant T0 = Instant.parse("2026-12-21T10:00:00Z");

    @Test
    @DisplayName("AUTHENTICATION_FAILED and CONFIGURATION_ERROR immediately open the gate from HEALTHY -> UNAVAILABLE")
    void authFailureImmediatelyOpensGate() {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));

        assertThat(gate.tryAcquireAvailability(T0).available()).isTrue();
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0);

        PasswordResetMailHealthPort.Snapshot snap = gate.getSnapshot();
        assertThat(snap.state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(snap.lastFailureCategory()).isEqualTo(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED);
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(30)).available()).isFalse();
    }

    @Test
    @DisplayName("Transient transport/timeout failures open the gate after reaching failureThreshold")
    void transientFailuresOpenAfterThreshold() {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));

        gate.recordProviderFailure(PasswordResetEmailFailureCategory.CONNECTION_FAILED, T0);
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(1)).available()).isTrue();

        gate.recordProviderFailure(PasswordResetEmailFailureCategory.TIMEOUT, T0.plusSeconds(2));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(10)).available()).isFalse();
    }

    @Test
    @DisplayName("RECIPIENT_REJECTED never opens the global provider health gate")
    void recipientRejectedNeverOpensGlobalGate() {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(1, Duration.ofSeconds(60), Duration.ofSeconds(30));

        for (int i = 0; i < 10; i++) {
            gate.recordProviderFailure(PasswordResetEmailFailureCategory.RECIPIENT_REJECTED, T0.plusSeconds(i));
        }

        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        assertThat(gate.getSnapshot().consecutiveFailures()).isZero();
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(11)).available()).isTrue();
    }

    @Test
    @DisplayName("UNAVAILABLE transitions to single-flight PROBING after openDuration, blocks concurrent callers, and recovers on success or reopens on failure")
    void halfOpenSingleFlightProbeLifecycle() {
        PasswordResetMailHealthGate gate = new PasswordResetMailHealthGate(2, Duration.ofSeconds(60), Duration.ofSeconds(30));
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED, T0);

        // Before 60s -> blocked
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(59)).available()).isFalse();

        // At 60s -> single-flight probe permit granted
        PasswordResetMailHealthPort.AvailabilityPermit probe1 = gate.tryAcquireAvailability(T0.plusSeconds(60));
        assertThat(probe1.available()).isTrue();
        assertThat(probe1.probeClaimed()).isTrue();
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.PROBING);

        // Second concurrent request while probe is in-flight -> blocked (prevents thundering herd)
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(61)).available()).isFalse();

        // Probe fails -> immediately re-opens for another 60s
        gate.recordProviderFailure(PasswordResetEmailFailureCategory.CONNECTION_FAILED, T0.plusSeconds(62));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(100)).available()).isFalse();

        // After second cooldown -> probe claimed, then unused (e.g. nonexistent user) -> released cleanly
        PasswordResetMailHealthPort.AvailabilityPermit probe2 = gate.tryAcquireAvailability(T0.plusSeconds(123));
        assertThat(probe2.available()).isTrue();
        assertThat(probe2.probeClaimed()).isTrue();
        gate.releaseUnusedProbe(T0.plusSeconds(123));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);

        // Next real candidate can immediately probe without waiting another 60s
        PasswordResetMailHealthPort.AvailabilityPermit probe3 = gate.tryAcquireAvailability(T0.plusSeconds(124));
        assertThat(probe3.available()).isTrue();
        assertThat(probe3.probeClaimed()).isTrue();

        // Probe succeeds -> HEALTHY
        gate.recordSuccess(T0.plusSeconds(125));
        assertThat(gate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.HEALTHY);
        assertThat(gate.getSnapshot().consecutiveFailures()).isZero();
        assertThat(gate.tryAcquireAvailability(T0.plusSeconds(126)).probeClaimed()).isFalse();
    }

    @Test
    @DisplayName("Incomplete static mail configuration initializes permanently UNAVAILABLE without touching network")
    void incompleteStaticConfigurationStartsUnavailable() {
        PasswordResetMailHealthGate blankPasswordGate = new PasswordResetMailHealthGate(
                2, 60, 30,
                "smtp.gmail.com", "user@example.test", "   ", "user@example.test", true
        );

        assertThat(blankPasswordGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(blankPasswordGate.getSnapshot().lastFailureCategory())
                .isEqualTo(PasswordResetEmailFailureCategory.CONFIGURATION_ERROR);
        assertThat(blankPasswordGate.tryAcquireAvailability(T0).available()).isFalse();
        assertThat(blankPasswordGate.tryAcquireAvailability(T0.plusSeconds(3600)).available()).isFalse();

        PasswordResetMailHealthGate bareSenderGate = new PasswordResetMailHealthGate(
                2, 60, 30,
                "smtp.resend.com", "resend", "synthetic-key", "resend", true
        );
        assertThat(bareSenderGate.getSnapshot().state()).isEqualTo(PasswordResetMailHealthPort.State.UNAVAILABLE);
        assertThat(bareSenderGate.getSnapshot().lastFailureCategory())
                .isEqualTo(PasswordResetEmailFailureCategory.CONFIGURATION_ERROR);
    }
}
