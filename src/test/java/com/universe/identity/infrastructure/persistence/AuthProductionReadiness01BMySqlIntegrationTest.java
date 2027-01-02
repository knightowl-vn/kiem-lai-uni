package com.universe.identity.infrastructure.persistence;

import com.universe.identity.application.password.CleanupPasswordResetTokensUseCase;
import com.universe.identity.application.password.PasswordResetTokenCleanupResult;
import com.universe.identity.application.password.PasswordResetTokenHasher;
import com.universe.identity.application.password.PasswordResetTokenIssuer;
import com.universe.identity.application.password.ResetPasswordService;
import com.universe.identity.application.ports.PasswordResetDispatchTask;
import com.universe.identity.application.ports.PasswordResetTokenCleanupBatchResult;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.identity.application.ports.UserRepositoryPort;
import com.universe.identity.application.registration.RegisterUserCommand;
import com.universe.identity.application.registration.RegisterUserUseCase;
import com.universe.identity.contracts.dto.UserDTO;
import com.universe.identity.domain.Email;
import com.universe.identity.domain.PasswordResetToken;
import com.universe.identity.domain.User;
import com.universe.identity.domain.exceptions.EmailAlreadyExistsException;
import com.universe.identity.infrastructure.maintenance.PasswordResetTokenCleanupScheduler;
import com.universe.shared.time.ClockPort;
import com.universe.test.TestDatabaseSupport;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doAnswer;

/**
 * AUTH-PRODUCTION-READINESS01B: Real MySQL 8.0.43 / InnoDB Integration Verification.
 *
 * <p>Uses the owner-authorized local loopback {@code kiemlai_test} schema exclusively,
 * validated strictly via {@link TestDatabaseSupport} before any reset or migration.
 * Never connects to Aiven, never sends SMTP, never calls Google OAuth, and keeps
 * {@code identity.password-reset.token-cleanup.schedule.enabled=false}.
 */
@EnabledIfEnvironmentVariable(named = "AUTH_PR01B_MYSQL_ENABLED", matches = "(?i)^true$")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("AUTH-PRODUCTION-READINESS01B Real MySQL 8 / InnoDB Verification")
class AuthProductionReadiness01BMySqlIntegrationTest {

    private static final String APPROVED_DB = "kiemlai_test";
    private static final Instant FIXED_BASE = Instant.parse("2026-12-23T04:00:00Z");
    private static final AtomicReference<Instant> TEST_CLOCK = new AtomicReference<>(FIXED_BASE);

    private static volatile boolean resetExecuted = false;

    @TestConfiguration
    static class DeterministicClockConfig {
        @Bean
        @Primary
        ClockPort pr01bClockPort() {
            return TEST_CLOCK::get;
        }
    }

    @DynamicPropertySource
    static void configureIsolatedLocalMySql(DynamicPropertyRegistry registry) {
        AuthProductionReadiness01BMySqlGuard.ValidatedTarget target =
                AuthProductionReadiness01BMySqlGuard.validateAndResolve();

        TestDatabaseSupport.validateDestructiveResetTarget(target.hostAndPort(), target.schema());

        if (!resetExecuted) {
            verifyExclusiveLocalAccessBeforeReset(target);
            TestDatabaseSupport.resetTestDatabase(target.schema());
            resetExecuted = true;
        }

        TestDatabaseSupport.configureDynamicProperties(registry);

        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 6);
        registry.add("spring.datasource.hikari.minimum-idle", () -> 1);
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.flyway.baseline-on-migrate", () -> false);
        registry.add("spring.flyway.validate-on-migrate", () -> true);
        registry.add("spring.flyway.clean-disabled", () -> true);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.open-in-view", () -> false);
        registry.add("identity.password-reset.token-cleanup.schedule.enabled", () -> false);
        registry.add("app.base-url", () -> "https://kiemlai.test.local");
        registry.add("security.remember-me.key", () -> "pr01b-synthetic-remember-me-key-only-000111");
        registry.add("spring.security.oauth2.client.registration.google.client-id", () -> "pr01b-synthetic-client-id");
        registry.add("spring.security.oauth2.client.registration.google.client-secret", () -> "pr01b-synthetic-client-secret");
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> 2525);
        registry.add("spring.mail.username", () -> "pr01b-disabled@example.test");
        registry.add("spring.mail.password", () -> "pr01b-synthetic-mail-disabled");
    }

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Flyway flyway;

    @Autowired
    private ResetPasswordService resetPasswordService;

    @Autowired
    private PasswordResetTokenIssuer tokenIssuer;

    @Autowired
    private PasswordResetTokenHasher tokenHasher;

    @Autowired
    private CleanupPasswordResetTokensUseCase cleanupUseCase;

    @Autowired
    private RegisterUserUseCase registerUserUseCase;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @MockitoSpyBean
    private UserRepositoryPort userRepositoryPort;

    @Autowired
    private SpringDataPasswordResetTokenJpaRepository tokenJpaRepository;

    @MockitoSpyBean
    private PasswordResetTokenRepositoryPort tokenRepositoryPort;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @AfterEach
    void resetClockAndSpies() {
        TEST_CLOCK.set(FIXED_BASE);
        Mockito.reset(userRepositoryPort, tokenRepositoryPort);
    }

    @AfterAll
    void cleanupSyntheticRowsAndExperimentalIndexes() {
        dropExperimentalIndexesIfPresent();
        int deletedOutbox = jdbcTemplate.update(
                "DELETE FROM integration_outbox_messages WHERE aggregate_id IN (SELECT id FROM identity_users WHERE email LIKE '%@pr01b.example.test')"
        );
        int deletedTokens = jdbcTemplate.update(
                "DELETE FROM identity_password_reset_tokens WHERE requested_ip LIKE '198.51.100.%' OR user_agent LIKE 'PR01B%'"
        );
        int deletedUsers = jdbcTemplate.update(
                "DELETE FROM identity_users WHERE email LIKE '%@pr01b.example.test'"
        );
        Integer remainingExp = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'identity_password_reset_tokens' AND INDEX_NAME LIKE 'idx_pr01b_%'",
                Integer.class
        );
        Integer remainingSynthTokens = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM identity_password_reset_tokens WHERE requested_ip LIKE '198.51.100.%' OR user_agent LIKE 'PR01B%'",
                Integer.class
        );
        Integer remainingSynthUsers = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM identity_users WHERE email LIKE '%@pr01b.example.test'",
                Integer.class
        );
        System.out.printf("PR01B_AFTER_ALL_CLEANUP: deletedOutbox=%d deletedTokens=%d deletedUsers=%d remainingSynthTokens=%d remainingSynthUsers=%d remainingExpIndexes=%d%n",
                deletedOutbox, deletedTokens, deletedUsers, remainingSynthTokens, remainingSynthUsers, remainingExp);
    }

    private static void verifyExclusiveLocalAccessBeforeReset(AuthProductionReadiness01BMySqlGuard.ValidatedTarget target) {
        String url = "jdbc:mysql://" + target.hostAndPort() + "/" + target.schema()
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";
        try (Connection conn = DriverManager.getConnection(url, target.user(), target.password());
             Statement stmt = conn.createStatement()) {
            try (ResultSet meta = stmt.executeQuery("SELECT VERSION(), @@hostname, @@port")) {
                if (meta.next()) {
                    String ver = meta.getString(1);
                    if (ver == null || !ver.startsWith("8.0.")) {
                        throw new IllegalStateException("Unexpected local MySQL version: " + ver);
                    }
                    System.out.printf("PR01B_PRE_RESET_SERVER: version=%s hostname=%s port=%d%n",
                            ver, meta.getString(2), meta.getInt(3));
                }
            }
            try (ResultSet proc = stmt.executeQuery(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.PROCESSLIST WHERE DB = '"
                            + APPROVED_DB + "' AND ID <> CONNECTION_ID()")) {
                if (proc.next() && proc.getInt(1) > 0) {
                    throw new IllegalStateException(
                            "PROD01B safety gate aborted reset: " + proc.getInt(1)
                                    + " other session(s) currently connected to " + APPROVED_DB + "."
                    );
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed pre-reset isolation verification on local " + APPROVED_DB, ex);
        }
    }

    @Test
    @Order(1)
    @DisplayName("Phase D: Canonical Flyway V1..V111 bootstrap, MySQL 8.0.43 metadata, InnoDB engine, DATETIME(6), indexes, scheduler dormant")
    void phaseD_canonicalFlywayV1ToV111AndInnoDbMetadata() {
        flyway.validate();
        MigrationInfo[] all = flyway.info().all();
        assertThat(all).hasSizeGreaterThanOrEqualTo(111);

        int maxVersion = 0;
        for (MigrationInfo mi : all) {
            assertThat(mi.getState()).isEqualTo(MigrationState.SUCCESS);
            maxVersion = Math.max(maxVersion, Integer.parseInt(mi.getVersion().getVersion()));
        }
        assertThat(maxVersion).isGreaterThanOrEqualTo(111);

        String dbVersion = jdbcTemplate.queryForObject("SELECT VERSION()", String.class);
        String currentDb = jdbcTemplate.queryForObject("SELECT DATABASE()", String.class);
        String txIso = jdbcTemplate.queryForObject("SELECT @@transaction_isolation", String.class);
        Integer lockTimeout = jdbcTemplate.queryForObject("SELECT @@innodb_lock_wait_timeout", Integer.class);
        assertThat(currentDb).isEqualTo(APPROVED_DB);
        assertThat(dbVersion).startsWith("8.0.");

        System.out.printf("PR01B_MYSQL_META: version=%s db=%s txIsolation=%s lockWaitTimeout=%ds flywayCount=%d maxVer=%d%n",
                dbVersion, currentDb, txIso, lockTimeout, all.length, maxVersion);

        List<Map<String, Object>> engines = jdbcTemplate.queryForList(
                "SELECT TABLE_NAME, ENGINE, TABLE_COLLATION FROM INFORMATION_SCHEMA.TABLES " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME IN ('identity_users', 'identity_password_reset_tokens') " +
                        "ORDER BY TABLE_NAME"
        );
        assertThat(engines).hasSize(2);
        for (Map<String, Object> row : engines) {
            assertThat(row.get("ENGINE")).isEqualTo("InnoDB");
            System.out.println("PR01B_TABLE_ENGINE: " + row);
        }

        List<Map<String, Object>> tsCols = jdbcTemplate.queryForList(
                "SELECT COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'identity_password_reset_tokens' " +
                        "AND DATA_TYPE = 'datetime' ORDER BY ORDINAL_POSITION"
        );
        assertThat(tsCols).hasSize(4);
        for (Map<String, Object> col : tsCols) {
            assertThat(col.get("COLUMN_TYPE")).isEqualTo("datetime(6)");
            System.out.println("PR01B_DATETIME_COL: " + col);
        }

        List<Map<String, Object>> indexes = jdbcTemplate.queryForList(
                "SELECT INDEX_NAME, NON_UNIQUE, SEQ_IN_INDEX, COLUMN_NAME FROM INFORMATION_SCHEMA.STATISTICS " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'identity_password_reset_tokens' " +
                        "ORDER BY INDEX_NAME, SEQ_IN_INDEX"
        );
        Set<String> indexNames = indexes.stream()
                .map(r -> String.valueOf(r.get("INDEX_NAME")))
                .collect(Collectors.toSet());
        assertThat(indexNames).contains("PRIMARY", "uq_identity_password_reset_tokens_token_hash", "fk_identity_password_reset_tokens_user");
        assertThat(indexNames).doesNotContain("expires_at", "used_at", "revoked_at");
        System.out.println("PR01B_TOKEN_INDEXES: " + indexes);

        // Confirm cleanup scheduler is strictly dormant
        assertThat(applicationContext.getBeansOfType(PasswordResetTokenCleanupScheduler.class)).isEmpty();
    }

    @Test
    @Order(2)
    @DisplayName("Test A: Concurrent reset-token consumption (10 iterations x 2 threads, real InnoDB row lock)")
    void testA_concurrentResetTokenConsumption() throws Exception {
        int iterations = 10;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < iterations; i++) {
                String email = "testa_" + i + "_" + UUID.randomUUID().toString().substring(0, 6) + "@pr01b.example.test";
                UUID userId = insertSyntheticUser(email, "InitialPass1");
                String rawToken = issueDirectToken(userId, FIXED_BASE, FIXED_BASE.plus(15, ChronoUnit.MINUTES), null, null);

                String passA = "WinnerPassA1_" + i;
                String passB = "WinnerPassB1_" + i;
                CyclicBarrier barrier = new CyclicBarrier(2);

                Future<String> f1 = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return resetPasswordService.resetPassword(rawToken, passA, passA);
                });
                Future<String> f2 = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return resetPasswordService.resetPassword(rawToken, passB, passB);
                });

                String r1 = f1.get(15, TimeUnit.SECONDS);
                String r2 = f2.get(15, TimeUnit.SECONDS);

                boolean r1Won = (r1 == null);
                boolean r2Won = (r2 == null);
                assertThat(r1Won ^ r2Won)
                        .as("Iteration %d must have exactly 1 winner (r1=%s, r2=%s)", i, r1, r2)
                        .isTrue();

                String winningPass = r1Won ? passA : passB;
                String loserPass = r1Won ? passB : passA;

                Map<String, Object> tokenRow = jdbcTemplate.queryForMap(
                        "SELECT used_at, revoked_at, persistence_version FROM identity_password_reset_tokens WHERE token_hash = ?",
                        tokenHasher.hash(rawToken)
                );
                assertThat(tokenRow.get("used_at")).isNotNull();
                assertThat(tokenRow.get("revoked_at")).isNull();
                assertThat(((Number) tokenRow.get("persistence_version")).longValue()).isEqualTo(1L);

                String storedHash = jdbcTemplate.queryForObject(
                        "SELECT password_hash FROM identity_users WHERE id = ?",
                        String.class,
                        userId.toString()
                );
                assertThat(passwordEncoder.matches(winningPass, storedHash)).isTrue();
                assertThat(passwordEncoder.matches(loserPass, storedHash)).isFalse();

                // Replay must fail
                String replay = resetPasswordService.resetPassword(rawToken, "ReplayPass1", "ReplayPass1");
                assertThat(replay).isNotNull();
            }
            System.out.println("PR01B_TEST_A: PASS iterations=" + iterations + " threadsPerIter=2 totalAttempts=" + (iterations * 2));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(3)
    @DisplayName("Test B: Password mutation rollback rolls back markUsedIfActive atomically; subsequent reset succeeds")
    void testB_passwordMutationRollbackAtomicity() {
        String email = "testb_" + UUID.randomUUID().toString().substring(0, 6) + "@pr01b.example.test";
        UUID userId = insertSyntheticUser(email, "RollbackInit1");
        String originalHash = jdbcTemplate.queryForObject(
                "SELECT password_hash FROM identity_users WHERE id = ?", String.class, userId.toString()
        );
        String rawToken = issueDirectToken(userId, FIXED_BASE, FIXED_BASE.plus(15, ChronoUnit.MINUTES), null, null);
        String secondToken = issueDirectToken(userId, FIXED_BASE, FIXED_BASE.plus(15, ChronoUnit.MINUTES), null, null);

        AtomicInteger saveCalls = new AtomicInteger(0);
        doAnswer(inv -> {
            if (saveCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("PR01B_CONTROLLED_SAVE_FAILURE");
            }
            return inv.callRealMethod();
        }).when(userRepositoryPort).save(any(User.class));

        assertThatThrownBy(() -> resetPasswordService.resetPassword(rawToken, "RollbackNew1", "RollbackNew1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("PR01B_CONTROLLED_SAVE_FAILURE");

        // Independent JDBC verification: BOTH token consumption and password hash rolled back
        Map<String, Object> tokenAfterRollback = jdbcTemplate.queryForMap(
                "SELECT used_at, revoked_at, persistence_version FROM identity_password_reset_tokens WHERE token_hash = ?",
                tokenHasher.hash(rawToken)
        );
        assertThat(tokenAfterRollback.get("used_at")).isNull();
        assertThat(tokenAfterRollback.get("revoked_at")).isNull();
        assertThat(((Number) tokenAfterRollback.get("persistence_version")).longValue()).isZero();

        Map<String, Object> secondAfterRollback = jdbcTemplate.queryForMap(
                "SELECT revoked_at FROM identity_password_reset_tokens WHERE token_hash = ?",
                tokenHasher.hash(secondToken)
        );
        assertThat(secondAfterRollback.get("revoked_at")).isNull();

        String hashAfterRollback = jdbcTemplate.queryForObject(
                "SELECT password_hash FROM identity_users WHERE id = ?", String.class, userId.toString()
        );
        assertThat(hashAfterRollback).isEqualTo(originalHash);

        // Clear fault injection -> retry succeeds cleanly and revokes second token
        Mockito.reset(userRepositoryPort);
        String successResult = resetPasswordService.resetPassword(rawToken, "RollbackNew1", "RollbackNew1");
        assertThat(successResult).isNull();

        String hashAfterSuccess = jdbcTemplate.queryForObject(
                "SELECT password_hash FROM identity_users WHERE id = ?", String.class, userId.toString()
        );
        assertThat(passwordEncoder.matches("RollbackNew1", hashAfterSuccess)).isTrue();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT used_at FROM identity_password_reset_tokens WHERE token_hash = ?",
                Timestamp.class, tokenHasher.hash(rawToken)
        )).isNotNull();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT revoked_at FROM identity_password_reset_tokens WHERE token_hash = ?",
                Timestamp.class, tokenHasher.hash(secondToken)
        )).isNotNull();
        System.out.println("PR01B_TEST_B: PASS rollbackVerified=true subsequentCommit=true");
    }

    @Test
    @Order(4)
    @DisplayName("Test C: Cleanup REQUIRES_NEW batch isolation keeps committed batch 1 when batch 2 fails")
    void testC_cleanupBatchRequiresNewTransactionIsolation() {
        jdbcTemplate.update("DELETE FROM identity_password_reset_tokens WHERE user_agent = 'PR01B_TEST_C'");
        String email = "testc_" + UUID.randomUUID().toString().substring(0, 6) + "@pr01b.example.test";
        UUID userId = insertSyntheticUser(email, "CleanupPass1");

        Instant oldCreated = FIXED_BASE.minus(48, ChronoUnit.HOURS);
        Instant oldExpires = oldCreated.plus(15, ChronoUnit.MINUTES);
        for (int i = 0; i < 25; i++) {
            insertRawTokenRow(UUID.randomUUID(), userId, oldCreated, oldExpires, null, null, "198.51.100.10", "PR01B_TEST_C");
        }

        AtomicInteger deleteBatchCalls = new AtomicInteger(0);
        doAnswer(inv -> {
            if (deleteBatchCalls.incrementAndGet() == 2) {
                throw new QueryTimeoutException("PR01B_SIMULATED_BATCH2_TIMEOUT");
            }
            return inv.callRealMethod();
        }).when(tokenRepositoryPort).deleteExpiredOrInactiveBatch(any(Instant.class), Mockito.anyInt());

        assertThatThrownBy(() -> cleanupUseCase.execute(Duration.ofHours(24), 10, 5))
                .isInstanceOf(QueryTimeoutException.class)
                .hasMessage("PR01B_SIMULATED_BATCH2_TIMEOUT");

        // Batch 1 (10 rows) MUST stay committed; Batch 2 rolled back -> 15 rows remain
        Integer remainingAfterFailure = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM identity_password_reset_tokens WHERE user_agent = 'PR01B_TEST_C'",
                Integer.class
        );
        assertThat(remainingAfterFailure).isEqualTo(15);

        // Clear fault and drain remaining 15 rows
        Mockito.reset(tokenRepositoryPort);
        PasswordResetTokenCleanupResult res = cleanupUseCase.execute(Duration.ofHours(24), 10, 5);
        assertThat(res.batchesExecuted()).isEqualTo(2);
        assertThat(res.totalDeleted()).isEqualTo(15);

        Integer remainingFinal = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM identity_password_reset_tokens WHERE user_agent = 'PR01B_TEST_C'",
                Integer.class
        );
        assertThat(remainingFinal).isZero();

        // Real post-DML rollback test within the same REQUIRES_NEW transaction
        List<String> rollbackIds = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            UUID id = UUID.randomUUID();
            rollbackIds.add(id.toString());
            insertRawTokenRow(id, userId, oldCreated, oldExpires, null, null, "198.51.100.10", "PR01B_TEST_C_RB");
        }
        TransactionTemplate requiresNewTx = new TransactionTemplate(transactionManager);
        requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Instant cutoff = FIXED_BASE.minus(24, ChronoUnit.HOURS);
        assertThatThrownBy(() -> requiresNewTx.execute(status -> {
            int deletedInTx = tokenJpaRepository.deleteExpiredOrInactiveByIds(rollbackIds, cutoff);
            assertThat(deletedInTx).isEqualTo(5);
            throw new IllegalStateException("PR01B_POST_DML_ROLLBACK");
        })).isInstanceOf(IllegalStateException.class)
                .hasMessage("PR01B_POST_DML_ROLLBACK");

        Integer survivingAfterPostDmlRollback = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM identity_password_reset_tokens WHERE user_agent = 'PR01B_TEST_C_RB'",
                Integer.class
        );
        assertThat(survivingAfterPostDmlRollback).isEqualTo(5);
        jdbcTemplate.update("DELETE FROM identity_password_reset_tokens WHERE user_agent = 'PR01B_TEST_C_RB'");
        System.out.println("PR01B_TEST_C: PASS initial=25 committedBeforeFail=10 remainingAfterFail=15 drained=15 postDmlRollbackPreserved=5");
    }

    @Test
    @Order(5)
    @DisplayName("Test D: Cleanup vs token consumption preserves active tokens and rechecks predicate on stale candidate IDs")
    void testD_cleanupVsTokenConsumptionRace() throws Exception {
        String email = "testd_" + UUID.randomUUID().toString().substring(0, 6) + "@pr01b.example.test";
        UUID userId = insertSyntheticUser(email, "RacePassD1");

        // Active valid token
        String activeRaw = issueDirectToken(userId, FIXED_BASE, FIXED_BASE.plus(15, ChronoUnit.MINUTES), null, null);
        UUID activeId = jdbcTemplate.queryForObject(
                "SELECT id FROM identity_password_reset_tokens WHERE token_hash = ?",
                (rs, rn) -> UUID.fromString(rs.getString(1)),
                tokenHasher.hash(activeRaw)
        );
        // Inside retention (12h old) -> MUST be preserved
        Instant insideCreated = FIXED_BASE.minus(12, ChronoUnit.HOURS);
        UUID insideId = UUID.randomUUID();
        insertRawTokenRow(insideId, userId, insideCreated, insideCreated.plus(15, ChronoUnit.MINUTES), null, null, "198.51.100.11", "PR01B_TEST_D");

        // Outside retention (30h old): expired, used, revoked -> MUST be deleted
        Instant outsideCreated = FIXED_BASE.minus(30, ChronoUnit.HOURS);
        UUID expiredOldId = UUID.randomUUID();
        UUID usedOldId = UUID.randomUUID();
        UUID revokedOldId = UUID.randomUUID();
        insertRawTokenRow(expiredOldId, userId, outsideCreated, outsideCreated.plus(15, ChronoUnit.MINUTES), null, null, "198.51.100.11", "PR01B_TEST_D");
        insertRawTokenRow(usedOldId, userId, outsideCreated, outsideCreated.plus(15, ChronoUnit.MINUTES), outsideCreated.plus(5, ChronoUnit.MINUTES), null, "198.51.100.11", "PR01B_TEST_D");
        insertRawTokenRow(revokedOldId, userId, outsideCreated, outsideCreated.plus(15, ChronoUnit.MINUTES), null, outsideCreated.plus(5, ChronoUnit.MINUTES), "198.51.100.11", "PR01B_TEST_D");

        // Stale candidate ID defense-in-depth check: passing active token ID into predicate-rechecking delete deletes 0 rows
        Integer staleDeleted = new TransactionTemplate(transactionManager).execute(status ->
                tokenJpaRepository.deleteExpiredOrInactiveByIds(
                        List.of(activeId.toString(), insideId.toString()),
                        FIXED_BASE.minus(24, ChronoUnit.HOURS)
                ));
        assertThat(staleDeleted).isZero();

        // Run cleanup concurrently with active token consumption
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            Future<PasswordResetTokenCleanupResult> fCleanup = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return cleanupUseCase.execute(Duration.ofHours(24), 50, 5);
            });
            Future<String> fReset = pool.submit(() -> {
                barrier.await(5, TimeUnit.SECONDS);
                return resetPasswordService.resetPassword(activeRaw, "RaceNewPassD2", "RaceNewPassD2");
            });

            PasswordResetTokenCleanupResult cleanupRes = fCleanup.get(15, TimeUnit.SECONDS);
            String resetRes = fReset.get(15, TimeUnit.SECONDS);
            assertThat(resetRes).isNull();
            assertThat(cleanupRes.totalDeleted()).isGreaterThanOrEqualTo(3);

            // Active token (now used inside retention window) & inside-retention token MUST survive
            Integer survivingActive = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM identity_password_reset_tokens WHERE id = ? AND used_at IS NOT NULL",
                    Integer.class, activeId.toString()
            );
            Integer survivingInside = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM identity_password_reset_tokens WHERE id = ?",
                    Integer.class, insideId.toString()
            );
            Integer remainingOld = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM identity_password_reset_tokens WHERE id IN (?, ?, ?)",
                    Integer.class, expiredOldId.toString(), usedOldId.toString(), revokedOldId.toString()
            );
            assertThat(survivingActive).isEqualTo(1);
            assertThat(survivingInside).isEqualTo(1);
            assertThat(remainingOld).isZero();
            System.out.println("PR01B_TEST_D: PASS staleDeleted=0 cleanupDeleted=" + cleanupRes.totalDeleted() + " activePreserved=true");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(6)
    @DisplayName("Test E: Concurrent cleanup vs reset-token issuance preserves newly issued tokens and revokes prior active tokens")
    void testE_cleanupVsTokenIssuanceRace() throws Exception {
        int iterations = 5;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < iterations; i++) {
                String email = "teste_" + i + "_" + UUID.randomUUID().toString().substring(0, 6) + "@pr01b.example.test";
                UUID userId = insertSyntheticUser(email, "IssuePassE1");
                Instant oldCreated = FIXED_BASE.minus(48, ChronoUnit.HOURS);
                for (int j = 0; j < 10; j++) {
                    insertRawTokenRow(UUID.randomUUID(), userId, oldCreated, oldCreated.plus(15, ChronoUnit.MINUTES), null, null, "198.51.100.12", "PR01B_TEST_E");
                }
                String priorActive = issueDirectToken(userId, FIXED_BASE.minus(5, ChronoUnit.MINUTES), FIXED_BASE.plus(10, ChronoUnit.MINUTES), null, null);

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Optional<PasswordResetDispatchTask>> fIssue = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return tokenIssuer.issueResetToken(new Email(email), "198.51.100.12", "PR01B_TEST_E_NEW", FIXED_BASE);
                });
                Future<PasswordResetTokenCleanupResult> fCleanup = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return cleanupUseCase.execute(Duration.ofHours(24), 50, 5);
                });

                Optional<PasswordResetDispatchTask> task = fIssue.get(15, TimeUnit.SECONDS);
                fCleanup.get(15, TimeUnit.SECONDS);
                assertThat(task).isPresent();

                String issuedRaw = task.get().resetLink().substring(task.get().resetLink().indexOf("token=") + 6);
                assertThat(resetPasswordService.isTokenValid(issuedRaw)).isTrue();
                assertThat(resetPasswordService.isTokenValid(priorActive)).isFalse();
            }
            System.out.println("PR01B_TEST_E: PASS iterations=" + iterations);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Order(7)
    @DisplayName("Test F: Deterministic concurrent unique-email registration race (5 iterations x 2 threads + outbox count check)")
    void testF_uniqueEmailRegistrationRace() throws Exception {
        int iterations = 5;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < iterations; i++) {
                String baseEmail = "testf_" + i + "_" + UUID.randomUUID().toString().substring(0, 6) + "@pr01b.example.test";
                String mixedCaseEmail = baseEmail.toUpperCase(java.util.Locale.ROOT);
                // Synchronize both threads right inside userRepositoryPort.save so both pass existsByEmail pre-check
                // and genuinely collide at MySQL uq_identity_users_email.
                CyclicBarrier saveBarrier = new CyclicBarrier(2);
                AtomicInteger saveAttempts = new AtomicInteger(0);
                doAnswer(inv -> {
                    saveAttempts.incrementAndGet();
                    saveBarrier.await(5, TimeUnit.SECONDS);
                    return inv.callRealMethod();
                }).when(userRepositoryPort).save(any(User.class));

                Future<String> f1 = pool.submit(() -> {
                    try {
                        UserDTO u = registerUserUseCase.execute(new RegisterUserCommand(baseEmail, "StrongReg1", "RegUserOne"));
                        return "CREATED:" + u.id();
                    } catch (EmailAlreadyExistsException ex) {
                        return "DUPLICATE";
                    }
                });
                Future<String> f2 = pool.submit(() -> {
                    try {
                        UserDTO u = registerUserUseCase.execute(new RegisterUserCommand(mixedCaseEmail, "StrongReg2", "RegUserTwo"));
                        return "CREATED:" + u.id();
                    } catch (EmailAlreadyExistsException ex) {
                        return "DUPLICATE";
                    }
                });

                List<String> results = List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));
                Mockito.reset(userRepositoryPort);

                long createdCount = results.stream().filter(s -> s.startsWith("CREATED:")).count();
                long dupCount = results.stream().filter("DUPLICATE"::equals).count();
                assertThat(createdCount).isEqualTo(1L);
                assertThat(dupCount).isEqualTo(1L);
                assertThat(saveAttempts.get()).isEqualTo(2);

                String createdId = results.stream()
                        .filter(s -> s.startsWith("CREATED:"))
                        .findFirst()
                        .orElseThrow()
                        .substring("CREATED:".length());

                Integer dbCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM identity_users WHERE email = ?", Integer.class, baseEmail
                );
                Integer outboxCount = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM integration_outbox_messages WHERE aggregate_id = ?", Integer.class, createdId
                );
                assertThat(dbCount).isEqualTo(1);
                assertThat(outboxCount).isEqualTo(1);
            }
            System.out.println("PR01B_TEST_F: PASS iterations=" + iterations + " threadsPerIter=2 saveBarrierExactAttempts=2 outboxPerWinner=1");
        } finally {
            Mockito.reset(userRepositoryPort);
            pool.shutdownNow();
        }
    }

    @Test
    @Order(8)
    @DisplayName("Test G: Token expiry 15-minute TTL, DATETIME(6) boundary precision, and cleanup retention cutoff")
    void testG_tokenExpiryAndDatetime6Precision() {
        String email = "testg_" + UUID.randomUUID().toString().substring(0, 6) + "@pr01b.example.test";
        UUID userId = insertSyntheticUser(email, "ExpiryPass1");
        Instant issuedAt = FIXED_BASE;
        Instant expiresAt = issuedAt.plus(15, ChronoUnit.MINUTES);
        String rawToken = issueDirectToken(userId, issuedAt, expiresAt, null, null);

        // 1ms before expiry -> VALID
        TEST_CLOCK.set(expiresAt.minusMillis(1));
        assertThat(resetPasswordService.isTokenValid(rawToken)).isTrue();

        // Exact expiry boundary -> INVALID (expires_at > now is false)
        TEST_CLOCK.set(expiresAt);
        assertThat(resetPasswordService.isTokenValid(rawToken)).isFalse();
        assertThat(resetPasswordService.resetPassword(rawToken, "TooLatePass1", "TooLatePass1")).isNotNull();

        // 1ms after expiry -> INVALID
        TEST_CLOCK.set(expiresAt.plusMillis(1));
        assertThat(resetPasswordService.isTokenValid(rawToken)).isFalse();

        // Retention cutoff boundary check (cutoff = now - 24h)
        Instant cutoff = FIXED_BASE.minus(24, ChronoUnit.HOURS);
        UUID justBeforeCutoff = UUID.randomUUID();
        UUID exactlyAtCutoff = UUID.randomUUID();
        UUID justAfterCutoff = UUID.randomUUID();
        insertRawTokenRow(justBeforeCutoff, userId, cutoff.minus(20, ChronoUnit.MINUTES), cutoff.minusMillis(1), null, null, "198.51.100.14", "PR01B_TEST_G");
        insertRawTokenRow(exactlyAtCutoff, userId, cutoff.minus(20, ChronoUnit.MINUTES), cutoff, null, null, "198.51.100.14", "PR01B_TEST_G");
        insertRawTokenRow(justAfterCutoff, userId, cutoff.minus(20, ChronoUnit.MINUTES), cutoff.plusMillis(1), null, null, "198.51.100.14", "PR01B_TEST_G");

        Integer deleted = new TransactionTemplate(transactionManager).execute(status ->
                tokenJpaRepository.deleteExpiredOrInactiveByIds(
                        List.of(justBeforeCutoff.toString(), exactlyAtCutoff.toString(), justAfterCutoff.toString()),
                        cutoff
                ));
        assertThat(deleted).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM identity_password_reset_tokens WHERE id = ?", Integer.class, justBeforeCutoff.toString())).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM identity_password_reset_tokens WHERE id = ?", Integer.class, exactlyAtCutoff.toString())).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM identity_password_reset_tokens WHERE id = ?", Integer.class, justAfterCutoff.toString())).isEqualTo(1);
        System.out.println("PR01B_TEST_G: PASS precision=DATETIME(6) ttl=15m cutoffStrictLessThanVerified=true");
    }

    @Test
    @Order(9)
    @DisplayName("Test H: Seed 10,000 synthetic token rows and capture real MySQL 8 EXPLAIN / EXPLAIN ANALYZE plans")
    void testH_realMySqlExplainAndExplainAnalyze() {
        seedSyntheticExplainDataset(10_000);
        jdbcTemplate.execute("ANALYZE TABLE identity_password_reset_tokens, identity_users");

        Instant cutoff = FIXED_BASE.minus(24, ChronoUnit.HOURS);
        String sampleHash = jdbcTemplate.queryForObject(
                "SELECT token_hash FROM identity_password_reset_tokens LIMIT 1", String.class
        );
        String sampleId = jdbcTemplate.queryForObject(
                "SELECT id FROM identity_password_reset_tokens LIMIT 1", String.class
        );
        String sampleEmail = jdbcTemplate.queryForObject(
                "SELECT email FROM identity_users WHERE email LIKE 'explain_%@pr01b.example.test' LIMIT 1", String.class
        );

        printExplain("EXPLAIN_findByTokenHash",
                "EXPLAIN SELECT id, user_id, token_hash, expires_at, used_at, revoked_at, created_at, persistence_version " +
                        "FROM identity_password_reset_tokens WHERE token_hash = ?", sampleHash);

        printExplain("EXPLAIN_markUsedIfActive",
                "EXPLAIN UPDATE identity_password_reset_tokens SET used_at = ?, persistence_version = persistence_version + 1 " +
                        "WHERE id = ? AND used_at IS NULL AND revoked_at IS NULL AND expires_at > ?",
                Timestamp.from(FIXED_BASE), sampleId, Timestamp.from(FIXED_BASE));

        printExplain("EXPLAIN_findExpiredOrInactiveTokenIds_BASELINE",
                "EXPLAIN SELECT id FROM identity_password_reset_tokens " +
                        "WHERE expires_at < ? OR (used_at IS NOT NULL AND used_at < ?) OR (revoked_at IS NOT NULL AND revoked_at < ?) " +
                        "ORDER BY created_at ASC, id ASC LIMIT 100",
                Timestamp.from(cutoff), Timestamp.from(cutoff), Timestamp.from(cutoff));

        printExplainAnalyze("EXPLAIN_ANALYZE_findExpiredOrInactiveTokenIds_BASELINE",
                "EXPLAIN ANALYZE SELECT id FROM identity_password_reset_tokens " +
                        "WHERE expires_at < ? OR (used_at IS NOT NULL AND used_at < ?) OR (revoked_at IS NOT NULL AND revoked_at < ?) " +
                        "ORDER BY created_at ASC, id ASC LIMIT 100",
                Timestamp.from(cutoff), Timestamp.from(cutoff), Timestamp.from(cutoff));

        printExplain("EXPLAIN_deleteExpiredOrInactiveByIds",
                "EXPLAIN DELETE FROM identity_password_reset_tokens WHERE id IN (?, ?) " +
                        "AND (expires_at < ? OR (used_at IS NOT NULL AND used_at < ?) OR (revoked_at IS NOT NULL AND revoked_at < ?))",
                sampleId, UUID.randomUUID().toString(), Timestamp.from(cutoff), Timestamp.from(cutoff), Timestamp.from(cutoff));

        printExplain("EXPLAIN_findRequestSessionByEmail",
                "EXPLAIN SELECT id, email, display_name, avatar_url, public_handle, status, role, password_hash " +
                        "FROM identity_users WHERE email = ?", sampleEmail);
    }

    @Test
    @Order(10)
    @DisplayName("Test I: Fixture-only index strategy evaluation on 10,000 synthetic rows (experimental DDL dropped in finally)")
    void testI_indexStrategyEvaluationFixtureOnly() {
        Instant cutoff = FIXED_BASE.minus(24, ChronoUnit.HOURS);
        String selectSql = "SELECT id FROM identity_password_reset_tokens " +
                "WHERE expires_at < ? OR (used_at IS NOT NULL AND used_at < ?) OR (revoked_at IS NOT NULL AND revoked_at < ?) " +
                "ORDER BY created_at ASC, id ASC LIMIT 100";

        String unionSql = "SELECT id FROM (" +
                "  SELECT id, created_at FROM identity_password_reset_tokens WHERE expires_at < ? " +
                "  UNION " +
                "  SELECT id, created_at FROM identity_password_reset_tokens WHERE used_at IS NOT NULL AND used_at < ? " +
                "  UNION " +
                "  SELECT id, created_at FROM identity_password_reset_tokens WHERE revoked_at IS NOT NULL AND revoked_at < ? " +
                ") u ORDER BY u.created_at ASC, u.id ASC LIMIT 100";

        try {
            // Candidate 1: Composite (created_at, id) matching ORDER BY
            jdbcTemplate.execute("CREATE INDEX idx_pr01b_created_id ON identity_password_reset_tokens (created_at, id)");
            jdbcTemplate.execute("ANALYZE TABLE identity_password_reset_tokens");
            printExplain("EXPLAIN_CAND1_created_id", "EXPLAIN " + selectSql,
                    Timestamp.from(cutoff), Timestamp.from(cutoff), Timestamp.from(cutoff));
            printExplainAnalyze("EXPLAIN_ANALYZE_CAND1_created_id", "EXPLAIN ANALYZE " + selectSql,
                    Timestamp.from(cutoff), Timestamp.from(cutoff), Timestamp.from(cutoff));
            jdbcTemplate.execute("DROP INDEX idx_pr01b_created_id ON identity_password_reset_tokens");

            // Candidate 2: Single-column timestamp indexes (testing OR index_merge vs full scan)
            jdbcTemplate.execute("CREATE INDEX idx_pr01b_expires ON identity_password_reset_tokens (expires_at)");
            jdbcTemplate.execute("CREATE INDEX idx_pr01b_used ON identity_password_reset_tokens (used_at)");
            jdbcTemplate.execute("CREATE INDEX idx_pr01b_revoked ON identity_password_reset_tokens (revoked_at)");
            jdbcTemplate.execute("ANALYZE TABLE identity_password_reset_tokens");
            printExplain("EXPLAIN_CAND2_three_single_OR", "EXPLAIN " + selectSql,
                    Timestamp.from(cutoff), Timestamp.from(cutoff), Timestamp.from(cutoff));
            printExplainAnalyze("EXPLAIN_ANALYZE_CAND2_three_single_OR", "EXPLAIN ANALYZE " + selectSql,
                    Timestamp.from(cutoff), Timestamp.from(cutoff), Timestamp.from(cutoff));

            // Candidate 3: UNION rewrite shape with Candidate 2 indexes
            printExplain("EXPLAIN_CAND3_three_single_UNION", "EXPLAIN " + unionSql,
                    Timestamp.from(cutoff), Timestamp.from(cutoff), Timestamp.from(cutoff));
            printExplainAnalyze("EXPLAIN_ANALYZE_CAND3_three_single_UNION", "EXPLAIN ANALYZE " + unionSql,
                    Timestamp.from(cutoff), Timestamp.from(cutoff), Timestamp.from(cutoff));
        } finally {
            dropExperimentalIndexesIfPresent();
        }
    }

    @Test
    @Order(11)
    @DisplayName("Test J: HikariCP bounded connection pool observation under concurrent resets and cleanup")
    void testJ_hikariConnectionPoolAndLockBehavior() throws Exception {
        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
        HikariPoolMXBean poolMx = hikari.getHikariPoolMXBean();
        assertThat(hikari.getMaximumPoolSize()).isEqualTo(6);

        int maxObservedActive = 0;
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                String email = "testj_" + i + "_" + UUID.randomUUID().toString().substring(0, 6) + "@pr01b.example.test";
                UUID userId = insertSyntheticUser(email, "PoolPassJ1");
                String raw = issueDirectToken(userId, FIXED_BASE, FIXED_BASE.plus(15, ChronoUnit.MINUTES), null, null);
                futures.add(pool.submit(() -> resetPasswordService.resetPassword(raw, "PoolNewJ2", "PoolNewJ2")));
            }
            for (Future<?> f : futures) {
                if (poolMx != null) {
                    maxObservedActive = Math.max(maxObservedActive, poolMx.getActiveConnections());
                }
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        int finalActive = poolMx != null ? poolMx.getActiveConnections() : -1;
        int finalIdle = poolMx != null ? poolMx.getIdleConnections() : -1;
        int finalTotal = poolMx != null ? poolMx.getTotalConnections() : -1;
        int finalAwaiting = poolMx != null ? poolMx.getThreadsAwaitingConnection() : -1;
        assertThat(finalActive).isLessThanOrEqualTo(0);
        assertThat(finalTotal).isLessThanOrEqualTo(6);
        System.out.printf("PR01B_TEST_J: PASS maxPool=6 maxObservedActive=%d finalActive=%d finalIdle=%d finalTotal=%d finalAwaiting=%d%n",
                maxObservedActive, finalActive, finalIdle, finalTotal, finalAwaiting);
    }

    @Test
    @Order(12)
    @DisplayName("Test K: Controlled InnoDB lock-wait timeout & rollback integrity without mutating shared server state")
    void testK_controlledDatabaseFailureHandling() throws Exception {
        String email = "testk_" + UUID.randomUUID().toString().substring(0, 6) + "@pr01b.example.test";
        UUID userId = insertSyntheticUser(email, "LockPassK1");
        String raw = issueDirectToken(userId, FIXED_BASE, FIXED_BASE.plus(15, ChronoUnit.MINUTES), null, null);
        String tokenHash = tokenHasher.hash(raw);

        try (Connection holder = dataSource.getConnection();
             Connection waiter = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            waiter.setAutoCommit(false);
            int originalWaitTimeout = 50;
            boolean timeoutModified = false;
            SQLException caught = null;

            try {
                try (Statement readTimeout = waiter.createStatement();
                     ResultSet rs = readTimeout.executeQuery("SELECT @@SESSION.innodb_lock_wait_timeout")) {
                    if (rs.next()) {
                        originalWaitTimeout = rs.getInt(1);
                    }
                }

                try (PreparedStatement lockStmt = holder.prepareStatement(
                        "SELECT id FROM identity_password_reset_tokens WHERE token_hash = ? FOR UPDATE")) {
                    lockStmt.setString(1, tokenHash);
                    try (ResultSet ignored = lockStmt.executeQuery()) {
                        // lock acquired on holder connection
                    }
                }

                try (Statement setTimeout = waiter.createStatement()) {
                    setTimeout.execute("SET SESSION innodb_lock_wait_timeout = 1");
                    timeoutModified = true;
                }

                try (PreparedStatement updateStmt = waiter.prepareStatement(
                        "UPDATE identity_password_reset_tokens SET used_at = ? WHERE token_hash = ? AND used_at IS NULL")) {
                    updateStmt.setTimestamp(1, Timestamp.from(FIXED_BASE));
                    updateStmt.setString(2, tokenHash);
                    updateStmt.executeUpdate();
                } catch (SQLException ex) {
                    caught = ex;
                }
            } finally {
                try {
                    waiter.rollback();
                } finally {
                    if (timeoutModified) {
                        try (Statement restoreTimeout = waiter.createStatement()) {
                            restoreTimeout.execute("SET SESSION innodb_lock_wait_timeout = " + originalWaitTimeout);
                        }
                    }
                    holder.rollback();
                }
            }

            assertThat((Object) caught).isNotNull();
            assertThat(caught.getErrorCode()).isEqualTo(1205); // MySQL ER_LOCK_WAIT_TIMEOUT
            System.out.println("PR01B_TEST_K: PASS lockWaitTimeoutErrorCode=" + caught.getErrorCode()
                    + " sqlState=" + caught.getSQLState()
                    + " restoredSessionTimeout=" + originalWaitTimeout);
        }

        // Token must remain completely unconsumed after both rollbacks
        Timestamp usedAt = jdbcTemplate.queryForObject(
                "SELECT used_at FROM identity_password_reset_tokens WHERE token_hash = ?",
                Timestamp.class, tokenHash
        );
        assertThat(usedAt).isNull();
    }

    private void seedSyntheticExplainDataset(int totalRows) {
        String email = "explain_" + UUID.randomUUID().toString().substring(0, 8) + "@pr01b.example.test";
        UUID userId = insertSyntheticUser(email, "ExplainPass1");
        Timestamp activeExp = Timestamp.from(FIXED_BASE.plus(15, ChronoUnit.MINUTES));
        Timestamp oldCreated = Timestamp.from(FIXED_BASE.minus(72, ChronoUnit.HOURS));
        Timestamp oldExp = Timestamp.from(FIXED_BASE.minus(71, ChronoUnit.HOURS));
        Timestamp oldUsed = Timestamp.from(FIXED_BASE.minus(70, ChronoUnit.HOURS));
        Timestamp insideCreated = Timestamp.from(FIXED_BASE.minus(6, ChronoUnit.HOURS));
        Timestamp insideExp = Timestamp.from(FIXED_BASE.minus(5, ChronoUnit.HOURS));
        Timestamp activeCreated = Timestamp.from(FIXED_BASE);

        List<Object[]> batch = new ArrayList<>(1000);
        String insertSql = "INSERT INTO identity_password_reset_tokens " +
                "(id, user_id, token_hash, expires_at, used_at, revoked_at, requested_ip, user_agent, created_at, persistence_version) " +
                "VALUES (?, ?, ?, ?, ?, ?, '198.51.100.99', 'PR01B_EXPLAIN', ?, 0)";

        for (int i = 0; i < totalRows; i++) {
            UUID id = UUID.randomUUID();
            String hash = tokenHasher.hash("pr01b-explain-token-" + i + "-" + id);
            int bucket = i % 20;
            if (bucket == 0) {
                // 5% active
                batch.add(new Object[]{id.toString(), userId.toString(), hash, activeExp, null, null, activeCreated});
            } else if (bucket <= 9) {
                // 45% expired >24h
                batch.add(new Object[]{id.toString(), userId.toString(), hash, oldExp, null, null, oldCreated});
            } else if (bucket <= 14) {
                // 25% used >24h
                batch.add(new Object[]{id.toString(), userId.toString(), hash, oldExp, oldUsed, null, oldCreated});
            } else if (bucket <= 17) {
                // 15% revoked >24h
                batch.add(new Object[]{id.toString(), userId.toString(), hash, oldExp, null, oldUsed, oldCreated});
            } else {
                // 10% inside 24h retention
                batch.add(new Object[]{id.toString(), userId.toString(), hash, insideExp, null, null, insideCreated});
            }
            if (batch.size() == 1000) {
                jdbcTemplate.batchUpdate(insertSql, batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            jdbcTemplate.batchUpdate(insertSql, batch);
        }
        System.out.println("PR01B_EXPLAIN_SEED_COUNT=" + totalRows);
    }

    private void printExplain(String label, String sql, Object... args) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, args);
        System.out.println("=== " + label + " ===");
        for (Map<String, Object> r : rows) {
            System.out.println(r);
        }
    }

    private void printExplainAnalyze(String label, String sql, Object... args) {
        List<String> lines = jdbcTemplate.queryForList(sql, String.class, args);
        System.out.println("=== " + label + " ===");
        for (String line : lines) {
            System.out.println(line);
        }
    }

    private void dropExperimentalIndexesIfPresent() {
        List<String> expIndexes = jdbcTemplate.queryForList(
                "SELECT DISTINCT INDEX_NAME FROM INFORMATION_SCHEMA.STATISTICS " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'identity_password_reset_tokens' " +
                        "AND INDEX_NAME LIKE 'idx_pr01b_%'",
                String.class
        );
        for (String idx : expIndexes) {
            jdbcTemplate.execute("DROP INDEX `" + idx + "` ON identity_password_reset_tokens");
        }
    }

    private UUID insertSyntheticUser(String email, String rawPassword) {
        UUID userId = UUID.randomUUID();
        String handle = "u_" + userId.toString().replace("-", "").substring(0, 20);
        jdbcTemplate.update(
                "INSERT INTO identity_users (id, email, password_hash, display_name, public_handle, avatar_customized, " +
                        "status, auth_provider, role, aggregate_version, persistence_version, created_at, updated_at) " +
                        "VALUES (?, ?, ?, 'PR01B User', ?, false, 'ACTIVE', 'LOCAL', 'USER', 1, 0, ?, ?)",
                userId.toString(),
                email,
                passwordEncoder.encode(rawPassword),
                handle,
                Timestamp.from(FIXED_BASE.minus(1, ChronoUnit.DAYS)),
                Timestamp.from(FIXED_BASE.minus(1, ChronoUnit.DAYS))
        );
        return userId;
    }

    private String issueDirectToken(UUID userId, Instant createdAt, Instant expiresAt, Instant usedAt, Instant revokedAt) {
        String raw = "pr01b_" + UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        insertRawTokenRow(UUID.randomUUID(), userId, tokenHasher.hash(raw), createdAt, expiresAt, usedAt, revokedAt, "198.51.100.1", "PR01B_DIRECT");
        return raw;
    }

    private void insertRawTokenRow(UUID id, UUID userId, Instant createdAt, Instant expiresAt,
                                   Instant usedAt, Instant revokedAt, String ip, String ua) {
        insertRawTokenRow(id, userId, tokenHasher.hash("raw-" + id), createdAt, expiresAt, usedAt, revokedAt, ip, ua);
    }

    private void insertRawTokenRow(UUID id, UUID userId, String tokenHash, Instant createdAt, Instant expiresAt,
                                   Instant usedAt, Instant revokedAt, String ip, String ua) {
        jdbcTemplate.update(
                "INSERT INTO identity_password_reset_tokens " +
                        "(id, user_id, token_hash, expires_at, used_at, revoked_at, requested_ip, user_agent, created_at, persistence_version) " +
                        "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0)",
                id.toString(),
                userId.toString(),
                tokenHash,
                Timestamp.from(expiresAt),
                usedAt != null ? Timestamp.from(usedAt) : null,
                revokedAt != null ? Timestamp.from(revokedAt) : null,
                ip,
                ua,
                Timestamp.from(createdAt)
        );
    }
}
