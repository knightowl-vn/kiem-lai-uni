package com.universe.screen.infrastructure.persistence;

import com.universe.test.TestDatabaseSupport;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Prepared real MySQL 8 Flyway migration &amp; query-plan acceptance suite for additive V105
 * ({@code V105__add_packaging_mode_to_media_video_packaging_jobs.sql})
 * (MS08-HLS-HYBRID-RUNTIME-INTEGRATION01-CORRECTIVE01 / RI-02 &amp; RI-04).
 *
 * <p>Strictly confined to the allowlisted disposable schema {@code kiemlai_screen_schema_test}
 * on local loopback port 3306 via {@link TestDatabaseSupport}. Execute ONLY under explicit
 * owner-authorized isolated MySQL verification.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("MS08 Hybrid HLS V104->V105 Flyway Migration, Constraints & Claim Query Plan Acceptance")
class HybridHlsV105MigrationMySQLAcceptanceTest {

    private static final String DISPOSABLE_DB = "kiemlai_screen_schema_test";
    private static final String SHA256_SAMPLE = "a".repeat(64);
    private static final Instant T0 = Instant.parse("2026-12-06T12:00:00Z");

    private static DataSource resetAndOpenDisposableSchema() throws Exception {
        // Pre-connection fail-closed target isolation guard BEFORE any destructive reset
        String resolvedHost = TestDatabaseSupport.resolveHost();
        TestDatabaseSupport.validateDestructiveResetTarget(resolvedHost, DISPOSABLE_DB);
        String explicitPass = System.getProperty("test.mysql.pass");
        if (explicitPass == null || explicitPass.isBlank()) {
            explicitPass = System.getenv("TEST_MYSQL_PASS");
        }
        if (explicitPass == null || explicitPass.isBlank()) {
            throw new IllegalStateException(
                    "SAFETY BLOCK: Explicit 'TEST_MYSQL_PASS' (or -Dtest.mysql.pass) is required before resetting "
                            + DISPOSABLE_DB + "; refusing implicit credential fallback."
            );
        }
        TestDatabaseSupport.resetTestDatabase(DISPOSABLE_DB);
        DataSource ds = TestDatabaseSupport.createTestDataSource(DISPOSABLE_DB);
        try (Connection conn = ds.getConnection()) {
            assertThat(conn.getMetaData().getURL()).contains("3306").contains(DISPOSABLE_DB);
            assertThat(conn.getCatalog()).isEqualTo(DISPOSABLE_DB);
        }
        return ds;
    }

    private static Flyway flywayFor(DataSource ds, String targetVersion) {
        var cfg = Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration");
        if (targetVersion != null) {
            cfg.target(targetVersion);
        }
        return cfg.load();
    }

    @Test
    @Order(1)
    @DisplayName("V104 -> V105 upgrade preserves pre-existing jobs as LEGACY, enforces CHECK/UNIQUE constraints, and exposes idx_hls_job_mode_claimable")
    void v104ToV105UpgradePreservesLegacyRowsAndEnforcesConstraintsAndIndex() throws Exception {
        DataSource ds = resetAndOpenDisposableSchema();
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        // 1. Migrate to V104 first (pre-V105 state)
        Flyway v104 = flywayFor(ds, "104");
        MigrateResult preResult = v104.migrate();
        assertThat(preResult.migrationsExecuted).isGreaterThanOrEqualTo(104);
        v104.validate();

        // Seed V104 video asset, immutable source version, and pre-existing PENDING & SUCCEEDED jobs
        UUID videoAsset1 = UUID.randomUUID();
        UUID videoVer1 = UUID.randomUUID();
        UUID pendingJobV104 = UUID.randomUUID();
        UUID videoAsset2 = UUID.randomUUID();
        UUID videoVer2 = UUID.randomUUID();
        UUID succeededJobV104 = UUID.randomUUID();
        Timestamp ts = Timestamp.from(T0);

        seedVideoAssetAndVersion(jdbc, videoAsset1, videoVer1, "v104/video1.mp4", ts);
        seedVideoAssetAndVersion(jdbc, videoAsset2, videoVer2, "v104/video2.mp4", ts);

        jdbc.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number,
                    status, lease_generation, current_package_id, attempt_count, max_attempts,
                    lease_owner, lease_expires_at, heartbeat_at, next_attempt_at, last_error,
                    created_at, updated_at, completed_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'PENDING', 0, NULL, 0, 3, NULL, NULL, NULL, ?, NULL, ?, ?, NULL, 0)
                """, pendingJobV104.toString(), videoAsset1.toString(), videoVer1.toString(), ts, ts, ts);

        jdbc.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number,
                    status, lease_generation, current_package_id, attempt_count, max_attempts,
                    lease_owner, lease_expires_at, heartbeat_at, next_attempt_at, last_error,
                    created_at, updated_at, completed_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'SUCCEEDED', 1, NULL, 1, 3, NULL, NULL, ?, ?, NULL, ?, ?, ?, 1)
                """, succeededJobV104.toString(), videoAsset2.toString(), videoVer2.toString(), ts, ts, ts, ts, ts);

        // 2. Apply V105 migration & verify idempotency (pinned strictly to target V105 so newer migrations like V106 do not alter this count)
        Flyway toV105 = flywayFor(ds, "105");
        MigrateResult upgradeResult = toV105.migrate();
        assertThat(upgradeResult.migrationsExecuted).isEqualTo(1);
        toV105.validate();

        MigrationInfo[] all = toV105.info().all();
        assertThat(all).anySatisfy(mi -> {
            assertThat(mi.getVersion().getVersion()).isEqualTo("105");
            assertThat(mi.getState()).isEqualTo(MigrationState.SUCCESS);
        });
        assertThat(toV105.migrate().migrationsExecuted).isZero();

        // 3. Verify pre-V105 rows defaulted strictly to 'LEGACY'
        assertThat(jdbc.queryForObject(
                "SELECT packaging_mode FROM media_video_packaging_jobs WHERE id = ?",
                String.class, pendingJobV104.toString()
        )).isEqualTo("LEGACY");
        assertThat(jdbc.queryForObject(
                "SELECT packaging_mode FROM media_video_packaging_jobs WHERE id = ?",
                String.class, succeededJobV104.toString()
        )).isEqualTo("LEGACY");

        // 4. Verify CHECK constraint rejects invalid packaging_mode values (MySQL 8 error 3819 / SQLState HY000)
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number, packaging_mode,
                    status, lease_generation, current_package_id, attempt_count, max_attempts,
                    lease_owner, lease_expires_at, heartbeat_at, next_attempt_at, last_error,
                    created_at, updated_at, completed_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'UNKNOWN_MODE', 'PENDING', 0, NULL, 0, 3, NULL, NULL, NULL, ?, NULL, ?, ?, NULL, 0)
                """, UUID.randomUUID().toString(), videoAsset2.toString(), videoVer2.toString(), ts, ts, ts))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_job_packaging_mode");

        // 5. Verify uq_hls_job_one_active still prevents concurrent active HYBRID job while LEGACY job is PENDING
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number, packaging_mode,
                    status, lease_generation, current_package_id, attempt_count, max_attempts,
                    lease_owner, lease_expires_at, heartbeat_at, next_attempt_at, last_error,
                    created_at, updated_at, completed_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'HYBRID', 'PENDING', 0, NULL, 0, 3, NULL, NULL, NULL, ?, NULL, ?, ?, NULL, 0)
                """, UUID.randomUUID().toString(), videoAsset1.toString(), videoVer1.toString(), ts, ts, ts))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("uq_hls_job_one_active");

        // 6. Verify valid HYBRID row inserts cleanly when prior LEGACY job is terminal SUCCEEDED
        UUID hybridJobId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number, packaging_mode,
                    status, lease_generation, current_package_id, attempt_count, max_attempts,
                    lease_owner, lease_expires_at, heartbeat_at, next_attempt_at, last_error,
                    created_at, updated_at, completed_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'HYBRID', 'PENDING', 0, NULL, 0, 3, NULL, NULL, NULL, ?, NULL, ?, ?, NULL, 0)
                """, hybridJobId.toString(), videoAsset2.toString(), videoVer2.toString(), ts, ts, ts);
        assertThat(jdbc.queryForObject(
                "SELECT packaging_mode FROM media_video_packaging_jobs WHERE id = ?",
                String.class, hybridJobId.toString()
        )).isEqualTo("HYBRID");

        // 7. Verify SHOW CREATE TABLE contains V105 column, constraint, and mode-aware claim index
        Map<String, Object> createRow = jdbc.queryForMap("SHOW CREATE TABLE `media_video_packaging_jobs`");
        String ddl = String.valueOf(createRow.get("Create Table"));
        assertThat(ddl)
                .contains("packaging_mode")
                .contains("chk_hls_job_packaging_mode")
                .contains("idx_hls_job_mode_claimable")
                .contains("uq_hls_job_one_active");

        // 8. Verify MySQL EXPLAIN recognizes idx_hls_job_mode_claimable for the mode-scoped claim query
        List<Map<String, Object>> explainRows = jdbc.queryForList("""
                EXPLAIN
                SELECT j.id, j.asset_id
                FROM media_video_packaging_jobs j
                WHERE j.packaging_mode = 'HYBRID'
                  AND ((j.status = 'PENDING' AND j.next_attempt_at <= ?)
                       OR (j.status = 'LEASED' AND (j.lease_expires_at IS NULL OR j.lease_expires_at <= ?)))
                ORDER BY j.next_attempt_at ASC, j.created_at ASC, j.id ASC
                LIMIT 10
                """, ts, ts);
        assertThat(explainRows).isNotEmpty();
        String possibleKeys = String.valueOf(explainRows.get(0).get("possible_keys"));
        assertThat(possibleKeys).contains("idx_hls_job_mode_claimable");
        System.out.println("[V105 EXPLAIN media_video_packaging_jobs mode-claim] " + explainRows.get(0));
    }

    private static void seedVideoAssetAndVersion(
            JdbcTemplate jdbc,
            UUID assetId,
            UUID versionId,
            String storageKey,
            Timestamp ts
    ) {
        jdbc.update("""
                INSERT INTO media_assets (
                    id, media_type, visibility, status, current_version_number,
                    created_at, updated_at, persistence_version
                ) VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, ?, ?, 0)
                """, assetId.toString(), ts, ts);
        jdbc.update("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, storage_provider_id, storage_key,
                    public_url, content_hash, content_hash_status, mime_type, size_bytes,
                    original_filename, created_at
                ) VALUES (?, ?, 1, 'r2-movie', ?, NULL, ?, 'SERVER_COMPUTED', 'video/mp4', 4096, 'video.mp4', ?)
                """, versionId.toString(), assetId.toString(), storageKey, SHA256_SAMPLE, ts);
    }
}
