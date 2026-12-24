package com.universe.media.infrastructure.persistence;

import com.universe.media.application.hls.HlsRenditionOwnershipService;
import com.universe.media.application.hls.HlsRenditionOwnershipService.DeletionReservationLease;
import com.universe.media.application.hls.HlsRenditionOwnershipService.RenditionAttachmentSpec;
import com.universe.media.application.hls.HlsRenditionOwnershipService.RollbackRetentionClearance;
import com.universe.media.application.hls.HlsRenditionStorageAccountingService;
import com.universe.media.application.hls.HlsRenditionStorageAccountingService.AssetHlsStorageReport;
import com.universe.media.application.ports.storage.HlsPackageKeyValidator;
import com.universe.media.application.ports.storage.HlsPackageMode;
import com.universe.media.application.ports.storage.HlsStorageKeyFormat;
import com.universe.media.domain.ContentHash;
import com.universe.media.domain.HlsBitstreamProvenance;
import com.universe.media.domain.HlsEncodingProfile;
import com.universe.media.domain.HlsPackageRenditionRefRole;
import com.universe.media.domain.HlsRenditionObjectInventory;
import com.universe.media.domain.HlsRenditionReusePolicy;
import com.universe.media.domain.HlsRenditionVisibilityScope;
import com.universe.media.domain.HlsVideoRenditionStatus;
import com.universe.media.domain.MediaHlsVideoRendition;
import com.universe.media.domain.StorageKey;
import com.universe.shared.time.ClockPort;
import com.universe.test.TestDatabaseSupport;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.junit.jupiter.api.AfterAll;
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
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * MS08-VIDEO-OPTIMIZATION04A-CONCURRENCY-FINAL01: Isolated Real MySQL 8 Acceptance &
 * InnoDB REPEATABLE READ Current-Read Regression Suite.
 *
 * <p>Strictly disabled by default; runs ONLY when {@code MS08_OPT04A_MYSQL_ENABLED=true} and
 * {@code TEST_MYSQL_PASS} are explicitly provided for local loopback {@code kiemlai_test} (port 3306).
 * Holds a cooperative dual-layer exclusivity lease (OS file lock + MySQL advisory {@code GET_LOCK})
 * across the entire run, cleans up all synthetic rows in {@code @AfterAll}, and releases the lease.
 */
@EnabledIfEnvironmentVariable(named = "MS08_OPT04A_MYSQL_ENABLED", matches = "(?i)^true$")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(value = 240, unit = TimeUnit.SECONDS)
@DisplayName("MS08-VIDEO-OPTIMIZATION04A Real MySQL 8 Acceptance & InnoDB Current-Read Suite (kiemlai_test)")
class HlsVideoRenditionMySqlAcceptanceTest {

    private static final Instant T0 = Instant.parse("2026-12-24T04:00:00Z");
    private static final AtomicReference<Instant> TEST_CLOCK = new AtomicReference<>(T0);
    private static final CopyOnWriteArrayList<String> CAPTURED_SQL = new CopyOnWriteArrayList<>();

    private static final ContentHash SOURCE_SHA = ContentHash.of("a".repeat(64));
    private static final ContentHash INIT_SHA = ContentHash.of("b".repeat(64));
    private static final ContentHash PLAYLIST_SHA = ContentHash.of("c".repeat(64));
    private static final ContentHash SEG1_SHA = ContentHash.of("d".repeat(64));
    private static final ContentHash SEG2_SHA = ContentHash.of("e".repeat(64));
    private static final ContentHash SEG3_SHA = ContentHash.of("f".repeat(64));
    private static final ContentHash TIMELINE_DIGEST =
            HlsRenditionReusePolicy.computeSegmentTimelineDigest(List.of(8.0, 8.0, 5.64));

    private static volatile boolean preBootExecuted = false;
    private static volatile HlsVideoRenditionMySqlGuard.ExclusiveFixtureLease heldFixtureLease;
    private static volatile int cleanBootstrapMigrationCount = 0;
    private static volatile int cleanBootstrapMaxVersion = 0;

    private static final UUID HIST_ASSET_ID = UUID.fromString("44444444-1111-4111-8111-111111111101");
    private static final UUID HIST_VERSION_ID = UUID.fromString("44444444-1111-4111-8111-111111111102");
    private static final UUID HIST_TRACK_PKG_ID = UUID.fromString("44444444-1111-4111-8111-111111111103");
    private static final UUID HIST_TRACK_PKG_UUID = UUID.fromString("44444444-1111-4111-8111-111111111104");

    private final List<UUID> createdAssetIds = new CopyOnWriteArrayList<>();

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
        ClockPort opt04aMySqlClockPort() {
            return TEST_CLOCK::get;
        }
    }

    @DynamicPropertySource
    static void configureIsolatedLocalMySql(DynamicPropertyRegistry registry) {
        HlsVideoRenditionMySqlGuard.ValidatedTarget target = HlsVideoRenditionMySqlGuard.validateAndResolve();

        if (!preBootExecuted) {
            // Acquire and HOLD dual-layer cooperative exclusivity lease (OS file lock + MySQL GET_LOCK)
            heldFixtureLease = HlsVideoRenditionMySqlGuard.acquireExclusiveFixtureLease(target);
            var id = heldFixtureLease.serverIdentity();
            System.out.printf("OPT04A_MYSQL_PREFLIGHT: version=%s hostname=%s port=%d schema=%s advisoryLock=%s osLock=%s%n",
                    id.version(), id.hostname(), id.port(), id.currentDatabase(),
                    heldFixtureLease.advisoryLockName(), heldFixtureLease.osLockPath());

            // Phase 1: Clean empty-schema V1..V113 bootstrap verification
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
            System.out.printf("OPT04A_CLEAN_BOOTSTRAP: applied=%d maxVersion=%d%n",
                    cleanBootstrapMigrationCount, cleanBootstrapMaxVersion);

            // Phase 2: Independent V112 -> V113 upgrade preparation
            TestDatabaseSupport.resetTestDatabase(target.schema());
            Flyway v112Flyway = Flyway.configure()
                    .dataSource(target.jdbcUrl(), target.user(), target.password())
                    .locations("classpath:db/migration")
                    .target("112")
                    .baselineOnMigrate(false)
                    .validateOnMigrate(true)
                    .cleanDisabled(true)
                    .load();
            v112Flyway.migrate();
            seedHistoricalV112Fixture(target);
            preBootExecuted = true;
        }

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
        registry.add("security.remember-me.key", () -> "opt04a-synthetic-remember-me-key-only-000111");
        registry.add("spring.security.oauth2.client.registration.google.client-id", () -> "opt04a-synthetic-client-id");
        registry.add("spring.security.oauth2.client.registration.google.client-secret", () -> "opt04a-synthetic-client-secret");
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> 2525);
        registry.add("spring.mail.username", () -> "opt04a-disabled@example.test");
        registry.add("spring.mail.password", () -> "opt04a-synthetic-mail-disabled");
    }

    private static void seedHistoricalV112Fixture(HlsVideoRenditionMySqlGuard.ValidatedTarget target) {
        Timestamp ts = Timestamp.from(T0.minus(Duration.ofDays(3)));
        try (Connection conn = DriverManager.getConnection(target.jdbcUrl(), target.user(), target.password())) {
            conn.setAutoCommit(false);
            insertAssetAndVersionRaw(conn, HIST_ASSET_ID, HIST_VERSION_ID, "VIDEO", "PUBLIC",
                    "opt04a-hist-v112", "local-first", "opt04a/hist/ep1.mp4", SOURCE_SHA.value(), "video/mp4", ts);
            String prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                    HlsPackageMode.VIDEO_ONLY, HIST_ASSET_ID, 1, HIST_TRACK_PKG_UUID, HlsStorageKeyFormat.V2
            ).value();
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO media_hls_track_packages (
                        id, asset_id, source_version_id, source_version_number, package_uuid,
                        package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                        base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                        segment_duration_seconds, encoding_profile, effective_x264_preset, duration_seconds,
                        renditions_json, artifacts_manifest_json, total_size_bytes, object_count, status,
                        created_at, verified_at, ready_at, updated_at, persistence_version
                    ) VALUES (?, ?, ?, 1, ?, 'VIDEO_ONLY', 'PUBLIC_HLS', 'r2-hls', 'kiemlai-hls-public',
                              ?, ?, ?, NULL, 8, 'efficient-h264-v1', 'slow', 21.64,
                              '[]', '[]', 23604824, 11, 'READY', ?, ?, ?, ?, 0)
                    """)) {
                ps.setString(1, HIST_TRACK_PKG_ID.toString());
                ps.setString(2, HIST_ASSET_ID.toString());
                ps.setString(3, HIST_VERSION_ID.toString());
                ps.setString(4, HIST_TRACK_PKG_UUID.toString());
                ps.setString(5, prefix);
                ps.setString(6, prefix + "master.m3u8");
                ps.setString(7, INIT_SHA.value());
                ps.setTimestamp(8, ts);
                ps.setTimestamp(9, ts);
                ps.setTimestamp(10, ts);
                ps.setTimestamp(11, ts);
                ps.executeUpdate();
            }
            conn.commit();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to seed V112 historical fixture: " + ex.getMessage(), ex);
        }
    }

    private static void insertAssetAndVersionRaw(
            Connection conn, UUID assetId, UUID versionId, String mediaType, String visibility,
            String clientTag, String providerId, String storageKey, String sha256, String mimeType, Timestamp ts
    ) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, client_tag, created_at, updated_at)
                VALUES (?, ?, ?, 'ACTIVE', 1, ?, ?, ?)
                """)) {
            ps.setString(1, assetId.toString());
            ps.setString(2, mediaType);
            ps.setString(3, visibility);
            ps.setString(4, clientTag);
            ps.setTimestamp(5, ts);
            ps.setTimestamp(6, ts);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, content_hash, size_bytes, mime_type,
                    storage_provider_id, storage_key, original_filename, created_at
                ) VALUES (?, ?, 1, ?, 1825810177, ?, ?, ?, 'ep1.mp4', ?)
                """)) {
            ps.setString(1, versionId.toString());
            ps.setString(2, assetId.toString());
            ps.setString(3, sha256);
            ps.setString(4, mimeType);
            ps.setString(5, providerId);
            ps.setString(6, storageKey);
            ps.setTimestamp(7, ts);
            ps.executeUpdate();
        }
    }

    @Autowired private DataSource dataSource;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private JpaMediaHlsVideoRenditionAdapter renditionAdapter;
    @Autowired private HlsRenditionOwnershipService ownershipService;
    @Autowired private HlsRenditionStorageAccountingService accountingService;

    @AfterAll
    void cleanUpSyntheticRowsAndReleaseFixtureExclusivityLock() {
        try {
            List<UUID> allAssets = new ArrayList<>(createdAssetIds);
            allAssets.add(HIST_ASSET_ID);
            for (UUID aid : allAssets) {
                String s = aid.toString();
                jdbcTemplate.update("DELETE FROM media_hls_package_rendition_refs WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_hls_video_renditions WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_hls_track_packages WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_video_hls_packages WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_asset_versions WHERE asset_id = ?", s);
                jdbcTemplate.update("DELETE FROM media_assets WHERE id = ?", s);
            }
        } finally {
            if (heldFixtureLease != null) {
                heldFixtureLease.close();
                System.out.println("OPT04A_FIXTURE_LOCK: released=true");
            }
        }
    }

    @Test
    @Order(1)
    @DisplayName("1. Held cooperative fixture exclusivity, clean V1..V113 bootstrap, V112->V113 upgrade, Hibernate validate")
    void verifiesExclusivityLockBootstrapUpgradeAndHistoricalRowPreservation() throws Exception {
        // Verify cooperative dual-layer fixture exclusivity is actively held right now!
        assertThat(heldFixtureLease).isNotNull();
        assertThat(heldFixtureLease.isActive()).isTrue();
        try (Connection probeConn = dataSource.getConnection();
             PreparedStatement ps = probeConn.prepareStatement("SELECT GET_LOCK(?, 0)")) {
            ps.setString(1, HlsVideoRenditionMySqlGuard.MYSQL_ADVISORY_LOCK_NAME);
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                // Another connection MUST observe 0 (lock already held by our ExclusiveFixtureLease!)
                assertThat(rs.getInt(1)).isEqualTo(0);
            }
        }
        System.out.println("OPT04A_FIXTURE_LOCK: secondConnectionGetLockReturned=0 (exclusivity verified)");

        assertThat(cleanBootstrapMigrationCount).isGreaterThanOrEqualTo(113);
        assertThat(cleanBootstrapMaxVersion).isGreaterThanOrEqualTo(113);

        Integer v113Count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM flyway_schema_history WHERE version = '113' AND success = 1", Integer.class
        );
        assertThat(v113Count).isEqualTo(1);

        Map<String, Object> histPkg = jdbcTemplate.queryForMap(
                "SELECT status, encoding_profile, effective_x264_preset, total_size_bytes FROM media_hls_track_packages WHERE id = ?",
                HIST_TRACK_PKG_ID.toString()
        );
        assertThat(histPkg.get("status")).isEqualTo("READY");
        assertThat(histPkg.get("encoding_profile")).isEqualTo("efficient-h264-v1");
        assertThat(histPkg.get("effective_x264_preset")).isEqualTo("slow");
        assertThat(((Number) histPkg.get("total_size_bytes")).longValue()).isEqualTo(23_604_824L);
    }

    @Test
    @Order(2)
    @DisplayName("2. Real MySQL CHECK, UNIQUE, composite FK, and ON DELETE RESTRICT constraint enforcement")
    void enforcesRealMysqlCheckUniqueCompositeFkAndRestrictConstraints() {
        UUID assetA = UUID.randomUUID();
        UUID verA = UUID.randomUUID();
        UUID assetB = UUID.randomUUID();
        UUID verB = UUID.randomUUID();
        seedAssetVersion(assetA, verA, "opt04a-chk-a");
        seedAssetVersion(assetB, verB, "opt04a-chk-b");
        UUID pkgA = insertVideoTrackPackage(assetA, verA, "READY", null, null, 4096L);

        UUID rId = UUID.randomUUID();
        UUID rUuid = UUID.randomUUID();
        String rPrefix = HlsPackageKeyValidator.buildRenditionPrefix(assetA, 1, rUuid, HlsStorageKeyFormat.V2).value();
        HlsRenditionObjectInventory inv = sampleInventory(23_604_824L);
        Timestamp ts = Timestamp.from(T0);

        // 2a. VERIFIED_AVAILABLE with NULL actual_width MUST fail CHECK
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_video_renditions (
                    id, rendition_uuid, asset_id, source_version_id, source_version_number, source_content_sha256,
                    quality_tier, encoding_profile, effective_x264_preset, effective_segment_duration_seconds,
                    visibility_scope, storage_provider_id, storage_bucket_name, rendition_prefix, playlist_key,
                    init_segment_key, init_segment_sha256, actual_codec_string, actual_width, actual_height,
                    actual_frame_rate, actual_h264_profile, actual_h264_level, verified_max_ref_frames,
                    bitstream_provenance, segment_count, duration_seconds, segment_timeline_digest_sha256,
                    inventory_digest_sha256, peak_bitrate_bps, average_bitrate_bps, total_size_bytes, object_count,
                    status, attempt_fence_token, verified_at, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, ?, 1, ?, '2160p', 'efficient-h264-v1', 'slow', 8,
                          'PUBLIC_DELIVERY', 'r2-hls', 'kiemlai-hls-public', ?, ?, ?,
                          ?, 'avc1.640033', NULL, 1608, 25.0, 'High', '5.1', 4,
                          'SPS_AVCC_VERIFIED', 3, 21.64, ?, ?, 8500000, 7000000, 23604824, 5,
                          'VERIFIED_AVAILABLE', 'att-1', ?, ?, ?, 0)
                """,
                rId.toString(), rUuid.toString(), assetA.toString(), verA.toString(), SOURCE_SHA.value(),
                rPrefix, rPrefix + "playlist.m3u8", rPrefix + "init.mp4",
                INIT_SHA.value(), TIMELINE_DIGEST.value(), inv.canonicalInventoryDigest().value(), ts, ts, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_vid_rend_verified_evidence");

        // 2b. efficient-h264-v1 with ref=5 MUST fail CHECK
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_video_renditions (
                    id, rendition_uuid, asset_id, source_version_id, source_version_number, source_content_sha256,
                    quality_tier, encoding_profile, effective_x264_preset, effective_segment_duration_seconds,
                    visibility_scope, storage_provider_id, storage_bucket_name, rendition_prefix, playlist_key,
                    init_segment_key, init_segment_sha256, actual_codec_string, actual_width, actual_height,
                    actual_frame_rate, actual_h264_profile, actual_h264_level, verified_max_ref_frames,
                    bitstream_provenance, segment_count, duration_seconds, segment_timeline_digest_sha256,
                    inventory_digest_sha256, peak_bitrate_bps, average_bitrate_bps, total_size_bytes, object_count,
                    status, attempt_fence_token, verified_at, created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, ?, 1, ?, '2160p', 'efficient-h264-v1', 'slow', 8,
                          'PUBLIC_DELIVERY', 'r2-hls', 'kiemlai-hls-public', ?, ?, ?,
                          ?, 'avc1.640033', 3840, 1608, 25.0, 'High', '5.1', 5,
                          'SPS_AVCC_VERIFIED', 3, 21.64, ?, ?, 8500000, 7000000, 23604824, 5,
                          'VERIFIED_AVAILABLE', 'att-1', ?, ?, ?, 0)
                """,
                rId.toString(), rUuid.toString(), assetA.toString(), verA.toString(), SOURCE_SHA.value(),
                rPrefix, rPrefix + "playlist.m3u8", rPrefix + "init.mp4",
                INIT_SHA.value(), TIMELINE_DIGEST.value(), inv.canonicalInventoryDigest().value(), ts, ts, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_vid_rend_efficient_verified");

        MediaHlsVideoRendition savedR4k = saveVerifiedRenditionViaAdapter(assetA, verA, "2160p", 1_700_000_000L);
        MediaHlsVideoRendition savedR1080 = saveVerifiedRenditionViaAdapter(assetA, verA, "1080p", 700_000_000L);

        // 2c. Composite FK rejects cross-asset ref
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_package_rendition_refs (
                    id, package_id, rendition_id, asset_id, source_version_id, source_version_number,
                    quality_tier, sort_order, ref_role, reservation_token, created_at
                ) VALUES (?, ?, ?, ?, ?, 1, '2160p', 0, 'ACTIVE_PACKAGE', NULL, ?)
                """,
                UUID.randomUUID().toString(), pkgA.toString(), savedR4k.getId().toString(),
                assetB.toString(), verB.toString(), ts
        )).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("fk_hls_pkg_rend_ref_rend_identity");

        // 2d. Token CHECK constraints
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_package_rendition_refs (
                    id, package_id, rendition_id, asset_id, source_version_id, source_version_number,
                    quality_tier, sort_order, ref_role, reservation_token, created_at
                ) VALUES (?, ?, ?, ?, ?, 1, '2160p', 0, 'IN_PROGRESS_PUBLICATION', '   ', ?)
                """,
                UUID.randomUUID().toString(), pkgA.toString(), savedR4k.getId().toString(),
                assetA.toString(), verA.toString(), ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_pkg_rend_ref_in_prog_token");

        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_package_rendition_refs (
                    id, package_id, rendition_id, asset_id, source_version_id, source_version_number,
                    quality_tier, sort_order, ref_role, reservation_token, created_at
                ) VALUES (?, ?, ?, ?, ?, 1, '2160p', 0, 'ACTIVE_PACKAGE', 'illegal-token', ?)
                """,
                UUID.randomUUID().toString(), pkgA.toString(), savedR4k.getId().toString(),
                assetA.toString(), verA.toString(), ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_pkg_rend_ref_non_in_prog_token");

        ownershipService.attachVerifiedRenditionsToPackage(
                assetA, pkgA, List.of(new RenditionAttachmentSpec(savedR4k.getId(), 0)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        );

        // 2e. Duplicate sort_order fails uq_hls_pkg_rend_ref_pkg_sort
        assertThatThrownBy(() -> jdbcTemplate.update("""
                INSERT INTO media_hls_package_rendition_refs (
                    id, package_id, rendition_id, asset_id, source_version_id, source_version_number,
                    quality_tier, sort_order, ref_role, reservation_token, created_at
                ) VALUES (?, ?, ?, ?, ?, 1, '1080p', 0, 'ACTIVE_PACKAGE', NULL, ?)
                """,
                UUID.randomUUID().toString(), pkgA.toString(), savedR1080.getId().toString(),
                assetA.toString(), verA.toString(), ts
        )).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_hls_pkg_rend_ref_pkg_sort");

        // 2f. ON DELETE RESTRICT blocks deleting referenced package or rendition
        assertThatThrownBy(() -> jdbcTemplate.update(
                "DELETE FROM media_hls_track_packages WHERE id = ?", pkgA.toString()
        )).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "DELETE FROM media_hls_video_renditions WHERE id = ?", savedR4k.getId().toString()
        )).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @Order(3)
    @DisplayName("3. InnoDB REPEATABLE READ Stale-Snapshot Regressions (Cases A, B, C, D) via real services")
    void verifiesInnodbRepeatableReadCurrentReadsCasesAThroughD() {
        TransactionTemplate outerRepeatableReadTx = new TransactionTemplate(transactionManager);
        outerRepeatableReadTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
        outerRepeatableReadTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        TransactionTemplate separateTxA = new TransactionTemplate(transactionManager);
        separateTxA.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        separateTxA.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);

        // ---- CASE A: Old REPEATABLE READ snapshot before reference creation ----
        UUID assetA = UUID.randomUUID();
        UUID verA = UUID.randomUUID();
        seedAssetVersion(assetA, verA, "opt04a-caseA");
        UUID pkgA = insertVideoTrackPackage(assetA, verA, "READY", null, null, 4096L);
        MediaHlsVideoRendition rendA = saveVerifiedRenditionViaAdapter(assetA, verA, "2160p", 1_700_000_000L);

        outerRepeatableReadTx.executeWithoutResult(status -> {
            String iso = jdbcTemplate.queryForObject("SELECT @@transaction_isolation", String.class);
            assertThat(iso).isEqualTo("REPEATABLE-READ");

            // Step 1: Establish stale consistent-read snapshot S0 showing 0 references
            long initialSnapRefs = renditionAdapter.countRefsByRenditionId(rendA.getId());
            assertThat(initialSnapRefs).isEqualTo(0L);

            // Step 2: Separate Transaction A attaches reference and COMMITS
            separateTxA.executeWithoutResult(sA -> ownershipService.attachVerifiedRenditionsToPackage(
                    assetA, pkgA, List.of(new RenditionAttachmentSpec(rendA.getId(), 0)),
                    HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
            ));

            // Prove ordinary non-locking COUNT still sees stale 0 in TX B!
            assertThat(renditionAdapter.countRefsByRenditionId(rendA.getId())).isEqualTo(0L);

            // Step 3: TX B invokes real transactional service (joins TX B!) -> MUST fail closed via FOR UPDATE current read!
            CAPTURED_SQL.clear();
            assertThatThrownBy(() -> ownershipService.reserveUnreferencedRenditionForDeletion(
                    assetA, rendA.getId(), "fence-stale-caseA", Duration.ofMinutes(10)
            ))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("package reference(s) still protect it");

            assertThat(CAPTURED_SQL)
                    .anyMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("media_hls_package_rendition_refs")
                            && sql.toLowerCase(Locale.ROOT).contains("for update"));
            // Joining TX B via Propagation.REQUIRED marks the outer transaction rollback-only on RuntimeException
            assertThat(status.isRollbackOnly()).isTrue();
            status.setRollbackOnly();
        });
        // Verify committed state remains VERIFIED_AVAILABLE with 1 valid ref intact
        assertThat(renditionAdapter.findById(rendA.getId()).orElseThrow().getStatus())
                .isEqualTo(HlsVideoRenditionStatus.VERIFIED_AVAILABLE);
        assertThat(renditionAdapter.countRefsByRenditionId(rendA.getId())).isEqualTo(1L);
        System.out.println("OPT04A_CASE_A_STALE_SNAPSHOT_DELETE: PASS (ordinaryCount=0 stale, FOR UPDATE rejected reservation)");

        // ---- CASE B: Deletion reservation first under separate TX while outer TX holds older snapshot + L1 entity ----
        UUID assetB = UUID.randomUUID();
        UUID verB = UUID.randomUUID();
        seedAssetVersion(assetB, verB, "opt04a-caseB");
        UUID pkgB = insertVideoTrackPackage(assetB, verB, "READY", null, null, 4096L);
        MediaHlsVideoRendition rendB = saveVerifiedRenditionViaAdapter(assetB, verB, "2160p", 1_700_000_000L);

        outerRepeatableReadTx.executeWithoutResult(status -> {
            // Establish older REPEATABLE READ snapshot AND populate Hibernate L1 cache with VERIFIED_AVAILABLE
            assertThat(renditionAdapter.findById(rendB.getId()).orElseThrow().getStatus())
                    .isEqualTo(HlsVideoRenditionStatus.VERIFIED_AVAILABLE);

            // Separate TX A reserves deletion and COMMITS
            separateTxA.executeWithoutResult(sA -> ownershipService.reserveUnreferencedRenditionForDeletion(
                    assetB, rendB.getId(), "fence-caseB", Duration.ofMinutes(10)
            ));

            // Older TX B attempts attachment -> MUST fail closed via FOR UPDATE current read + L1 refresh!
            assertThatThrownBy(() -> ownershipService.attachVerifiedRenditionsToPackage(
                    assetB, pkgB, List.of(new RenditionAttachmentSpec(rendB.getId(), 0)),
                    HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
            ))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("DELETION_RESERVED");
            assertThat(status.isRollbackOnly()).isTrue();
            status.setRollbackOnly();
        });
        assertThat(renditionAdapter.findById(rendB.getId()).orElseThrow().getStatus())
                .isEqualTo(HlsVideoRenditionStatus.DELETION_RESERVED);
        assertThat(renditionAdapter.countRefsByRenditionId(rendB.getId())).isEqualTo(0L);
        System.out.println("OPT04A_CASE_B_STALE_SNAPSHOT_ATTACH: PASS (FOR UPDATE + L1 refresh saw DELETION_RESERVED, rejected attach)");

        // ---- CASE C: Existing reference idempotency / occupied sortOrder / reservation ownership under stale snapshot ----
        UUID assetC = UUID.randomUUID();
        UUID verC = UUID.randomUUID();
        seedAssetVersion(assetC, verC, "opt04a-caseC");
        UUID pkgC = insertVideoTrackPackage(assetC, verC, "PROCESSING", null, null, 4096L);
        MediaHlsVideoRendition rendC4k = saveVerifiedRenditionViaAdapter(assetC, verC, "2160p", 1_700_000_000L);
        MediaHlsVideoRendition rendC1080 = saveVerifiedRenditionViaAdapter(assetC, verC, "1080p", 700_000_000L);

        // Case C1: stale snapshot cannot hide existing publication reservationToken ownership
        outerRepeatableReadTx.executeWithoutResult(status -> {
            assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(pkgC)).isEmpty();

            // Separate TX A attaches rendC4k at sortOrder=0 with reservationToken="pub-owner" and COMMITS
            separateTxA.executeWithoutResult(sA -> ownershipService.attachVerifiedRenditionsToPackage(
                    assetC, pkgC, List.of(new RenditionAttachmentSpec(rendC4k.getId(), 0)),
                    HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "pub-owner"
            ));

            // Older TX B with stale reservationToken MUST fail closed
            assertThatThrownBy(() -> ownershipService.attachVerifiedRenditionsToPackage(
                    assetC, pkgC, List.of(new RenditionAttachmentSpec(rendC4k.getId(), 0)),
                    HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "pub-STALE"
            ))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("different publication attempt");
            assertThat(status.isRollbackOnly()).isTrue();
            status.setRollbackOnly();
        });

        // Case C2: stale snapshot cannot hide occupied sortOrder=0 on a second rendition
        UUID pkgC2 = insertVideoTrackPackage(assetC, verC, "PROCESSING", null, null, 4096L);
        outerRepeatableReadTx.executeWithoutResult(status -> {
            assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(pkgC2)).isEmpty();

            separateTxA.executeWithoutResult(sA -> ownershipService.attachVerifiedRenditionsToPackage(
                    assetC, pkgC2, List.of(new RenditionAttachmentSpec(rendC4k.getId(), 0)),
                    HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "pub-owner"
            ));

            // Older TX B attempting occupied sortOrder=0 for rendC1080 with owner token MUST fail closed
            assertThatThrownBy(() -> ownershipService.attachVerifiedRenditionsToPackage(
                    assetC, pkgC2, List.of(new RenditionAttachmentSpec(rendC1080.getId(), 0)),
                    HlsPackageRenditionRefRole.IN_PROGRESS_PUBLICATION, "pub-owner"
            ))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already occupies sortOrder 0");
            assertThat(status.isRollbackOnly()).isTrue();
            status.setRollbackOnly();
        });
        assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(pkgC)).hasSize(1);
        assertThat(renditionAdapter.findRefsByPackageIdOrderBySortOrderAsc(pkgC2)).hasSize(1);
        System.out.println("OPT04A_CASE_C_STALE_SNAPSHOT_IDEMPOTENCY: PASS (occupied sortOrder & reservation token enforced)");

        // ---- CASE D: Transaction rollback leaves zero committed references ----
        UUID assetD = UUID.randomUUID();
        UUID verD = UUID.randomUUID();
        seedAssetVersion(assetD, verD, "opt04a-caseD");
        UUID pkgD = insertVideoTrackPackage(assetD, verD, "READY", null, null, 4096L);
        MediaHlsVideoRendition rendD = saveVerifiedRenditionViaAdapter(assetD, verD, "2160p", 1_700_000_000L);

        outerRepeatableReadTx.executeWithoutResult(status -> {
            ownershipService.attachVerifiedRenditionsToPackage(
                    assetD, pkgD, List.of(new RenditionAttachmentSpec(rendD.getId(), 0)),
                    HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
            );
            // Visible inside uncommitted TX, then force rollback
            assertThat(renditionAdapter.findRefsByRenditionIdForUpdateOrderByIdAsc(rendD.getId())).hasSize(1);
            status.setRollbackOnly();
        });
        // Separate transaction MUST observe 0 committed references
        long postRollbackRefs = separateTxA.execute(s -> renditionAdapter.countRefsByRenditionId(rendD.getId()));
        assertThat(postRollbackRefs).isEqualTo(0L);
        System.out.println("OPT04A_CASE_D_ROLLBACK: PASS (committed refs after forced rollback = 0)");
    }

    @Test
    @Order(4)
    @DisplayName("4. Case E: Multi-threaded InnoDB attach-vs-delete race & opposite-order multi-rendition lock + rollback retention")
    void verifiesCaseEMultiThreadedConcurrencyAndRollbackRetention() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AtomicInteger attachWonCount = new AtomicInteger();
        AtomicInteger deleteWonCount = new AtomicInteger();
        int trials = 6;
        try {
            for (int i = 0; i < trials; i++) {
                UUID assetId = UUID.randomUUID();
                UUID verId = UUID.randomUUID();
                seedAssetVersion(assetId, verId, "opt04a-conc-" + i);
                UUID pkgId = insertVideoTrackPackage(assetId, verId, "READY", null, null, 4096L);
                MediaHlsVideoRendition r = saveVerifiedRenditionViaAdapter(assetId, verId, "2160p", 1_700_000_000L);

                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<Boolean> attachFuture = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        ownershipService.attachVerifiedRenditionsToPackage(
                                assetId, pkgId, List.of(new RenditionAttachmentSpec(r.getId(), 0)),
                                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
                        );
                        return true;
                    } catch (IllegalStateException expectedDomainReject) {
                        assertThat(expectedDomainReject.getMessage()).contains("DELETION_RESERVED");
                        return false;
                    } catch (CannotAcquireLockException transientLockConflict) {
                        return false;
                    }
                });
                Future<Boolean> deleteFuture = pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    try {
                        ownershipService.reserveUnreferencedRenditionForDeletion(
                                assetId, r.getId(), "fence-race-" + UUID.randomUUID().toString().substring(0, 8),
                                Duration.ofMinutes(10)
                        );
                        return true;
                    } catch (IllegalStateException expectedDomainReject) {
                        assertThat(expectedDomainReject.getMessage()).contains("package reference(s) still protect it");
                        return false;
                    } catch (CannotAcquireLockException transientLockConflict) {
                        return false;
                    }
                });

                boolean attached = attachFuture.get(30, TimeUnit.SECONDS);
                boolean reserved = deleteFuture.get(30, TimeUnit.SECONDS);

                assertThat(attached && reserved).isFalse();
                assertThat(attached || reserved).isTrue();

                MediaHlsVideoRendition post = renditionAdapter.findById(r.getId()).orElseThrow();
                long postRefs = renditionAdapter.countRefsByRenditionId(r.getId());
                if (attached) {
                    attachWonCount.incrementAndGet();
                    assertThat(post.getStatus()).isEqualTo(HlsVideoRenditionStatus.VERIFIED_AVAILABLE);
                    assertThat(postRefs).isEqualTo(1L);
                } else {
                    deleteWonCount.incrementAndGet();
                    assertThat(post.getStatus()).isEqualTo(HlsVideoRenditionStatus.DELETION_RESERVED);
                    assertThat(postRefs).isEqualTo(0L);
                }
            }
            System.out.printf("OPT04A_CONCURRENCY_ATTACH_VS_DELETE: trials=%d attachWon=%d deleteWon=%d tornStates=0%n",
                    trials, attachWonCount.get(), deleteWonCount.get());

            UUID multiAsset = UUID.randomUUID();
            UUID multiVer = UUID.randomUUID();
            seedAssetVersion(multiAsset, multiVer, "opt04a-multi-lock");
            UUID pkg1 = insertVideoTrackPackage(multiAsset, multiVer, "READY", null, null, 4096L);
            UUID pkg2 = insertVideoTrackPackage(multiAsset, multiVer, "SUPERSEDED", T0, T0.plus(Duration.ofDays(7)), 4096L);
            MediaHlsVideoRendition rA = saveVerifiedRenditionViaAdapter(multiAsset, multiVer, "2160p", 1_700_000_000L);
            MediaHlsVideoRendition rB = saveVerifiedRenditionViaAdapter(multiAsset, multiVer, "1080p", 700_000_000L);

            CyclicBarrier b2 = new CyclicBarrier(2);
            Future<Integer> f1 = pool.submit(() -> {
                b2.await(5, TimeUnit.SECONDS);
                return ownershipService.attachVerifiedRenditionsToPackage(
                        multiAsset, pkg1,
                        List.of(new RenditionAttachmentSpec(rA.getId(), 0), new RenditionAttachmentSpec(rB.getId(), 1)),
                        HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
                ).size();
            });
            Future<Integer> f2 = pool.submit(() -> {
                b2.await(5, TimeUnit.SECONDS);
                return ownershipService.attachVerifiedRenditionsToPackage(
                        multiAsset, pkg2,
                        List.of(new RenditionAttachmentSpec(rB.getId(), 1), new RenditionAttachmentSpec(rA.getId(), 0)),
                        HlsPackageRenditionRefRole.ROLLBACK_RETAINED, null
                ).size();
            });
            assertThat(f1.get(30, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(f2.get(30, TimeUnit.SECONDS)).isEqualTo(2);
            System.out.println("OPT04A_CONCURRENCY_MULTI_RENDITION: bothOppositeOrderAttachments=SUCCEEDED deadlocks=0");
        } finally {
            pool.shutdownNow();
        }

        // Rollback retention gate & persistence immutability on real MySQL
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        seedAssetVersion(assetId, verId, "opt04a-rollback");
        Instant purgeAfter = T0.plus(Duration.ofDays(7));
        UUID pkgSup = insertVideoTrackPackage(assetId, verId, "SUPERSEDED", T0, purgeAfter, 4096L);
        MediaHlsVideoRendition r4k = saveVerifiedRenditionViaAdapter(assetId, verId, "2160p", 1_700_000_000L);

        MediaHlsVideoRendition projected = renditionAdapter.findVerifiedByAssetAndSourceVersion(assetId, verId).get(0);
        assertThat(projected.getObjectsManifestJson()).isNull();
        assertThatThrownBy(() -> renditionAdapter.save(projected)).isInstanceOf(IllegalStateException.class);

        ownershipService.attachVerifiedRenditionsToPackage(
                assetId, pkgSup, List.of(new RenditionAttachmentSpec(r4k.getId(), 0)),
                HlsPackageRenditionRefRole.ROLLBACK_RETAINED, null
        );
        TEST_CLOCK.set(T0.plus(Duration.ofDays(2)));
        assertThatThrownBy(() -> ownershipService.releaseReferencesForRetiredPackage(
                assetId, pkgSup, new RollbackRetentionClearance(purgeAfter, "early attempt")
        )).isInstanceOf(IllegalStateException.class);

        TEST_CLOCK.set(purgeAfter.plusSeconds(1));
        assertThat(ownershipService.releaseReferencesForRetiredPackage(
                assetId, pkgSup, new RollbackRetentionClearance(purgeAfter, "retention elapsed")
        )).isEqualTo(1);
        TEST_CLOCK.set(T0);
    }

    @Test
    @Order(5)
    @DisplayName("5. Real MySQL storage accounting (P1->R4K, P2->R4K+R1080), bounded SQL count, and EXPLAIN plans")
    void verifiesRealMysqlStorageAccountingBoundedSqlCountAndExplainPlans() {
        UUID assetId = UUID.randomUUID();
        UUID verId = UUID.randomUUID();
        seedAssetVersion(assetId, verId, "opt04a-acct");

        UUID p1Rollback = insertVideoTrackPackage(assetId, verId, "SUPERSEDED", T0, T0.plus(Duration.ofDays(7)), 4096L);
        UUID p2Active = insertVideoTrackPackage(assetId, verId, "READY", null, null, 4096L);
        insertAudioTrackPackage(assetId, verId, p2Active, 26_000_000L);
        insertLegacyCombinedPackage(assetId, verId, 80_000_000L);

        MediaHlsVideoRendition r4k = saveVerifiedRenditionViaAdapter(assetId, verId, "2160p", 1_700_000_000L);
        MediaHlsVideoRendition r1080 = saveVerifiedRenditionViaAdapter(assetId, verId, "1080p", 700_000_000L);
        MediaHlsVideoRendition rRollbackOnly = saveVerifiedRenditionViaAdapter(assetId, verId, "720p", 350_000_000L);

        UUID stgUuid = UUID.randomUUID();
        StorageKey stgPrefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, stgUuid, HlsStorageKeyFormat.V2);
        renditionAdapter.save(MediaHlsVideoRendition.createStaging(
                UUID.randomUUID(), stgUuid, assetId, verId, 1, SOURCE_SHA, "720p",
                HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8, HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                stgPrefix, StorageKey.of(stgPrefix.value() + "playlist.m3u8"),
                StorageKey.of(stgPrefix.value() + "init.mp4"), "attempt-stg", T0
        ));

        MediaHlsVideoRendition rMissing = saveVerifiedRenditionViaAdapter(assetId, verId, "720p", 150_000_000L);
        rMissing.markMissingUnverified("expired", T0.plusSeconds(30));
        renditionAdapter.save(rMissing);

        MediaHlsVideoRendition rPurged = saveVerifiedRenditionViaAdapter(assetId, verId, "720p", 500_000_000L);
        DeletionReservationLease pLease = ownershipService.reserveUnreferencedRenditionForDeletion(
                assetId, rPurged.getId(), "fence-purged", Duration.ofMinutes(10)
        );
        ownershipService.completeFencedPurge(ownershipService.beginFencedPurge(pLease));

        ownershipService.attachVerifiedRenditionsToPackage(
                assetId, p1Rollback,
                List.of(new RenditionAttachmentSpec(r4k.getId(), 0), new RenditionAttachmentSpec(rRollbackOnly.getId(), 1)),
                HlsPackageRenditionRefRole.ROLLBACK_RETAINED, null
        );
        ownershipService.attachVerifiedRenditionsToPackage(
                assetId, p2Active,
                List.of(new RenditionAttachmentSpec(r4k.getId(), 0), new RenditionAttachmentSpec(r1080.getId(), 1)),
                HlsPackageRenditionRefRole.ACTIVE_PACKAGE, null
        );

        CAPTURED_SQL.clear();
        AssetHlsStorageReport report = accountingService.summarizeForAsset(assetId);
        List<String> executedSql = List.copyOf(CAPTURED_SQL);

        assertThat(executedSql).hasSize(5);
        assertThat(executedSql).noneMatch(sql -> sql.toLowerCase(Locale.ROOT).contains("objects_manifest_json"));

        assertThat(report.metadataBasis()).isEqualTo(HlsRenditionStorageAccountingService.METADATA_BASIS);
        assertThat(report.liveR2BillingVerified()).isFalse();
        assertThat(report.verifiedUniqueRenditionBytes()).isEqualTo(2_750_000_000L);
        assertThat(report.logicalPackageReferencedBytes()).isEqualTo(4_450_000_000L);
        assertThat(report.deduplicatedSavedBytes()).isEqualTo(1_700_000_000L);
        assertThat(report.rollbackOnlyUniqueRenditionBytes()).isEqualTo(350_000_000L);
        assertThat(report.stagingUnknownSizeRenditionCount()).isEqualTo(1L);
        assertThat(report.containsUnknownStagingBytes()).isTrue();
        assertThat(report.missingUnverifiedRenditionBytes()).isEqualTo(150_000_000L);
        assertThat(report.purgedHistoricalRenditionBytes()).isEqualTo(500_000_000L);
        assertThat(report.exclusiveLegacyVideoPackageBytes()).isEqualTo(0L);
        assertThat(report.sharedRefVideoPackageManifestBytes()).isEqualTo(8_192L);
        assertThat(report.legacyCombinedVideoPackageBytes()).isEqualTo(80_000_000L);
        assertThat(report.audioOwnedPackageBytes()).isEqualTo(26_000_000L);
        assertThat(report.totalUniqueRecordedNonPurgedBytes())
                .isEqualTo(2_750_000_000L + 8_192L + 80_000_000L + 26_000_000L);

        printExplain("RENDITION_LOOKUP",
                "EXPLAIN SELECT id, quality_tier FROM media_hls_video_renditions WHERE asset_id = ? AND source_version_id = ? AND status = 'VERIFIED_AVAILABLE'",
                assetId.toString(), verId.toString());
        printExplain("REF_LOCK_BY_RENDITION",
                "EXPLAIN SELECT * FROM media_hls_package_rendition_refs WHERE rendition_id = ? ORDER BY id ASC FOR UPDATE",
                r4k.getId().toString());
        printExplain("ACCOUNTING_RENDITION_GROUP",
                "EXPLAIN SELECT status, COUNT(id), COALESCE(SUM(total_size_bytes),0) FROM media_hls_video_renditions WHERE asset_id = ? GROUP BY status",
                assetId.toString());
        printExplain("ACCOUNTING_REF_LOGICAL",
                "EXPLAIN SELECT ref.ref_role, COUNT(ref.id), COALESCE(SUM(r.total_size_bytes),0) FROM media_hls_package_rendition_refs ref JOIN media_hls_video_renditions r ON r.id = ref.rendition_id WHERE ref.asset_id = ? GROUP BY ref.ref_role",
                assetId.toString());
    }

    private void printExplain(String label, String sql, Object... args) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, args);
        for (Map<String, Object> row : rows) {
            System.out.printf("OPT04A_EXPLAIN[%s]: table=%s type=%s key=%s possible_keys=%s extra=%s%n",
                    label, row.get("table"), row.get("type"), row.get("key"),
                    row.get("possible_keys"), row.get("Extra"));
        }
        assertThat(rows).isNotEmpty();
    }

    private static HlsRenditionObjectInventory sampleInventory(long totalBytes) {
        long p = 512L;
        long i = 1624L;
        long rem = totalBytes - p - i;
        long s1 = rem / 3L;
        long s2 = rem / 3L;
        long s3 = rem - s1 - s2;
        return HlsRenditionObjectInventory.of(List.of(
                new HlsRenditionObjectInventory.Entry("playlist.m3u8", p, PLAYLIST_SHA),
                new HlsRenditionObjectInventory.Entry("init.mp4", i, INIT_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00001.m4s", s1, SEG1_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00002.m4s", s2, SEG2_SHA),
                new HlsRenditionObjectInventory.Entry("seg_00003.m4s", s3, SEG3_SHA)
        ));
    }

    private void seedAssetVersion(UUID assetId, UUID verId, String tag) {
        createdAssetIds.add(assetId);
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, client_tag, created_at, updated_at)
                VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, ?, ?, ?)
                """, assetId.toString(), tag, ts, ts);
        jdbcTemplate.update("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, content_hash, size_bytes, mime_type,
                    storage_provider_id, storage_key, original_filename, created_at
                ) VALUES (?, ?, 1, ?, 1825810177, 'video/mp4', 'local-first', ?, 'ep.mp4', ?)
                """, verId.toString(), assetId.toString(), SOURCE_SHA.value(), "opt04a/" + tag + ".mp4", ts);
    }

    private UUID insertVideoTrackPackage(
            UUID assetId, UUID verId, String status, Instant supersededAt, Instant purgeAfter, long sizeBytes
    ) {
        UUID pkgId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.VIDEO_ONLY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        ).value();
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                    segment_duration_seconds, encoding_profile, effective_x264_preset, duration_seconds,
                    renditions_json, artifacts_manifest_json, total_size_bytes, object_count, status,
                    created_at, verified_at, ready_at, superseded_at, purge_after, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 'VIDEO_ONLY', 'PUBLIC_HLS', 'r2-hls', 'kiemlai-hls-public',
                          ?, ?, ?, NULL, 8, 'efficient-h264-v1', 'slow', 21.64,
                          '[]', '[]', ?, 4, ?, ?, ?, ?, ?, ?, ?, 0)
                """,
                pkgId.toString(), assetId.toString(), verId.toString(), pkgUuid.toString(),
                prefix, prefix + "master.m3u8", INIT_SHA.value(), sizeBytes, status,
                ts, ts, ts,
                supersededAt != null ? Timestamp.from(supersededAt) : null,
                purgeAfter != null ? Timestamp.from(purgeAfter) : null,
                ts
        );
        return pkgId;
    }

    private void insertAudioTrackPackage(UUID assetId, UUID verId, UUID targetVideoPkgId, long sizeBytes) {
        UUID pkgId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.AUDIO_ONLY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V2
        ).value();
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                    segment_duration_seconds, encoding_profile, effective_x264_preset, duration_seconds,
                    sample_rate_hz, channels, renditions_json, artifacts_manifest_json, total_size_bytes,
                    object_count, status, created_at, verified_at, ready_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 'AUDIO_ONLY', 'PUBLIC_HLS', 'r2-hls', 'kiemlai-hls-public',
                          ?, ?, ?, ?, 8, 'efficient-h264-v1', 'slow', 21.64,
                          48000, 2, '[]', '[]', ?, 5, 'READY', ?, ?, ?, ?, 0)
                """,
                pkgId.toString(), assetId.toString(), verId.toString(), pkgUuid.toString(),
                prefix, prefix + "playlist.m3u8", INIT_SHA.value(), targetVideoPkgId.toString(),
                sizeBytes, ts, ts, ts, ts
        );
    }

    private void insertLegacyCombinedPackage(UUID assetId, UUID verId, long sizeBytes) {
        UUID pkgId = UUID.randomUUID();
        UUID pkgUuid = UUID.randomUUID();
        String prefix = HlsPackageKeyValidator.buildCanonicalPrefix(
                HlsPackageMode.COMBINED_LEGACY, assetId, 1, pkgUuid, HlsStorageKeyFormat.V1
        ).value();
        Timestamp ts = Timestamp.from(T0);
        jdbcTemplate.update("""
                INSERT INTO media_video_hls_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid, attempt_number,
                    storage_provider_id, storage_bucket_name, base_prefix, master_manifest_key,
                    segment_duration_seconds, total_size_bytes, object_count, status,
                    created_at, updated_at, persistence_version
                ) VALUES (?, ?, ?, 1, ?, 1, 'r2-hls', 'kiemlai-hls-public', ?, ?, 6, ?, 10, 'SUPERSEDED', ?, ?, 0)
                """,
                pkgId.toString(), assetId.toString(), verId.toString(), pkgUuid.toString(),
                prefix, prefix + "master.m3u8", sizeBytes, ts, ts
        );
    }

    private MediaHlsVideoRendition saveVerifiedRenditionViaAdapter(
            UUID assetId, UUID verId, String tier, long sizeBytes
    ) {
        UUID renditionUuid = UUID.randomUUID();
        StorageKey prefix = HlsPackageKeyValidator.buildRenditionPrefix(assetId, 1, renditionUuid, HlsStorageKeyFormat.V2);
        StorageKey playlist = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "playlist.m3u8");
        StorageKey init = HlsPackageKeyValidator.buildAndValidateRenditionObjectKey(prefix, "init.mp4");
        HlsRenditionObjectInventory inv = sampleInventory(sizeBytes);
        MediaHlsVideoRendition r = MediaHlsVideoRendition.createStaging(
                UUID.randomUUID(), renditionUuid, assetId, verId, 1, SOURCE_SHA,
                tier, HlsEncodingProfile.EFFICIENT_H264_V1, "slow", 8,
                HlsRenditionVisibilityScope.PUBLIC_DELIVERY,
                HlsPackageKeyValidator.REQUIRED_PROVIDER_ID, "kiemlai-hls-public",
                prefix, playlist, init, "attempt-1", T0
        );
        r.markVerifiedAvailable("attempt-1", new MediaHlsVideoRendition.VerifiedRenditionEvidence(
                INIT_SHA, "avc1.640033", 3840, 1608, 25.0, "High", "5.1", 4,
                HlsBitstreamProvenance.SPS_AVCC_VERIFIED, "{\"pixFmt\":\"yuv420p\"}",
                3, 21.64, TIMELINE_DIGEST, inv.canonicalInventoryDigest(), 8_500_000L, 7_000_000L,
                inv.totalSizeBytes(), inv.objectCount(), inv.toCanonicalJson(), T0.plusSeconds(10)
        ), T0.plusSeconds(10));
        return renditionAdapter.save(r);
    }
}
