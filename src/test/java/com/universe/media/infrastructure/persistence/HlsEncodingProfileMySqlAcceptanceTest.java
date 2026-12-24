package com.universe.media.infrastructure.persistence;

import com.universe.media.application.hls.ClaimMediaVideoPackagingJobUseCase;
import com.universe.media.application.hls.ClaimedVideoPackagingLease;
import com.universe.media.application.hls.CompleteVerifiedHybridHlsPackagingJobUseCase;
import com.universe.media.application.hls.CreateMediaVideoPackagingJobUseCase;
import com.universe.media.application.exceptions.StalePackagingLeaseException;
import com.universe.media.application.ports.MediaAssetRepositoryPort;
import com.universe.media.application.ports.MediaAssetVersionRepositoryPort;
import com.universe.media.application.ports.MediaVideoHlsPackageRepositoryPort;
import com.universe.media.application.ports.MediaVideoPackagingJobRepositoryPort;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageDestination;
import com.universe.media.application.ports.storage.MediaHlsTrackPackageBatchReadPort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort;
import com.universe.media.application.ports.storage.MediaHlsTrackPackagePort.TrackPackageRecord;
import com.universe.media.contracts.exceptions.MediaPackagingModeConflictException;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.MediaVideoPackagingJob;
import com.universe.media.domain.MediaVideoPackagingJobStatus;
import com.universe.media.domain.MediaVideoPackagingMode;
import com.universe.media.domain.StorageProviderId;
import com.universe.shared.time.ClockPort;
import com.universe.test.TestDatabaseSupport;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MS08-VIDEO-OPTIMIZATION03-MYSQL-ACCEPTANCE01: Isolated Real MySQL 8 Acceptance Suite.
 *
 * <p>Strictly disabled by default; runs ONLY when {@code MS08_OPT03_MYSQL_ENABLED=true} and
 * {@code TEST_MYSQL_PASS} are explicitly provided for local loopback {@code kiemlai_test} (port 3306).
 * Never connects to Aiven, never calls live R2/Cloudflare, never starts packaging workers, and cleans
 * up all checkpoint-owned synthetic rows in {@code @AfterAll}.
 */
@EnabledIfEnvironmentVariable(named = "MS08_OPT03_MYSQL_ENABLED", matches = "(?i)^true$")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@DisplayName("MS08-VIDEO-OPTIMIZATION03 Real MySQL 8 Acceptance Suite (kiemlai_test)")
class HlsEncodingProfileMySqlAcceptanceTest {

    private static final Instant T0 = Instant.parse("2026-12-24T01:00:00Z");
    private static final AtomicReference<Instant> TEST_CLOCK = new AtomicReference<>(T0);
    private static final CopyOnWriteArrayList<String> CAPTURED_SQL = new CopyOnWriteArrayList<>();

    private static volatile boolean preBootExecuted = false;
    private static volatile HlsEncodingProfileMySqlGuard.ServerIdentity verifiedServerIdentity;
    private static volatile int cleanBootstrapMigrationCount = 0;
    private static volatile int cleanBootstrapMaxVersion = 0;

    // Seeded V111 historical fixture IDs preserved across V111 -> V112 upgrade
    private static final UUID HIST_VIDEO_ASSET_ID = UUID.fromString("11111111-1111-4111-8111-111111111101");
    private static final UUID HIST_VIDEO_VERSION_ID = UUID.fromString("11111111-1111-4111-8111-111111111102");
    private static final UUID HIST_AUDIO_ASSET_ID = UUID.fromString("11111111-1111-4111-8111-111111111103");
    private static final UUID HIST_AUDIO_VERSION_ID = UUID.fromString("11111111-1111-4111-8111-111111111104");
    private static final UUID HIST_PENDING_JOB_ID = UUID.fromString("11111111-1111-4111-8111-111111111105");
    private static final UUID HIST_SUCCEEDED_JOB_ID = UUID.fromString("11111111-1111-4111-8111-111111111106");
    private static final UUID HIST_READY_VIDEO_PKG_ID = UUID.fromString("11111111-1111-4111-8111-111111111107");
    private static final UUID HIST_READY_VIDEO_PKG_UUID = UUID.fromString("11111111-1111-4111-8111-111111111108");
    private static final UUID HIST_READY_AUDIO_PKG_ID = UUID.fromString("11111111-1111-4111-8111-111111111109");
    private static final UUID HIST_READY_AUDIO_PKG_UUID = UUID.fromString("11111111-1111-4111-8111-111111111110");
    private static final UUID HIST_PENDING_VIDEO_ASSET_ID = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID HIST_PENDING_VIDEO_VER_ID = UUID.fromString("11111111-1111-4111-8111-111111111112");

    public static final class CapturingStatementInspector implements StatementInspector {
        @Override
        public String inspect(String sql) {
            if (sql != null) {
                CAPTURED_SQL.add(sql);
            }
            return sql;
        }
    }

    @TestConfiguration
    static class DeterministicTestClockConfig {
        @Bean
        @Primary
        ClockPort opt03MySqlClockPort() {
            return TEST_CLOCK::get;
        }
    }

    @DynamicPropertySource
    static void configureIsolatedLocalMySql(DynamicPropertyRegistry registry) {
        HlsEncodingProfileMySqlGuard.ValidatedTarget target = HlsEncodingProfileMySqlGuard.validateAndResolve();

        if (!preBootExecuted) {
            verifiedServerIdentity = HlsEncodingProfileMySqlGuard.verifyExclusiveLocalAccessBeforeReset(target);
            System.out.printf("OPT03_MYSQL_PREFLIGHT: version=%s hostname=%s port=%d schema=%s%n",
                    verifiedServerIdentity.version(), verifiedServerIdentity.hostname(),
                    verifiedServerIdentity.port(), verifiedServerIdentity.currentDatabase());

            // Phase 1: Clean empty-schema V1..V112 bootstrap verification
            TestDatabaseSupport.resetTestDatabase(target.schema());
            Flyway cleanFlyway = Flyway.configure()
                    .dataSource(target.jdbcUrl(), target.user(), target.password())
                    .locations("classpath:db/migration")
                    .baselineOnMigrate(false)
                    .validateOnMigrate(true)
                    .cleanDisabled(true)
                    .load();
            cleanFlyway.migrate();
            cleanFlyway.validate();
            MigrationInfo[] cleanInfos = cleanFlyway.info().all();
            cleanBootstrapMigrationCount = cleanInfos.length;
            int maxVer = 0;
            for (MigrationInfo mi : cleanInfos) {
                if (mi.getState() != MigrationState.SUCCESS) {
                    throw new IllegalStateException("Clean bootstrap migration not SUCCESS: " + mi.getScript());
                }
                maxVer = Math.max(maxVer, Integer.parseInt(mi.getVersion().getVersion()));
            }
            cleanBootstrapMaxVersion = maxVer;
            System.out.printf("OPT03_CLEAN_BOOTSTRAP: applied=%d maxVersion=%d%n",
                    cleanBootstrapMigrationCount, cleanBootstrapMaxVersion);

            // Phase 2: Independent V111 -> V112 upgrade preparation (reset, migrate to V111, seed historical rows)
            TestDatabaseSupport.resetTestDatabase(target.schema());
            Flyway v111Flyway = Flyway.configure()
                    .dataSource(target.jdbcUrl(), target.user(), target.password())
                    .locations("classpath:db/migration")
                    .target("111")
                    .baselineOnMigrate(false)
                    .validateOnMigrate(true)
                    .cleanDisabled(true)
                    .load();
            v111Flyway.migrate();
            seedHistoricalV111Fixture(target);
            preBootExecuted = true;
        }

        // Spring Boot boots against V111 + historical rows -> applies V112 via Flyway -> validates ORM via Hibernate!
        TestDatabaseSupport.configureDynamicProperties(registry);
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.flyway.baseline-on-migrate", () -> false);
        registry.add("spring.flyway.validate-on-migrate", () -> true);
        registry.add("spring.flyway.clean-disabled", () -> true);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.jpa.open-in-view", () -> false);
        registry.add("spring.jpa.properties.hibernate.session_factory.statement_inspector",
                CapturingStatementInspector.class::getName);
        registry.add("media.hls.packaging.enabled", () -> false);
        registry.add("media.hls.worker.enabled", () -> false);
        registry.add("media.hls.hybrid.worker.enabled", () -> false);
        registry.add("media.hls.hybrid.storage.enabled", () -> false);
        registry.add("media.hls.storage.r2.enabled", () -> false);
        registry.add("identity.password-reset.token-cleanup.schedule.enabled", () -> false);
        registry.add("app.base-url", () -> "https://kiemlai.test.local");
        registry.add("security.remember-me.key", () -> "opt03-synthetic-remember-me-key-only-000111");
        registry.add("spring.security.oauth2.client.registration.google.client-id", () -> "opt03-synthetic-client-id");
        registry.add("spring.security.oauth2.client.registration.google.client-secret", () -> "opt03-synthetic-client-secret");
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> 2525);
        registry.add("spring.mail.username", () -> "opt03-disabled@example.test");
        registry.add("spring.mail.password", () -> "opt03-synthetic-mail-disabled");
    }

    private static void seedHistoricalV111Fixture(HlsEncodingProfileMySqlGuard.ValidatedTarget target) {
        Timestamp ts = Timestamp.from(T0.minus(Duration.ofDays(2)));
        try (Connection conn = DriverManager.getConnection(target.jdbcUrl(), target.user(), target.password())) {
            conn.setAutoCommit(false);
            insertAssetAndVersionRaw(conn, HIST_VIDEO_ASSET_ID, HIST_VIDEO_VERSION_ID, "VIDEO", "PUBLIC",
                    "opt03-mysql-hist-vid", "local-first", "opt03/hist/video1.mp4", "a".repeat(64), "video/mp4", ts);
            insertAssetAndVersionRaw(conn, HIST_AUDIO_ASSET_ID, HIST_AUDIO_VERSION_ID, "AUDIO", "PUBLIC",
                    "opt03-mysql-hist-aud", "local-first", "opt03/hist/audio1.m4a", "b".repeat(64), "audio/mp4", ts);
            insertAssetAndVersionRaw(conn, HIST_PENDING_VIDEO_ASSET_ID, HIST_PENDING_VIDEO_VER_ID, "VIDEO", "PUBLIC",
                    "opt03-mysql-hist-pend", "local-first", "opt03/hist/video2.mp4", "c".repeat(64), "video/mp4", ts);

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO media_video_packaging_jobs (
                        id, asset_id, source_version_id, source_version_number, packaging_mode,
                        requested_renditions, status, lease_generation, attempt_count, max_attempts,
                        next_attempt_at, created_at, updated_at, completed_at, persistence_version
                    ) VALUES (?, ?, ?, 1, 'HYBRID', ?, ?, 0, ?, 3, ?, ?, ?, ?, 0)
                    """)) {
                // Historical PENDING job
                ps.setString(1, HIST_PENDING_JOB_ID.toString());
                ps.setString(2, HIST_PENDING_VIDEO_ASSET_ID.toString());
                ps.setString(3, HIST_PENDING_VIDEO_VER_ID.toString());
                ps.setString(4, "1080p");
                ps.setString(5, "PENDING");
                ps.setInt(6, 0);
                ps.setTimestamp(7, ts);
                ps.setTimestamp(8, ts);
                ps.setTimestamp(9, ts);
                ps.setTimestamp(10, null);
                ps.executeUpdate();

                // Historical SUCCEEDED job
                ps.setString(1, HIST_SUCCEEDED_JOB_ID.toString());
                ps.setString(2, HIST_VIDEO_ASSET_ID.toString());
                ps.setString(3, HIST_VIDEO_VERSION_ID.toString());
                ps.setString(4, "1080p,720p");
                ps.setString(5, "SUCCEEDED");
                ps.setInt(6, 1);
                ps.setTimestamp(7, ts);
                ps.setTimestamp(8, ts);
                ps.setTimestamp(9, ts);
                ps.setTimestamp(10, ts);
                ps.executeUpdate();
            }

            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO media_hls_track_packages (
                        id, asset_id, source_version_id, source_version_number, package_uuid,
                        package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                        base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                        segment_duration_seconds, duration_seconds, sample_rate_hz, channels,
                        renditions_json, artifacts_manifest_json, total_size_bytes, object_count,
                        status, created_at, verified_at, ready_at, updated_at, persistence_version
                    ) VALUES (?, ?, ?, 1, ?, ?, ?, 'r2-hls', 'kiemlai-pub', ?, ?, ?, ?, 6, 120.0, ?, ?, ?, ?, ?, ?, 'READY', ?, ?, ?, ?, 0)
                    """)) {
                String vPrefix = "objects/hls/video/" + HIST_VIDEO_ASSET_ID + "/v1/" + HIST_READY_VIDEO_PKG_UUID + "/";
                ps.setString(1, HIST_READY_VIDEO_PKG_ID.toString());
                ps.setString(2, HIST_VIDEO_ASSET_ID.toString());
                ps.setString(3, HIST_VIDEO_VERSION_ID.toString());
                ps.setString(4, HIST_READY_VIDEO_PKG_UUID.toString());
                ps.setString(5, "VIDEO_ONLY");
                ps.setString(6, "PUBLIC_HLS");
                ps.setString(7, vPrefix);
                ps.setString(8, vPrefix + "master.m3u8");
                ps.setString(9, "d".repeat(64));
                ps.setString(10, null);
                ps.setObject(11, null);
                ps.setObject(12, null);
                ps.setString(13, "{\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":20},{\"label\":\"720p\",\"w\":1280,\"h\":536,\"segs\":20}],\"audio\":null}");
                ps.setString(14, "{\"largeArtifactPayload\":\"should-never-be-projected\"}");
                ps.setLong(15, 50_000_000L);
                ps.setInt(16, 44);
                ps.setTimestamp(17, ts);
                ps.setTimestamp(18, ts);
                ps.setTimestamp(19, ts);
                ps.setTimestamp(20, ts);
                ps.executeUpdate();

                String aPrefix = "objects/hls/audio/" + HIST_AUDIO_ASSET_ID + "/v1/" + HIST_READY_AUDIO_PKG_UUID + "/";
                ps.setString(1, HIST_READY_AUDIO_PKG_ID.toString());
                ps.setString(2, HIST_AUDIO_ASSET_ID.toString());
                ps.setString(3, HIST_AUDIO_VERSION_ID.toString());
                ps.setString(4, HIST_READY_AUDIO_PKG_UUID.toString());
                ps.setString(5, "AUDIO_ONLY");
                ps.setString(6, "PUBLIC_HLS");
                ps.setString(7, aPrefix);
                ps.setString(8, aPrefix + "playlist.m3u8");
                ps.setString(9, "e".repeat(64));
                ps.setString(10, HIST_READY_VIDEO_PKG_ID.toString());
                ps.setInt(11, 48000);
                ps.setInt(12, 2);
                ps.setString(13, "{\"mode\":\"AUDIO_ONLY\",\"audio\":{\"codec\":\"aac-lc\",\"kbps\":128,\"ch\":2,\"hz\":48000,\"segs\":20}}");
                ps.setString(14, "{\"audioManifest\":\"omitted-from-projection\"}");
                ps.setLong(15, 2_000_000L);
                ps.setInt(16, 22);
                ps.setTimestamp(17, ts);
                ps.setTimestamp(18, ts);
                ps.setTimestamp(19, ts);
                ps.setTimestamp(20, ts);
                ps.executeUpdate();
            }
            conn.commit();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed seeding V111 historical fixture on kiemlai_test", ex);
        }
    }

    private static void insertAssetAndVersionRaw(
            Connection conn,
            UUID assetId,
            UUID versionId,
            String mediaType,
            String visibility,
            String clientTag,
            String providerId,
            String storageKey,
            String hash,
            String mime,
            Timestamp ts
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO media_assets (
                    id, media_type, visibility, status, current_version_number,
                    created_at, updated_at, client_tag, persistence_version
                ) VALUES (?, ?, ?, 'ACTIVE', 1, ?, ?, ?, 0)
                """)) {
            ps.setString(1, assetId.toString());
            ps.setString(2, mediaType);
            ps.setString(3, visibility);
            ps.setTimestamp(4, ts);
            ps.setTimestamp(5, ts);
            ps.setString(6, clientTag);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, storage_provider_id, storage_key,
                    content_hash, mime_type, size_bytes, original_filename, created_at
                ) VALUES (?, ?, 1, ?, ?, ?, ?, 1048576, 'fixture.mp4', ?)
                """)) {
            ps.setString(1, versionId.toString());
            ps.setString(2, assetId.toString());
            ps.setString(3, providerId);
            ps.setString(4, storageKey);
            ps.setString(5, hash);
            ps.setString(6, mime);
            ps.setTimestamp(7, ts);
            ps.executeUpdate();
        }
    }

    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private Flyway flyway;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private MediaAssetRepositoryPort mediaAssetRepositoryPort;
    @Autowired private MediaAssetVersionRepositoryPort mediaAssetVersionRepositoryPort;
    @Autowired private MediaVideoPackagingJobRepositoryPort packagingJobRepositoryPort;
    @Autowired private MediaVideoHlsPackageRepositoryPort hlsPackageRepositoryPort;
    @Autowired private MediaHlsTrackPackagePort trackPackagePort;
    @Autowired private MediaHlsTrackPackageBatchReadPort trackPackageBatchReadPort;
    @Autowired private SpringDataMediaHlsTrackPackageJpaRepository trackPackageJpaRepository;
    @Autowired private CompleteVerifiedHybridHlsPackagingJobUseCase completeHybridJobUseCase;

    @AfterEach
    void resetClockAndSqlLog() {
        TEST_CLOCK.set(T0);
        CAPTURED_SQL.clear();
    }

    @AfterAll
    void cleanupOwnedSyntheticFixtureRows() {
        int delAudioPkgs = jdbcTemplate.update(
                "DELETE FROM media_hls_track_packages WHERE package_mode = 'AUDIO_ONLY' AND asset_id IN (SELECT id FROM media_assets WHERE client_tag LIKE 'opt03-mysql-%')"
        );
        int delVideoPkgs = jdbcTemplate.update(
                "DELETE FROM media_hls_track_packages WHERE asset_id IN (SELECT id FROM media_assets WHERE client_tag LIKE 'opt03-mysql-%')"
        );
        int delJobs = jdbcTemplate.update(
                "DELETE FROM media_video_packaging_jobs WHERE asset_id IN (SELECT id FROM media_assets WHERE client_tag LIKE 'opt03-mysql-%')"
        );
        int delLegacyPkgs = jdbcTemplate.update(
                "DELETE FROM media_video_hls_packages WHERE asset_id IN (SELECT id FROM media_assets WHERE client_tag LIKE 'opt03-mysql-%')"
        );
        int delVersions = jdbcTemplate.update(
                "DELETE FROM media_asset_versions WHERE asset_id IN (SELECT id FROM media_assets WHERE client_tag LIKE 'opt03-mysql-%')"
        );
        int delAssets = jdbcTemplate.update(
                "DELETE FROM media_assets WHERE client_tag LIKE 'opt03-mysql-%'"
        );
        Integer remainingAssets = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_assets WHERE client_tag LIKE 'opt03-mysql-%'",
                Integer.class
        );
        assertThat(remainingAssets).isZero();
        System.out.printf("OPT03_MYSQL_CLEANUP: audioPkgs=%d videoPkgs=%d jobs=%d legacyPkgs=%d versions=%d assets=%d remaining=%d%n",
                delAudioPkgs, delVideoPkgs, delJobs, delLegacyPkgs, delVersions, delAssets, remainingAssets);
    }

    @Test
    @Order(1)
    @DisplayName("Sections 7 & 8: Clean V1..V112 bootstrap, V111->V112 upgrade, historical row preservation, and Hibernate ddl-auto=validate")
    void sections7And8_cleanBootstrapUpgradeHistoricalPreservationAndHibernateValidate() {
        assertThat(cleanBootstrapMigrationCount).isEqualTo(112);
        assertThat(cleanBootstrapMaxVersion).isEqualTo(112);

        flyway.validate();
        MigrationInfo[] all = flyway.info().all();
        assertThat(all).hasSize(112);
        for (MigrationInfo mi : all) {
            assertThat(mi.getState()).isEqualTo(MigrationState.SUCCESS);
        }

        String currentDb = jdbcTemplate.queryForObject("SELECT DATABASE()", String.class);
        String mysqlVersion = jdbcTemplate.queryForObject("SELECT VERSION()", String.class);
        assertThat(currentDb).isEqualTo("kiemlai_test");
        assertThat(mysqlVersion).startsWith("8.0.");

        // Inspect actual V112 columns and collation
        List<Map<String, Object>> cols = jdbcTemplate.queryForList("""
                SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLLATION_NAME
                FROM INFORMATION_SCHEMA.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND ((TABLE_NAME = 'media_video_packaging_jobs'
                        AND COLUMN_NAME IN ('encoding_profile', 'effective_segment_duration_seconds', 'effective_x264_preset'))
                    OR (TABLE_NAME = 'media_hls_track_packages'
                        AND COLUMN_NAME IN ('encoding_profile', 'effective_x264_preset')))
                ORDER BY TABLE_NAME, ORDINAL_POSITION
                """);
        assertThat(cols).hasSize(5);
        for (Map<String, Object> col : cols) {
            assertThat(col.get("IS_NULLABLE")).isEqualTo("YES");
            String name = String.valueOf(col.get("COLUMN_NAME"));
            if ("encoding_profile".equals(name) || "effective_x264_preset".equals(name)) {
                assertThat(col.get("COLLATION_NAME")).isEqualTo("utf8mb4_0900_bin");
            }
            System.out.println("OPT03_V112_COLUMN: " + col);
        }

        // Inspect all 7 V112 CHECK constraints
        List<String> checks = jdbcTemplate.queryForList("""
                SELECT CONSTRAINT_NAME
                FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS
                WHERE TABLE_SCHEMA = DATABASE()
                  AND CONSTRAINT_TYPE = 'CHECK'
                  AND CONSTRAINT_NAME LIKE '%_v112'
                ORDER BY CONSTRAINT_NAME
                """, String.class);
        assertThat(checks).containsExactlyInAnyOrder(
                "chk_hls_job_encoding_profile_v112",
                "chk_hls_job_effective_seg_dur_v112",
                "chk_hls_job_effective_x264_preset_v112",
                "chk_hls_job_efficient_preset_immutable_v112",
                "chk_hls_track_pkg_encoding_profile_v112",
                "chk_hls_track_pkg_effective_x264_preset_v112",
                "chk_hls_track_pkg_efficient_preset_immutable_v112"
        );
        System.out.println("OPT03_V112_CHECKS: " + checks);

        // Verify V111 -> V112 preserved ALL historical rows with NULL metadata (zero fabricated backfill)
        Map<String, Object> histPending = jdbcTemplate.queryForMap(
                "SELECT id, status, encoding_profile, effective_segment_duration_seconds, effective_x264_preset FROM media_video_packaging_jobs WHERE id = ?",
                HIST_PENDING_JOB_ID.toString()
        );
        assertThat(histPending.get("status")).isEqualTo("PENDING");
        assertThat(histPending.get("encoding_profile")).isNull();
        assertThat(histPending.get("effective_segment_duration_seconds")).isNull();
        assertThat(histPending.get("effective_x264_preset")).isNull();

        Map<String, Object> histSucceeded = jdbcTemplate.queryForMap(
                "SELECT id, status, encoding_profile, effective_segment_duration_seconds, effective_x264_preset FROM media_video_packaging_jobs WHERE id = ?",
                HIST_SUCCEEDED_JOB_ID.toString()
        );
        assertThat(histSucceeded.get("status")).isEqualTo("SUCCEEDED");
        assertThat(histSucceeded.get("encoding_profile")).isNull();
        assertThat(histSucceeded.get("effective_segment_duration_seconds")).isNull();
        assertThat(histSucceeded.get("effective_x264_preset")).isNull();

        Map<String, Object> histVideoPkg = jdbcTemplate.queryForMap(
                "SELECT id, status, segment_duration_seconds, encoding_profile, effective_x264_preset FROM media_hls_track_packages WHERE id = ?",
                HIST_READY_VIDEO_PKG_ID.toString()
        );
        assertThat(histVideoPkg.get("status")).isEqualTo("READY");
        assertThat(((Number) histVideoPkg.get("segment_duration_seconds")).intValue()).isEqualTo(6);
        assertThat(histVideoPkg.get("encoding_profile")).isNull();
        assertThat(histVideoPkg.get("effective_x264_preset")).isNull();

        Map<String, Object> histAudioPkg = jdbcTemplate.queryForMap(
                "SELECT id, status, target_video_package_id, encoding_profile, effective_x264_preset FROM media_hls_track_packages WHERE id = ?",
                HIST_READY_AUDIO_PKG_ID.toString()
        );
        assertThat(histAudioPkg.get("status")).isEqualTo("READY");
        assertThat(histAudioPkg.get("target_video_package_id")).isEqualTo(HIST_READY_VIDEO_PKG_ID.toString());
        assertThat(histAudioPkg.get("encoding_profile")).isNull();
        assertThat(histAudioPkg.get("effective_x264_preset")).isNull();
    }

    @Test
    @Order(2)
    @DisplayName("Section 9: Real JPA persistence, claim/retry/reclaim across config changes, worker restart, legacy NULL claim, unknown profile rejection")
    void section9_realPersistenceRetryConfigIsolationAndLegacyNull() {
        UUID compatAssetId = UUID.randomUUID();
        UUID compatVerId = UUID.randomUUID();
        UUID effAssetId = UUID.randomUUID();
        UUID effVerId = UUID.randomUUID();
        insertSyntheticAssetAndVersion(compatAssetId, compatVerId, "VIDEO", "opt03-mysql-s9-compat");
        insertSyntheticAssetAndVersion(effAssetId, effVerId, "VIDEO", "opt03-mysql-s9-eff");

        // A. Enqueue compat-h264-v1 with effective preset='faster' & segDur=6
        CreateMediaVideoPackagingJobUseCase createCompat = new CreateMediaVideoPackagingJobUseCase(
                mediaAssetRepositoryPort, mediaAssetVersionRepositoryPort, packagingJobRepositoryPort,
                hlsPackageRepositoryPort, TEST_CLOCK::get, HlsEncodingProfile.COMPAT_H264_V1, 6, "faster"
        );
        MediaVideoPackagingJob compatJob = new TransactionTemplate(transactionManager)
                .execute(status -> createCompat.execute(compatAssetId, MediaVideoPackagingMode.HYBRID, "1080p", 3));
        assertThat(compatJob).isNotNull();
        assertThat(compatJob.getEncodingProfile()).isEqualTo(HlsEncodingProfile.COMPAT_H264_V1);
        assertThat(compatJob.getEffectiveSegmentDurationSeconds()).isEqualTo(6);
        assertThat(compatJob.getEffectiveX264Preset()).isEqualTo("faster");

        // B. Enqueue efficient-h264-v1 with immutable preset='slow' & segDur=8
        CreateMediaVideoPackagingJobUseCase createEff = new CreateMediaVideoPackagingJobUseCase(
                mediaAssetRepositoryPort, mediaAssetVersionRepositoryPort, packagingJobRepositoryPort,
                hlsPackageRepositoryPort, TEST_CLOCK::get, HlsEncodingProfile.EFFICIENT_H264_V1, 6, "veryfast"
        );
        MediaVideoPackagingJob effJob = new TransactionTemplate(transactionManager)
                .execute(status -> createEff.execute(effAssetId, MediaVideoPackagingMode.HYBRID, "2160p,1080p", 3));
        assertThat(effJob).isNotNull();
        assertThat(effJob.getEncodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(effJob.getEffectiveSegmentDurationSeconds()).isEqualTo(8);
        assertThat(effJob.getEffectiveX264Preset()).isEqualTo("slow");

        // Verify persisted MySQL columns directly
        Map<String, Object> effRow = jdbcTemplate.queryForMap(
                "SELECT encoding_profile, effective_segment_duration_seconds, effective_x264_preset FROM media_video_packaging_jobs WHERE id = ?",
                effJob.getId().toString()
        );
        assertThat(effRow.get("encoding_profile")).isEqualTo("efficient-h264-v1");
        assertThat(((Number) effRow.get("effective_segment_duration_seconds")).intValue()).isEqualTo(8);
        assertThat(effRow.get("effective_x264_preset")).isEqualTo("slow");

        // E/F/G/H/I: Claim all 3 PENDING jobs (historical NULL + compat/faster + efficient/slow), expire, reconstruct worker with different defaults, and reclaim!
        ClaimMediaVideoPackagingJobUseCase worker1 = new ClaimMediaVideoPackagingJobUseCase(
                mediaAssetRepositoryPort, mediaAssetVersionRepositoryPort, packagingJobRepositoryPort,
                hlsPackageRepositoryPort, TEST_CLOCK::get, transactionManager, List.of()
        );
        ClaimedVideoPackagingLease l1 = worker1.claimNext("w1", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 6, MediaVideoPackagingMode.HYBRID).orElseThrow();
        ClaimedVideoPackagingLease l2 = worker1.claimNext("w1", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 6, MediaVideoPackagingMode.HYBRID).orElseThrow();
        ClaimedVideoPackagingLease l3 = worker1.claimNext("w1", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 6, MediaVideoPackagingMode.HYBRID).orElseThrow();
        Map<UUID, ClaimedVideoPackagingLease> firstAttemptByJob = Map.of(l1.jobId(), l1, l2.jobId(), l2, l3.jobId(), l3);

        assertThat(firstAttemptByJob.get(HIST_PENDING_JOB_ID).encodingProfile()).isNull();
        assertThat(firstAttemptByJob.get(HIST_PENDING_JOB_ID).effectiveEncodingProfile()).isEqualTo(HlsEncodingProfile.COMPAT_H264_V1);
        assertThat(firstAttemptByJob.get(HIST_PENDING_JOB_ID).segmentDurationSeconds()).isEqualTo(6);
        assertThat(firstAttemptByJob.get(HIST_PENDING_JOB_ID).effectiveX264Preset()).isNull();

        assertThat(firstAttemptByJob.get(compatJob.getId()).effectiveEncodingProfile()).isEqualTo(HlsEncodingProfile.COMPAT_H264_V1);
        assertThat(firstAttemptByJob.get(compatJob.getId()).segmentDurationSeconds()).isEqualTo(6);
        assertThat(firstAttemptByJob.get(compatJob.getId()).effectiveX264Preset()).isEqualTo("faster");

        assertThat(firstAttemptByJob.get(effJob.getId()).effectiveEncodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(firstAttemptByJob.get(effJob.getId()).segmentDurationSeconds()).isEqualTo(8);
        assertThat(firstAttemptByJob.get(effJob.getId()).effectiveX264Preset()).isEqualTo("slow");

        // Advance clock past lease expiry + reconstruct fresh ClaimMediaVideoPackagingJobUseCase with DIFFERENT worker default segmentDuration=10
        TEST_CLOCK.set(T0.plus(Duration.ofMinutes(15)));
        ClaimMediaVideoPackagingJobUseCase restartedWorker2 = new ClaimMediaVideoPackagingJobUseCase(
                mediaAssetRepositoryPort, mediaAssetVersionRepositoryPort, packagingJobRepositoryPort,
                hlsPackageRepositoryPort, TEST_CLOCK::get, transactionManager, List.of()
        );
        ClaimedVideoPackagingLease r1 = restartedWorker2.claimNext("w2-restarted", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 10, MediaVideoPackagingMode.HYBRID).orElseThrow();
        ClaimedVideoPackagingLease r2 = restartedWorker2.claimNext("w2-restarted", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 10, MediaVideoPackagingMode.HYBRID).orElseThrow();
        ClaimedVideoPackagingLease r3 = restartedWorker2.claimNext("w2-restarted", Duration.ofMinutes(5), StorageProviderId.of("r2-hls"), "kiemlai-pub", 10, MediaVideoPackagingMode.HYBRID).orElseThrow();
        Map<UUID, ClaimedVideoPackagingLease> retryByJob = Map.of(r1.jobId(), r1, r2.jobId(), r2, r3.jobId(), r3);

        // Persisted compat & efficient jobs MUST retain exact original effective settings across restart/reclaim!
        assertThat(retryByJob.get(compatJob.getId()).attemptNumber()).isEqualTo(2);
        assertThat(retryByJob.get(compatJob.getId()).segmentDurationSeconds()).isEqualTo(6);
        assertThat(retryByJob.get(compatJob.getId()).effectiveX264Preset()).isEqualTo("faster");

        assertThat(retryByJob.get(effJob.getId()).attemptNumber()).isEqualTo(2);
        assertThat(retryByJob.get(effJob.getId()).encodingProfile()).isEqualTo(HlsEncodingProfile.EFFICIENT_H264_V1);
        assertThat(retryByJob.get(effJob.getId()).segmentDurationSeconds()).isEqualTo(8);
        assertThat(retryByJob.get(effJob.getId()).effectiveX264Preset()).isEqualTo("slow");

        // J. Unknown profile rejected fail-closed
        assertThatThrownBy(() -> HlsEncodingProfile.parseRequired("av1-unknown-v99"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unsupported HLS encoding profile");
    }

    @Test
    @Order(3)
    @DisplayName("Section 10: Real MySQL 8 CHECK constraints reject all invalid profile/case/segDur/preset combinations with Error 3819 / SQLState HY000")
    void section10_databaseCheckConstraintEnforcement() {
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        insertSyntheticAssetAndVersion(assetId, verId, "VIDEO", "opt03-mysql-s10-chk");

        // Reject all 6 invalid cases on media_video_packaging_jobs
        assertMySqlCheckRejected("job_unknown_profile", () -> insertRawJob(assetId, verId, "av1-v1", 8, "slow"));
        assertMySqlCheckRejected("job_case_mismatch_profile", () -> insertRawJob(assetId, verId, "EFFICIENT-H264-V1", 8, "slow"));
        assertMySqlCheckRejected("job_seg_dur_below_min", () -> insertRawJob(assetId, verId, "compat-h264-v1", 1, "veryfast"));
        assertMySqlCheckRejected("job_seg_dur_above_max", () -> insertRawJob(assetId, verId, "compat-h264-v1", 11, "veryfast"));
        assertMySqlCheckRejected("job_unsupported_preset", () -> insertRawJob(assetId, verId, "compat-h264-v1", 6, "placebo"));
        assertMySqlCheckRejected("job_efficient_non_slow_preset", () -> insertRawJob(assetId, verId, "efficient-h264-v1", 8, "veryfast"));

        // Reject invalid profile/case/preset/efficient-preset on media_hls_track_packages
        assertMySqlCheckRejected("pkg_unknown_profile", () -> insertRawTrackPkg(assetId, verId, "hevc-v1", "slow", 8));
        assertMySqlCheckRejected("pkg_case_mismatch_profile", () -> insertRawTrackPkg(assetId, verId, "COMPAT-H264-V1", "veryfast", 6));
        assertMySqlCheckRejected("pkg_unsupported_preset", () -> insertRawTrackPkg(assetId, verId, "compat-h264-v1", "placebo", 6));
        assertMySqlCheckRejected("pkg_efficient_non_slow_preset", () -> insertRawTrackPkg(assetId, verId, "efficient-h264-v1", "faster", 8));

        // Verify zero invalid rows committed
        Integer badJobs = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_video_packaging_jobs WHERE asset_id = ?",
                Integer.class, assetId.toString()
        );
        Integer badPkgs = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_packages WHERE asset_id = ?",
                Integer.class, assetId.toString()
        );
        assertThat(badJobs).isZero();
        assertThat(badPkgs).isZero();

        // Valid metadata + historical NULL rows succeed cleanly
        insertRawJob(assetId, verId, "efficient-h264-v1", 8, "slow");
        insertRawJob(assetId, verId, null, null, null);
        insertRawTrackPkg(assetId, verId, "efficient-h264-v1", "slow", 8);
    }

    @Test
    @Order(4)
    @DisplayName("Section 11: Real lightweight projections populate profile & preset, preserve NULL, omit artifacts_manifest_json, and execute zero N+1")
    void section11_realProjectionVerificationAndSqlCapture() {
        UUID effAssetId = UUID.randomUUID();
        UUID effVerId = UUID.randomUUID();
        UUID compatAssetId = UUID.randomUUID();
        UUID compatVerId = UUID.randomUUID();
        insertSyntheticAssetAndVersion(effAssetId, effVerId, "VIDEO", "opt03-mysql-s11-eff");
        insertSyntheticAssetAndVersion(compatAssetId, compatVerId, "VIDEO", "opt03-mysql-s11-compat");

        TrackPackageRecord effSaved = trackPackagePort.saveNewReadyPackage(readyVideoRecord(
                effAssetId, effVerId, 8, "efficient-h264-v1", "slow",
                "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":[{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":10,\"bandwidth\":8200000,\"codecs\":\"avc1.640033\",\"level\":\"5.1\"}],\"audio\":null}"
        ));
        TrackPackageRecord compatSaved = trackPackagePort.saveNewReadyPackage(readyVideoRecord(
                compatAssetId, compatVerId, 6, "compat-h264-v1", "faster",
                "{\"profile\":\"compat-h264-v1\",\"segDur\":6,\"preset\":\"faster\",\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":10}],\"audio\":null}"
        ));
        assertThat(effSaved.encodingProfile()).isEqualTo("efficient-h264-v1");
        assertThat(compatSaved.effectiveX264Preset()).isEqualTo("faster");

        // 1. Single lookup via JpaMediaHlsTrackPackageAdapter -> findReadyPackageMetadata
        CAPTURED_SQL.clear();
        Optional<TrackPackageRecord> singleEff = trackPackagePort.findReadyPackage(
                effAssetId, 1, HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS
        );
        assertThat(singleEff).isPresent();
        assertThat(singleEff.get().encodingProfile()).isEqualTo("efficient-h264-v1");
        assertThat(singleEff.get().effectiveX264Preset()).isEqualTo("slow");
        assertThat(singleEff.get().artifactsManifestJson()).isNull();

        List<String> singleSelects = CAPTURED_SQL.stream()
                .filter(s -> s.toLowerCase(Locale.ROOT).contains("media_hls_track_packages"))
                .toList();
        assertThat(singleSelects).hasSize(1);
        assertThat(singleSelects.get(0).toLowerCase(Locale.ROOT))
                .contains("encoding_profile")
                .contains("effective_x264_preset")
                .doesNotContain("artifacts_manifest_json");
        System.out.println("OPT03_PROJECTION_SINGLE_SQL: " + singleSelects.get(0));

        // 2. Batch lookup across 3 assets (efficient + compat + legacy NULL) -> EXACTLY 1 SQL query (zero N+1!)
        CAPTURED_SQL.clear();
        List<TrackPackageRecord> batch = trackPackageBatchReadPort.findReadyPackagesByAssetIds(
                Set.of(effAssetId, compatAssetId, HIST_VIDEO_ASSET_ID),
                HlsPackageMode.VIDEO_ONLY,
                HlsStorageDestination.PUBLIC_HLS
        );
        assertThat(batch).hasSize(3);
        Map<UUID, TrackPackageRecord> byAsset = batch.stream()
                .collect(Collectors.toMap(TrackPackageRecord::assetId, r -> r));
        assertThat(byAsset.get(effAssetId).encodingProfile()).isEqualTo("efficient-h264-v1");
        assertThat(byAsset.get(effAssetId).effectiveX264Preset()).isEqualTo("slow");
        assertThat(byAsset.get(compatAssetId).encodingProfile()).isEqualTo("compat-h264-v1");
        assertThat(byAsset.get(compatAssetId).effectiveX264Preset()).isEqualTo("faster");
        assertThat(byAsset.get(HIST_VIDEO_ASSET_ID).encodingProfile()).isNull();
        assertThat(byAsset.get(HIST_VIDEO_ASSET_ID).effectiveX264Preset()).isNull();

        List<String> batchSelects = CAPTURED_SQL.stream()
                .filter(s -> s.toLowerCase(Locale.ROOT).contains("media_hls_track_packages"))
                .toList();
        assertThat(batchSelects).hasSize(1);
        assertThat(batchSelects.get(0).toLowerCase(Locale.ROOT))
                .contains("encoding_profile")
                .contains("effective_x264_preset")
                .doesNotContain("artifacts_manifest_json");
        System.out.println("OPT03_PROJECTION_BATCH_SQL: " + batchSelects.get(0));
    }

    @Test
    @Order(5)
    @DisplayName("Section 12: Real MySQL REQUIRES_NEW transaction safety, invalid candidate fail-closed, unattached supersession, audio-backed protection, fencing & rollback")
    void section12_realMySqlTransactionAndPublicationSafety() {
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        insertSyntheticAssetAndVersion(assetId, verId, "VIDEO", "opt03-mysql-s12-tx");

        // Seed an existing unattached READY compat package
        TrackPackageRecord initialReady = trackPackagePort.saveNewReadyPackage(readyVideoRecord(
                assetId, verId, 6, "compat-h264-v1", "veryfast",
                "{\"profile\":\"compat-h264-v1\",\"segDur\":6,\"preset\":\"veryfast\",\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":10}],\"audio\":null}"
        ));

        // Enqueue & claim an efficient-h264-v1 job (2160p,1080p, 8s, slow)
        CreateMediaVideoPackagingJobUseCase createEff = new CreateMediaVideoPackagingJobUseCase(
                mediaAssetRepositoryPort, mediaAssetVersionRepositoryPort, packagingJobRepositoryPort,
                hlsPackageRepositoryPort, TEST_CLOCK::get, HlsEncodingProfile.EFFICIENT_H264_V1, 6, "slow"
        );
        MediaVideoPackagingJob job = new TransactionTemplate(transactionManager)
                .execute(s -> createEff.execute(assetId, MediaVideoPackagingMode.HYBRID, "2160p,1080p", 3));
        ClaimMediaVideoPackagingJobUseCase claimer = new ClaimMediaVideoPackagingJobUseCase(
                mediaAssetRepositoryPort, mediaAssetVersionRepositoryPort, packagingJobRepositoryPort,
                hlsPackageRepositoryPort, TEST_CLOCK::get, transactionManager, List.of()
        );
        // Claim specifically until we get our job (mark other earlier jobs' lease as active so this one is next)
        ClaimedVideoPackagingLease lease = claimSpecificJob(claimer, job.getId());

        String validEffJson = "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":["
                + "{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":8,\"bandwidth\":3200000,\"codecs\":\"avc1.640028\",\"level\":\"4.0\"},"
                + "{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":8,\"bandwidth\":8200000,\"codecs\":\"avc1.640033\",\"level\":\"5.1\"}"
                + "],\"audio\":null}";

        // 1. Invalid candidates MUST fail closed with ZERO supersession & ZERO new rows in MySQL!
        assertThatThrownBy(() -> completeHybridJobUseCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, lease.jobId(), lease.packageId(), "s12-worker", lease.leaseGeneration(), verId, 1,
                readyVideoRecord(assetId, verId, 8, "compat-h264-v1", "slow", validEffJson)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> completeHybridJobUseCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, lease.jobId(), lease.packageId(), "s12-worker", lease.leaseGeneration(), verId, 1,
                readyVideoRecord(assetId, verId, 6, "efficient-h264-v1", "slow", validEffJson)
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> completeHybridJobUseCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, lease.jobId(), lease.packageId(), "s12-worker", lease.leaseGeneration(), verId, 1,
                readyVideoRecord(assetId, verId, 8, "efficient-h264-v1", "slow",
                        "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":[{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":8,\"bandwidth\":8200000,\"codecs\":\"avc1.640033\",\"level\":\"5.1\"}],\"audio\":null}")
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> completeHybridJobUseCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, lease.jobId(), lease.packageId(), "s12-worker", lease.leaseGeneration(), verId, 1,
                readyVideoRecord(assetId, verId, 8, "efficient-h264-v1", "slow",
                        "{\"profile\":\"efficient-h264-v1\",\"segDur\":8,\"preset\":\"slow\",\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":8},{\"label\":\"2160p\",\"w\":3840,\"h\":1608,\"segs\":8}],\"audio\":null}")
        )).isInstanceOf(IllegalArgumentException.class);

        // Stale lease generation rejected
        assertThatThrownBy(() -> completeHybridJobUseCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, lease.jobId(), lease.packageId(), "s12-worker", lease.leaseGeneration() + 99, verId, 1,
                readyVideoRecord(assetId, verId, 8, "efficient-h264-v1", "slow", validEffJson)
        )).isInstanceOf(StalePackagingLeaseException.class);

        // Confirm initialReady is STILL READY and total rows for assetId == 1!
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM media_hls_track_packages WHERE id = ?", String.class, initialReady.id().toString()
        )).isEqualTo("READY");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_packages WHERE asset_id = ?", Integer.class, assetId.toString()
        )).isEqualTo(1);

        // 2. Valid candidate atomically supersedes unattached initialReady and publishes new READY row under uq_hls_track_pkg_one_ready
        TrackPackageRecord publishedEff = completeHybridJobUseCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, lease.jobId(), lease.packageId(), "s12-worker", lease.leaseGeneration(), verId, 1,
                readyVideoRecord(assetId, verId, 8, "efficient-h264-v1", "slow", validEffJson)
        );
        assertThat(publishedEff.status()).isEqualTo("READY");
        assertThat(publishedEff.encodingProfile()).isEqualTo("efficient-h264-v1");
        assertThat(publishedEff.effectiveX264Preset()).isEqualTo("slow");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM media_hls_track_packages WHERE id = ?", String.class, initialReady.id().toString()
        )).isEqualTo("SUPERSEDED");

        // 3. Attach a READY AUDIO_ONLY package to publishedEff, then verify in-place supersession fails closed!
        UUID audAssetId = UUID.randomUUID();
        UUID audVerId = UUID.randomUUID();
        insertSyntheticAssetAndVersion(audAssetId, audVerId, "AUDIO", "opt03-mysql-s12-aud");
        trackPackagePort.saveNewReadyPackage(readyAudioRecord(audAssetId, audVerId, publishedEff.id()));

        // Complete job 1, create job 2 requesting compat-h264-v1 (different profile) -> MUST be rejected by audio-backed guard!
        completeHybridJobUseCase.completeVerifiedHybridJob(
                assetId, lease.jobId(), lease.packageId(), "s12-worker", lease.leaseGeneration(), publishedEff.id()
        );
        CreateMediaVideoPackagingJobUseCase createCompat2 = new CreateMediaVideoPackagingJobUseCase(
                mediaAssetRepositoryPort, mediaAssetVersionRepositoryPort, packagingJobRepositoryPort,
                hlsPackageRepositoryPort, TEST_CLOCK::get, HlsEncodingProfile.COMPAT_H264_V1, 6, "veryfast"
        );
        MediaVideoPackagingJob job2 = new TransactionTemplate(transactionManager)
                .execute(s -> createCompat2.execute(assetId, MediaVideoPackagingMode.HYBRID, "1080p", 3));
        ClaimedVideoPackagingLease lease2 = claimSpecificJob(claimer, job2.getId());
        assertThatThrownBy(() -> completeHybridJobUseCase.publishVerifiedVideoOnlyReadyPackage(
                assetId, lease2.jobId(), lease2.packageId(), "s12-worker", lease2.leaseGeneration(), verId, 1,
                readyVideoRecord(assetId, verId, 6, "compat-h264-v1", "veryfast",
                        "{\"profile\":\"compat-h264-v1\",\"segDur\":6,\"preset\":\"veryfast\",\"video\":[{\"label\":\"1080p\",\"w\":1920,\"h\":804,\"segs\":10}],\"audio\":null}")
        )).isInstanceOf(MediaPackagingModeConflictException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM media_hls_track_packages WHERE id = ?", String.class, publishedEff.id().toString()
        )).isEqualTo("READY");

        // 4. Explicit MySQL transaction rollback proof after a real write
        UUID rollbackAssetId = UUID.randomUUID();
        UUID rollbackVerId = UUID.randomUUID();
        insertSyntheticAssetAndVersion(rollbackAssetId, rollbackVerId, "VIDEO", "opt03-mysql-s12-rb");
        TransactionTemplate rbTx = new TransactionTemplate(transactionManager);
        rbTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        assertThatThrownBy(() -> rbTx.executeWithoutResult(status -> {
            trackPackagePort.saveNewReadyPackage(readyVideoRecord(
                    rollbackAssetId, rollbackVerId, 8, "efficient-h264-v1", "slow", validEffJson
            ));
            throw new IllegalStateException("Forced rollback verification");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM media_hls_track_packages WHERE asset_id = ?", Integer.class, rollbackAssetId.toString()
        )).isZero();
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private ClaimedVideoPackagingLease claimSpecificJob(ClaimMediaVideoPackagingJobUseCase claimer, UUID targetJobId) {
        for (int i = 0; i < 10; i++) {
            ClaimedVideoPackagingLease lease = claimer.claimNext(
                    "s12-worker", Duration.ofMinutes(10), StorageProviderId.of("r2-hls"),
                    "kiemlai-pub", 6, MediaVideoPackagingMode.HYBRID
            ).orElseThrow();
            if (lease.jobId().equals(targetJobId)) {
                return lease;
            }
        }
        throw new IllegalStateException("Failed to claim target job " + targetJobId);
    }

    private void insertSyntheticAssetAndVersion(UUID assetId, UUID versionId, String mediaType, String clientTag) {
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_assets (
                    id, media_type, visibility, status, current_version_number,
                    created_at, updated_at, client_tag, persistence_version
                ) VALUES (?, ?, 'PUBLIC', 'ACTIVE', 1, ?, ?, ?, 0)
                """, assetId.toString(), mediaType, ts, ts, clientTag);
        jdbcTemplate.update("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, storage_provider_id, storage_key,
                    content_hash, mime_type, size_bytes, original_filename, created_at
                ) VALUES (?, ?, 1, 'local-first', ?, ?, ?, 1048576, 'fixture.mp4', ?)
                """, versionId.toString(), assetId.toString(), "opt03/" + assetId + ".mp4",
                UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""),
                "VIDEO".equals(mediaType) ? "video/mp4" : "audio/mp4", ts);
    }

    private void insertRawJob(UUID assetId, UUID verId, String profile, Integer segDur, String preset) {
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number, packaging_mode,
                    requested_renditions, encoding_profile, effective_segment_duration_seconds, effective_x264_preset,
                    status, lease_generation, attempt_count, max_attempts, next_attempt_at,
                    created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'HYBRID', '1080p', ?, ?, ?, 'SUCCEEDED', 0, 1, 3, ?, ?, ?, 0)
                """, UUID.randomUUID().toString(), assetId.toString(), verId.toString(), profile, segDur, preset, ts, ts, ts);
    }

    private void insertRawTrackPkg(UUID assetId, UUID verId, String profile, String preset, int segDur) {
        UUID pkgUuid = UUID.randomUUID();
        String prefix = "objects/hls/video/" + assetId + "/v1/" + pkgUuid + "/";
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, entry_manifest_sha256,
                    segment_duration_seconds, encoding_profile, effective_x264_preset,
                    status, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 'VIDEO_ONLY', 'PUBLIC_HLS', 'r2-hls', 'kiemlai-pub', ?, ?, ?, ?, ?, ?, 'SUPERSEDED', ?, ?, 0)
                """, UUID.randomUUID().toString(), assetId.toString(), verId.toString(), pkgUuid.toString(),
                prefix, prefix + "master.m3u8", "a".repeat(64), segDur, profile, preset, ts, ts);
    }

    private void assertMySqlCheckRejected(String label, Runnable sqlAction) {
        Throwable caught = null;
        try {
            sqlAction.run();
        } catch (Throwable ex) {
            caught = ex;
        }
        assertThat(caught).as("Expected MySQL CHECK rejection for %s", label).isNotNull();
        SQLException sqlEx = findSqlException(caught);
        assertThat((Object) sqlEx).as("Expected SQLException root cause for %s", label).isNotNull();
        assertThat(sqlEx.getErrorCode()).as("Expected MySQL Error 3819 for %s", label).isEqualTo(3819);
        assertThat(sqlEx.getSQLState()).as("Expected SQLState HY000 for %s", label).isEqualTo("HY000");
        System.out.printf("OPT03_CHECK_REJECTED[%s]: errorCode=%d sqlState=%s%n",
                label, sqlEx.getErrorCode(), sqlEx.getSQLState());
    }

    private static SQLException findSqlException(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof SQLException s) {
                return s;
            }
            cur = cur.getCause();
        }
        return null;
    }

    private static TrackPackageRecord readyVideoRecord(
            UUID assetId,
            UUID verId,
            int segDur,
            String profile,
            String preset,
            String renditionsJson
    ) {
        UUID pkgUuid = UUID.randomUUID();
        String prefix = "objects/hls/video/" + assetId + "/v1/" + pkgUuid + "/";
        return new TrackPackageRecord(
                UUID.randomUUID(), assetId, verId, 1, pkgUuid,
                HlsPackageMode.VIDEO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", prefix, prefix + "master.m3u8", "a".repeat(64),
                null, segDur, 80.0, null, null, renditionsJson,
                "{\"artifacts\":[\"master.m3u8\"]}", 10_000_000L, 12,
                "READY", T0, T0, T0, profile, preset
        );
    }

    private static TrackPackageRecord readyAudioRecord(UUID audioAssetId, UUID audioVerId, UUID targetVideoPkgId) {
        UUID pkgUuid = UUID.randomUUID();
        String prefix = "objects/hls/audio/" + audioAssetId + "/v1/" + pkgUuid + "/";
        return new TrackPackageRecord(
                UUID.randomUUID(), audioAssetId, audioVerId, 1, pkgUuid,
                HlsPackageMode.AUDIO_ONLY, HlsStorageDestination.PUBLIC_HLS,
                "r2-hls", "kiemlai-pub", prefix, prefix + "playlist.m3u8", "b".repeat(64),
                targetVideoPkgId, 8, 80.0, 48000, 2,
                "{\"mode\":\"AUDIO_ONLY\",\"audio\":{\"codec\":\"aac-lc\",\"kbps\":128,\"peakBps\":141000,\"avgBps\":128200,\"ch\":2,\"hz\":48000,\"segs\":10}}",
                "{\"artifacts\":[\"playlist.m3u8\"]}", 1_300_000L, 12,
                "READY", T0, T0, T0, null, null
        );
    }
}
