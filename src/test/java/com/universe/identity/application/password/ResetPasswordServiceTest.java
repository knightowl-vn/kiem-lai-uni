package com.universe.identity.application.password;

import com.universe.identity.application.ports.PasswordHasherPort;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.identity.application.ports.UserRepositoryPort;
import com.universe.identity.domain.Email;
import com.universe.identity.domain.PasswordResetToken;
import com.universe.identity.domain.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("ResetPasswordService (AUTH-SEC02)")
class ResetPasswordServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");
    private static final String RAW_TOKEN = "synthetic-reset-token-abc123xyz789";

    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final PasswordHasherPort passwordHasher = new PasswordHasherPort() {
        @Override
        public String hash(String rawPassword) {
            return encoder.encode(rawPassword);
        }

        @Override
        public boolean verify(String rawPassword, String passwordHash) {
            return encoder.matches(rawPassword, passwordHash);
        }
    };
    private final PasswordPolicy passwordPolicy = new PasswordPolicy();
    private final PasswordUpdater passwordUpdater = new PasswordUpdater(passwordHasher);
    private final PasswordResetTokenHasher tokenHasher = new PasswordResetTokenHasher();

    private UserRepositoryPort userRepository;
    private AtomicInMemoryTokenRepo tokenRepository;
    private ResetPasswordService service;

    private UUID userId;
    private User localUser;
    private PasswordResetToken activeToken;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepositoryPort.class);
        tokenRepository = new AtomicInMemoryTokenRepo();
        service = new ResetPasswordService(
                tokenRepository,
                userRepository,
                passwordHasher,
                passwordPolicy,
                passwordUpdater,
                tokenHasher,
                () -> NOW
        );

        userId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        localUser = User.createLocal(
                userId,
                new Email("reader@example.test"),
                passwordHasher.hash("OldStrong1"),
                "Test Reader",
                "test_reader",
                NOW.minusSeconds(3600)
        );
        activeToken = new PasswordResetToken(
                UUID.randomUUID(),
                userId,
                tokenHasher.hash(RAW_TOKEN),
                NOW.plusSeconds(900),
                NOW.minusSeconds(60),
                "127.0.0.1",
                "TestAgent",
                null,
                null
        );
        tokenRepository.seed(activeToken);
        when(userRepository.findById(userId)).thenReturn(Optional.of(localUser));
    }

    @Test
    @DisplayName("valid reset updates password hash, marks token used atomically, revokes sibling tokens, and rejects replay")
    void validResetUpdatesHashAndRejectsReplay() {
        String oldHash = localUser.getPasswordHash();
        PasswordResetToken sibling = new PasswordResetToken(
                UUID.randomUUID(),
                userId,
                tokenHasher.hash("sibling-token-xyz"),
                NOW.plusSeconds(900),
                NOW.minusSeconds(30),
                "127.0.0.1",
                "TestAgent",
                null,
                null
        );
        tokenRepository.seed(sibling);

        assertThat(service.isTokenValid(RAW_TOKEN)).isTrue();

        String error = service.resetPassword(RAW_TOKEN, "NewStrong2", "NewStrong2");

        assertThat(error).isNull();
        assertThat(localUser.getPasswordHash()).isNotEqualTo(oldHash);
        assertThat(passwordHasher.verify("NewStrong2", localUser.getPasswordHash())).isTrue();
        assertThat(passwordHasher.verify("OldStrong1", localUser.getPasswordHash())).isFalse();
        assertThat(service.isTokenValid(RAW_TOKEN)).isFalse();
        assertThat(sibling.getRevokedAt()).isEqualTo(NOW);

        // Replay must fail
        String replayError = service.resetPassword(RAW_TOKEN, "AnotherStrong3", "AnotherStrong3");
        assertThat(replayError).isNotNull();
        assertThat(passwordHasher.verify("NewStrong2", localUser.getPasswordHash())).isTrue();
    }

    @Test
    @DisplayName("two simultaneous reset submissions using the same valid token allow at most ONE winner")
    void simultaneousTokenConsumptionAllowsSingleWinner() throws Exception {
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger userSaves = new AtomicInteger();
        when(userRepository.findById(userId)).thenAnswer(inv -> {
            // Return distinct User copies so both threads pass validation and race into markUsedIfActive
            return Optional.of(User.createLocal(
                    userId,
                    new Email("reader@example.test"),
                    localUser.getPasswordHash(),
                    "Test Reader",
                    "test_reader",
                    NOW.minusSeconds(3600)
            ));
        });
        org.mockito.Mockito.doAnswer(inv -> {
            userSaves.incrementAndGet();
            return null;
        }).when(userRepository).save(org.mockito.ArgumentMatchers.any(User.class));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> t1 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return service.resetPassword(RAW_TOKEN, "WinnerPass1", "WinnerPass1");
            });
            Future<String> t2 = pool.submit(() -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return service.resetPassword(RAW_TOKEN, "LoserPass2", "LoserPass2");
            });

            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<String> outcomes = List.of(
                    String.valueOf(t1.get(5, TimeUnit.SECONDS)),
                    String.valueOf(t2.get(5, TimeUnit.SECONDS))
            );
            long successes = outcomes.stream().filter("null"::equals).count();
            long rejections = outcomes.stream().filter(s -> !"null".equals(s)).count();

            assertThat(successes).isEqualTo(1);
            assertThat(rejections).isEqualTo(1);
            assertThat(userSaves.get()).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("rejects reusing the same password without consuming the token")
    void rejectsSamePasswordWithoutConsumingToken() {
        String error = service.resetPassword(RAW_TOKEN, "OldStrong1", "OldStrong1");

        assertThat(error).isEqualTo("Mật khẩu mới phải khác mật khẩu hiện tại.");
        assertThat(service.isTokenValid(RAW_TOKEN)).isTrue();
    }

    @Test
    @DisplayName("Google-only account without prior passwordHash can set a password via reset token")
    void googleOnlyAccountTransitionsFromNullPasswordHash() {
        UUID googleUserId = UUID.fromString("22222222-2222-2222-2222-222222222222");
        User googleUser = User.createGoogle(
                googleUserId,
                new Email("google-only@example.test"),
                "Google Reader",
                null,
                "google-sub-1",
                "google_reader",
                NOW.minusSeconds(3600)
        );
        assertThat(googleUser.getPasswordHash()).isNull();

        String googleTokenRaw = "google-reset-token-123";
        tokenRepository.seed(new PasswordResetToken(
                UUID.randomUUID(),
                googleUserId,
                tokenHasher.hash(googleTokenRaw),
                NOW.plusSeconds(900),
                NOW.minusSeconds(60),
                "127.0.0.1",
                "TestAgent",
                null,
                null
        ));
        when(userRepository.findById(googleUserId)).thenReturn(Optional.of(googleUser));

        String error = service.resetPassword(googleTokenRaw, "FreshGooglePass1", "FreshGooglePass1");

        assertThat(error).isNull();
        assertThat(googleUser.getPasswordHash()).isNotBlank();
        assertThat(passwordHasher.verify("FreshGooglePass1", googleUser.getPasswordHash())).isTrue();
    }

    private static final class AtomicInMemoryTokenRepo implements PasswordResetTokenRepositoryPort {
        private final Map<UUID, PasswordResetToken> byId = new ConcurrentHashMap<>();

        void seed(PasswordResetToken token) {
            byId.put(token.getId(), token);
        }

        @Override
        public Optional<PasswordResetToken> findActiveByTokenHash(String tokenHash) {
            return byId.values().stream()
                    .filter(t -> t.getTokenHash().equals(tokenHash) && t.isUsable(NOW))
                    .findFirst();
        }

        @Override
        public void save(PasswordResetToken token) {
            byId.put(token.getId(), token);
        }

        @Override
        public synchronized boolean markUsedIfActive(UUID tokenId, Instant usedAt) {
            PasswordResetToken token = byId.get(tokenId);
            if (token == null || !token.isUsable(usedAt)) {
                return false;
            }
            token.markUsed(usedAt);
            return true;
        }

        @Override
        public void revokeAllActiveByUserId(UUID uid, Instant revokedAt) {
            byId.values().stream()
                    .filter(t -> t.getUserId().equals(uid) && t.isUsable(revokedAt))
                    .forEach(t -> t.revoke(revokedAt));
        }
    }
}
