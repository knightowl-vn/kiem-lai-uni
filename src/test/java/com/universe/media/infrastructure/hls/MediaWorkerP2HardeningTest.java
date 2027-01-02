package com.universe.media.infrastructure.hls;

import com.universe.media.application.hls.HlsStorageHealthGate;
import com.universe.media.application.hls.MediaUploadTokenService;
import com.universe.media.application.ports.MediaWorkerNodeRepositoryPort;
import com.universe.media.domain.MediaWorkerNode;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Focused regression tests for DEF-P2-01 (32-char upload signing secret minimum) and
 * DEF-P2-07 (truthful UNKNOWN -> HEALTHY -> DEGRADED_OPEN R2 telemetry in Worker heartbeats).
 */
@DisplayName("DEF-P2-01 & DEF-P2-07: Upload Secret Minimum & Truthful R2 Health Heartbeat")
class MediaWorkerP2HardeningTest {

    @Test
    @DisplayName("DEF-P2-01: MediaUploadTokenService rejects signing secrets shorter than 32 characters")
    void rejectsUploadSigningSecretShorterThan32Characters() {
        MediaWorkerNodeProperties shortSecretProps = new MediaWorkerNodeProperties(
                "MEDIA_WORKER", "worker-kali-01", "Kali Worker", "java25-boot421", "worker-kali-01-sources",
                true, Duration.ofSeconds(30), Duration.ofSeconds(90), Duration.ofSeconds(180),
                false, 1, Duration.ofSeconds(2),
                true, "https://media.kiemlaiuni.com", "too-short-24-char-secret", Duration.ofMinutes(60),
                "tmp-in", 16_777_216L, 21_474_836_480L, 64_424_509_440L,
                10_737_418_240L, 10_737_418_240L, 2, 2, Duration.ofHours(24),
                "http://localhost:8080"
        );
        ClockPort clock = () -> Instant.parse("2026-12-29T10:00:00Z");
        MediaUploadTokenService service = new MediaUploadTokenService(shortSecretProps, clock);

        assertThat(service.isSigningConfigured()).isFalse();
        assertThatThrownBy(() -> service.mintToken(
                UUID.randomUUID(), "admin", UUID.randomUUID(), UUID.randomUUID(),
                "worker-kali-01", "worker-kali-01-sources", 4096L
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("minimum 32 characters");
    }

    @Test
    @DisplayName("DEF-P2-07: Heartbeat reports UNKNOWN on fresh boot, HEALTHY only after verified R2 success, DEGRADED_OPEN when tripped")
    void heartbeatReportsTruthfulUnknownUntilR2VerifiedThenHealthyAndDegradedOpen() {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-29T10:00:00Z"));
        ClockPort clock = nowRef::get;
        HlsStorageHealthGate gate = new HlsStorageHealthGate(clock);

        MediaWorkerNodeRepositoryPort repo = mock(MediaWorkerNodeRepositoryPort.class);
        when(repo.upsert(any(MediaWorkerNode.class))).thenAnswer(inv -> inv.getArgument(0));

        MediaWorkerNodeProperties props = new MediaWorkerNodeProperties(
                "MEDIA_WORKER", "worker-kali-01", "Kali Worker", "java25-boot421", "worker-kali-01-sources",
                true, Duration.ofSeconds(30), Duration.ofSeconds(90), Duration.ofSeconds(180),
                false, 1, Duration.ofSeconds(2),
                true, "https://media.kiemlaiuni.com", "a-very-strong-32-character-signing-secret-1234", Duration.ofMinutes(60),
                "tmp-in", 16_777_216L, 21_474_836_480L, 64_424_509_440L,
                10_737_418_240L, 10_737_418_240L, 2, 2, Duration.ofHours(24),
                "http://localhost:8080"
        );

        MediaWorkerNodeHeartbeatService heartbeat = new MediaWorkerNodeHeartbeatService(
                props, repo, clock,
                emptyProvider(), providerOf(gate), emptyProvider(), emptyProvider(), emptyProvider()
        );

        // 1. Fresh boot before any R2 call -> MUST report UNKNOWN with null r2HealthObservedAt
        MediaWorkerNode fresh = heartbeat.publishHeartbeatOnce();
        assertThat(fresh.r2HealthState()).isEqualTo("UNKNOWN");
        assertThat(fresh.r2HealthObservedAt()).isNull();

        // 2. After an actual R2 operation succeeds -> MUST report HEALTHY with exact observation timestamp
        Instant verifiedAt = Instant.parse("2026-12-29T10:01:30Z");
        nowRef.set(verifiedAt);
        gate.recordSuccess();
        nowRef.set(Instant.parse("2026-12-29T10:02:00Z"));
        MediaWorkerNode healthy = heartbeat.publishHeartbeatOnce();
        assertThat(healthy.r2HealthState()).isEqualTo("HEALTHY");
        assertThat(healthy.r2HealthObservedAt()).isEqualTo(verifiedAt);

        // 3. When R2 breaker trips -> MUST report DEGRADED_OPEN with reason
        nowRef.set(Instant.parse("2026-12-29T10:03:00Z"));
        gate.recordAuthorizationFailure("HTTP 403 InvalidAccessKeyId");
        MediaWorkerNode degraded = heartbeat.publishHeartbeatOnce();
        assertThat(degraded.r2HealthState()).isEqualTo("DEGRADED_OPEN");
        assertThat(degraded.r2HealthReason()).contains("403");
    }

    private static <T> ObjectProvider<T> emptyProvider() {
        return providerOf(null);
    }

    private static <T> ObjectProvider<T> providerOf(T instance) {
        return new ObjectProvider<>() {
            @Override public T getObject(Object... args) { return instance; }
            @Override public T getIfAvailable() { return instance; }
            @Override public T getIfUnique() { return instance; }
            @Override public T getObject() { return instance; }
        };
    }
}
