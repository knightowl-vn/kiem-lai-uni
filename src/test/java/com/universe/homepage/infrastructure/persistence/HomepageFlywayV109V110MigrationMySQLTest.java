package com.universe.homepage.infrastructure.persistence;

import com.universe.test.TestDatabaseSupport;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Isolated MySQL 8 Flyway migration & database constraint verification for V109 and V110 (INT-F07).
 *
 * <p>Mandates BOTH:
 * <ol>
 *   <li>Fresh-schema migration from an empty disposable schema through V110 ({@code -Dhomepage.migration.fresh.schema}).</li>
 *   <li>Incremental migration from V108 through V109 (with pre-existing V109 data) to V110 ({@code -Dhomepage.migration.incremental.schema}).</li>
 *   <li>Read-only verification that the primary CI test schema ({@code TEST_MYSQL_DB}) applies cleanly through V110 without ever dropping it.</li>
 * </ol>
 *
 * <p>Missing mandatory properties produce explicit failures rather than silently skipping checks.
 * Disposable schemas must match {@code ^kiemlai_homepage_[a-z0-9_]+_test$}, must reside on loopback port 3306,
 * must be absent prior to creation, and are dropped ONLY if created by the current test execution.
 */
class HomepageFlywayV109V110MigrationMySQLTest {

    static final String FRESH_SCHEMA_PROP = "homepage.migration.fresh.schema";
    static final String INCREMENTAL_SCHEMA_PROP = "homepage.migration.incremental.schema";

    private static final Pattern DISPOSABLE_HOMEPAGE_SCHEMA_PATTERN =
            Pattern.compile("^kiemlai_homepage_[a-z0-9_]+_test$");
    private static final Pattern STRICT_LOOPBACK_3306_PATTERN =
            Pattern.compile("^(localhost|127\\.0\\.0\\.1)(?::3306)?$", Pattern.CASE_INSENSITIVE);

    @Test
    @DisplayName("I5-MIG-1: Fresh empty schema migrates cleanly V1 -> V111 with all tables, indexes, CHECK and FK constraints")
    void freshSchemaMigrationFromEmptyThroughV110() {
        String host = TestDatabaseSupport.resolveHost();
        String baseDb = TestDatabaseSupport.resolveDatabaseName();
        String user = TestDatabaseSupport.resolveUser();
        String pass = TestDatabaseSupport.resolvePassword();
        TestDatabaseSupport.validateSafety(host, baseDb);

        String freshSchema = validateDisposableHomepageSchema(
                host,
                System.getProperty(FRESH_SCHEMA_PROP),
                baseDb,
                System.getProperty(INCREMENTAL_SCHEMA_PROP),
                FRESH_SCHEMA_PROP
        );

        JdbcTemplate adminJdbc = createAdminJdbc(host, user, pass);
        assertSchemaAbsent(adminJdbc, freshSchema);

        boolean created = false;
        try {
            adminJdbc.execute("CREATE DATABASE `" + freshSchema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            created = true;

            DataSource freshDs = TestDatabaseSupport.createTestDataSource(freshSchema);
            JdbcTemplate freshJdbc = new JdbcTemplate(freshDs);

            Flyway flyway = Flyway.configure()
                    .dataSource(freshDs)
                    .locations("classpath:db/migration")
                    .load();
            MigrateResult result = flyway.migrate();
            assertThat(result.migrationsExecuted).isGreaterThanOrEqualTo(111);
            flyway.validate();
            assertThat(flyway.migrate().migrationsExecuted).isZero();

            assertAppliedVersion(flyway, "109");
            assertAppliedVersion(flyway, "110");
            assertAppliedVersion(flyway, "111");
            assertTablesIndexesConstraintsAndJsonRoundTrip(freshJdbc);
        } finally {
            if (created) {
                adminJdbc.execute("DROP DATABASE IF EXISTS `" + freshSchema + "`");
            }
        }
    }

    @Test
    @DisplayName("I5-MIG-2: Incremental schema migrates V1 -> V108 -> V109 (preserving rows & core asset refs) -> V110 -> V111 with custom scene refs")
    void incrementalMigrationFromV108ThroughV109AndV110() {
        String host = TestDatabaseSupport.resolveHost();
        String baseDb = TestDatabaseSupport.resolveDatabaseName();
        String user = TestDatabaseSupport.resolveUser();
        String pass = TestDatabaseSupport.resolvePassword();
        TestDatabaseSupport.validateSafety(host, baseDb);

        String incrementalSchema = validateDisposableHomepageSchema(
                host,
                System.getProperty(INCREMENTAL_SCHEMA_PROP),
                baseDb,
                System.getProperty(FRESH_SCHEMA_PROP),
                INCREMENTAL_SCHEMA_PROP
        );

        JdbcTemplate adminJdbc = createAdminJdbc(host, user, pass);
        assertSchemaAbsent(adminJdbc, incrementalSchema);

        boolean created = false;
        try {
            adminJdbc.execute("CREATE DATABASE `" + incrementalSchema + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
            created = true;

            DataSource targetDs = TestDatabaseSupport.createTestDataSource(incrementalSchema);
            JdbcTemplate targetJdbc = new JdbcTemplate(targetDs);

            // Step 1: Migrate cleanly up to V108 (pre-Homepage state)
            Flyway v108 = Flyway.configure()
                    .dataSource(targetDs)
                    .locations("classpath:db/migration")
                    .target("108")
                    .load();
            MigrateResult v108Result = v108.migrate();
            assertThat(v108Result.migrationsExecuted).isGreaterThanOrEqualTo(108);
            v108.validate();
            assertAppliedVersion(v108, "108");

            Integer preHomepageTables = targetJdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name LIKE 'homepage_%'",
                    Integer.class
            );
            assertThat(preHomepageTables).isZero();

            // Step 2: Apply V109 incrementally and seed pre-existing V109 rows
            Flyway v109 = Flyway.configure()
                    .dataSource(targetDs)
                    .locations("classpath:db/migration")
                    .target("109")
                    .load();
            MigrateResult v109Result = v109.migrate();
            assertThat(v109Result.migrationsExecuted).isEqualTo(1);
            v109.validate();
            assertAppliedVersion(v109, "109");

            List<String> v109Tables = targetJdbc.queryForList(
                    "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name LIKE 'homepage_%'",
                    String.class
            );
            assertThat(v109Tables).containsExactlyInAnyOrder(
                    "homepage_revisions",
                    "homepage_config_state",
                    "homepage_revision_asset_refs",
                    "homepage_media_rights"
            );

            Timestamp ts = Timestamp.from(Instant.parse("2026-12-16T08:30:00Z"));
            String preV110RevId = UUID.randomUUID().toString();
            String preV110AssetId = UUID.randomUUID().toString();
            String preV110VersionId = UUID.randomUUID().toString();
            targetJdbc.update(
                    "INSERT INTO homepage_revisions (id, revision_number, status, schema_version, payload_json, created_at, version) "
                            + "VALUES (?, 1, 'PUBLISHED', 2, '{\"schemaVersion\":2,\"scenes\":{}}', ?, 0)",
                    preV110RevId, ts
            );
            targetJdbc.update(
                    "INSERT INTO homepage_config_state (config_key, published_revision_id, version, updated_at) VALUES ('DEFAULT', ?, 0, ?)",
                    preV110RevId, ts
            );
            targetJdbc.update(
                    "INSERT INTO homepage_revision_asset_refs (revision_id, scene_key, slot_key, media_asset_id, media_version_id, created_at) "
                            + "VALUES (?, 'HERO', 'DESKTOP_IMAGE', ?, ?, ?)",
                    preV110RevId, preV110AssetId, preV110VersionId, ts
            );
            targetJdbc.update(
                    "INSERT INTO homepage_media_rights (media_asset_id, rights_status, rights_note, updated_at) VALUES (?, 'REVOKED', 'Pre-V110 revoke', ?)",
                    preV110AssetId, ts
            );

            // Step 3: Apply V110 and V111 incrementally and verify pre-existing V109 rows & core asset refs remain intact
            Flyway latest = Flyway.configure()
                    .dataSource(targetDs)
                    .locations("classpath:db/migration")
                    .load();
            MigrateResult v110Result = latest.migrate();
            assertThat(v110Result.migrationsExecuted).isGreaterThanOrEqualTo(2);
            latest.validate();
            assertThat(latest.migrate().migrationsExecuted).isZero();
            assertAppliedVersion(latest, "109");
            assertAppliedVersion(latest, "110");
            assertAppliedVersion(latest, "111");

            assertThat(targetJdbc.queryForObject(
                    "SELECT published_revision_id FROM homepage_config_state WHERE config_key = 'DEFAULT'",
                    String.class
            )).isEqualTo(preV110RevId);
            assertThat(targetJdbc.queryForObject(
                    "SELECT rights_status FROM homepage_media_rights WHERE media_asset_id = ?",
                    String.class, preV110AssetId
            )).isEqualTo("REVOKED");
            assertThat(targetJdbc.queryForObject(
                    "SELECT media_version_id FROM homepage_revision_asset_refs WHERE revision_id = ? AND scene_key = 'HERO' AND slot_key = 'DESKTOP_IMAGE'",
                    String.class, preV110RevId
            )).isEqualTo(preV110VersionId);

            // Verify V111 widened scene_key to VARCHAR(48) and allows custom scene refs alongside preserved core refs
            Integer sceneKeyMaxLen = targetJdbc.queryForObject(
                    "SELECT CHARACTER_MAXIMUM_LENGTH FROM information_schema.columns "
                            + "WHERE table_schema = DATABASE() AND table_name = 'homepage_revision_asset_refs' AND column_name = 'scene_key'",
                    Integer.class
            );
            assertThat(sceneKeyMaxLen).isEqualTo(48);

            String customAssetId = UUID.randomUUID().toString();
            String customVersionId = UUID.randomUUID().toString();
            targetJdbc.update(
                    "INSERT INTO homepage_revision_asset_refs (revision_id, scene_key, slot_key, media_asset_id, media_version_id, created_at) "
                            + "VALUES (?, 'CUSTOM_B2C3D4E5F601', 'DESKTOP_IMAGE', ?, ?, ?)",
                    preV110RevId, customAssetId, customVersionId, ts
            );
            assertThat(targetJdbc.queryForObject(
                    "SELECT COUNT(*) FROM homepage_revision_asset_refs WHERE revision_id = ?",
                    Integer.class, preV110RevId
            )).isEqualTo(2);

            // Clean up seeded rows before running constraint assertions
            targetJdbc.update("DELETE FROM homepage_revision_asset_refs WHERE revision_id = ?", preV110RevId);
            targetJdbc.update("UPDATE homepage_config_state SET published_revision_id = NULL, draft_revision_id = NULL");
            targetJdbc.update("DELETE FROM homepage_config_state");
            targetJdbc.update("DELETE FROM homepage_revisions WHERE id = ?", preV110RevId);
            targetJdbc.update("DELETE FROM homepage_media_rights WHERE media_asset_id = ?", preV110AssetId);

            assertTablesIndexesConstraintsAndJsonRoundTrip(targetJdbc);
        } finally {
            if (created) {
                adminJdbc.execute("DROP DATABASE IF EXISTS `" + incrementalSchema + "`");
            }
        }
    }

    @Test
    @DisplayName("I5-MIG-3: Primary isolated test schema applies cleanly through V111 without destructive reset")
    void verifyPrimaryTestSchemaAppliedThroughV110() {
        String host = TestDatabaseSupport.resolveHost();
        String baseDb = TestDatabaseSupport.resolveDatabaseName();
        TestDatabaseSupport.validateSafety(host, baseDb);

        DataSource baseDs = TestDatabaseSupport.createTestDataSource(baseDb);
        Flyway flyway = Flyway.configure()
                .dataSource(baseDs)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .load();
        flyway.migrate();

        assertAppliedVersion(flyway, "109");
        assertAppliedVersion(flyway, "110");
        assertAppliedVersion(flyway, "111");

        JdbcTemplate baseJdbc = new JdbcTemplate(baseDs);
        List<String> tables = baseJdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name LIKE 'homepage_%'",
                String.class
        );
        assertThat(tables).containsExactlyInAnyOrder(
                "homepage_revisions",
                "homepage_config_state",
                "homepage_revision_asset_refs",
                "homepage_media_rights",
                "homepage_media_version_rights"
        );
    }

    /**
     * Strict fail-closed validator for disposable Homepage migration verification schemas (INT-F07).
     * Package-private so DB-free unit tests can assert safety guards locally without MySQL.
     */
    static String validateDisposableHomepageSchema(
            String host,
            String rawSchema,
            String primaryDb,
            String siblingSchema,
            String propertyName
    ) {
        if (host == null || host.isBlank() || !STRICT_LOOPBACK_3306_PATTERN.matcher(host.trim()).matches()) {
            throw new IllegalStateException(
                    "CRITICAL MIGRATION TEST SAFETY VIOLATION: Disposable Homepage migration schemas may only be "
                            + "created on loopback port 3306 (localhost[:3306] or 127.0.0.1[:3306]), got host='" + host + "'."
            );
        }
        if (rawSchema == null || rawSchema.isBlank()) {
            throw new IllegalStateException(
                    "MANDATORY MIGRATION VERIFICATION CONFIG MISSING: System property '-D" + propertyName
                            + "=<kiemlai_homepage_*_test>' is required; refusing to silently skip mandatory migration check."
            );
        }
        String trimmed = rawSchema.trim();
        TestDatabaseSupport.validateSafety(host, trimmed);
        if (!DISPOSABLE_HOMEPAGE_SCHEMA_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalStateException(
                    "CRITICAL MIGRATION TEST SAFETY VIOLATION: Schema '" + trimmed
                            + "' for '-D" + propertyName + "' must match ^kiemlai_homepage_[a-z0-9_]+_test$."
            );
        }
        if (primaryDb != null && trimmed.equalsIgnoreCase(primaryDb.trim())) {
            throw new IllegalStateException(
                    "CRITICAL MIGRATION TEST SAFETY VIOLATION: Disposable schema '" + trimmed
                            + "' must NEVER equal primary test schema '" + primaryDb + "'."
            );
        }
        if ("kiemlai_test".equalsIgnoreCase(trimmed)) {
            throw new IllegalStateException(
                    "CRITICAL MIGRATION TEST SAFETY VIOLATION: Disposable schema must NEVER be 'kiemlai_test'."
            );
        }
        if (siblingSchema != null && !siblingSchema.isBlank() && trimmed.equalsIgnoreCase(siblingSchema.trim())) {
            throw new IllegalStateException(
                    "MANDATORY MIGRATION VERIFICATION CONFIG ERROR: Fresh and incremental migration schemas must be distinct ('"
                            + trimmed + "')."
            );
        }
        return trimmed;
    }

    private static JdbcTemplate createAdminJdbc(String host, String user, String pass) {
        DriverManagerDataSource adminDs = new DriverManagerDataSource();
        adminDs.setDriverClassName("com.mysql.cj.jdbc.Driver");
        adminDs.setUrl("jdbc:mysql://" + host + "/information_schema?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC");
        adminDs.setUsername(user);
        adminDs.setPassword(pass);
        return new JdbcTemplate(adminDs);
    }

    private static void assertSchemaAbsent(JdbcTemplate adminJdbc, String schema) {
        Integer existing = adminJdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name = ?",
                Integer.class,
                schema
        );
        assertThat(existing)
                .as("Disposable verification schema '%s' must be absent before creation (refusing to overwrite or drop pre-existing schema)", schema)
                .isZero();
    }

    private static void assertAppliedVersion(Flyway flyway, String version) {
        MigrationInfo found = null;
        for (MigrationInfo info : flyway.info().applied()) {
            if (info.getVersion() != null && version.equals(info.getVersion().getVersion())) {
                found = info;
                break;
            }
        }
        assertThat(found)
                .as("Expected Flyway migration V%s to be applied", version)
                .isNotNull();
        assertThat(found.getState()).isEqualTo(MigrationState.SUCCESS);
    }

    private static void assertTablesIndexesConstraintsAndJsonRoundTrip(JdbcTemplate jdbc) {
        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = DATABASE() AND table_name LIKE 'homepage_%'",
                String.class
        );
        assertThat(tables).containsExactlyInAnyOrder(
                "homepage_revisions",
                "homepage_config_state",
                "homepage_revision_asset_refs",
                "homepage_media_rights",
                "homepage_media_version_rights"
        );

        List<String> indexes = jdbc.queryForList(
                "SELECT DISTINCT index_name FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name LIKE 'homepage_%'",
                String.class
        );
        assertThat(indexes).contains(
                "idx_homepage_revisions_status_num",
                "idx_homepage_revisions_num",
                "idx_homepage_rev_asset_refs_asset",
                "idx_homepage_rev_asset_refs_asset_version",
                "idx_homepage_media_rights_status",
                "idx_homepage_media_ver_rights_status"
        );

        // Verify CHECK constraints actively enforce invariants in MySQL 8
        Timestamp now = Timestamp.from(Instant.parse("2026-12-16T03:30:00Z"));
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO homepage_media_version_rights (media_asset_id, media_version_id, rights_status, updated_at) VALUES (?, ?, 'INVALID_STATUS', ?)",
                UUID.randomUUID().toString(), UUID.randomUUID().toString(), now
        )).isInstanceOf(DataAccessException.class).hasMessageContaining("chk_homepage_media_ver_rights_status");

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO homepage_revisions (id, revision_number, status, schema_version, payload_json, created_at, version) VALUES (?, -1, 'DRAFT', 2, '{}', ?, 0)",
                UUID.randomUUID().toString(), now
        )).isInstanceOf(DataAccessException.class).hasMessageContaining("Check constraint");

        // Verify JSON payload round-trip + FK ON DELETE RESTRICT protecting referenced revision
        String revId = UUID.randomUUID().toString();
        String jsonPayload = "{\"schemaVersion\":2,\"scenes\":{\"HERO\":{\"heading\":\"Kiếm Lai — Kiểm thử\"}}}";
        jdbc.update(
                "INSERT INTO homepage_revisions (id, revision_number, status, schema_version, payload_json, created_at, version) VALUES (?, 0, 'DRAFT', 2, ?, ?, 0)",
                revId, jsonPayload, now
        );
        String storedJson = jdbc.queryForObject(
                "SELECT payload_json FROM homepage_revisions WHERE id = ?",
                String.class,
                revId
        );
        assertThat(storedJson).contains("Kiếm Lai — Kiểm thử");

        // Verify V111 custom scene_key CHECK accepts CUSTOM_<12-HEX> and rejects malformed scene keys
        jdbc.update(
                "INSERT INTO homepage_revision_asset_refs (revision_id, scene_key, slot_key, media_asset_id, media_version_id, created_at) "
                        + "VALUES (?, 'CUSTOM_A1B2C3D4E5F6', 'DESKTOP_IMAGE', ?, ?, ?)",
                revId, UUID.randomUUID().toString(), UUID.randomUUID().toString(), now
        );
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO homepage_revision_asset_refs (revision_id, scene_key, slot_key, media_asset_id, media_version_id, created_at) "
                        + "VALUES (?, 'INVALID_SCENE', 'DESKTOP_IMAGE', ?, ?, ?)",
                revId, UUID.randomUUID().toString(), UUID.randomUUID().toString(), now
        )).isInstanceOf(DataAccessException.class).hasMessageContaining("Check constraint");
        jdbc.update("DELETE FROM homepage_revision_asset_refs WHERE revision_id = ?", revId);

        jdbc.update(
                "INSERT INTO homepage_config_state (config_key, draft_revision_id, version, updated_at) VALUES ('DEFAULT', ?, 0, ?) "
                        + "ON DUPLICATE KEY UPDATE draft_revision_id = VALUES(draft_revision_id)",
                revId, now
        );
        try {
            assertThatThrownBy(() -> jdbc.update("DELETE FROM homepage_revisions WHERE id = ?", revId))
                    .isInstanceOf(DataIntegrityViolationException.class);
        } finally {
            jdbc.update("UPDATE homepage_config_state SET published_revision_id = NULL, draft_revision_id = NULL");
            jdbc.update("DELETE FROM homepage_config_state");
            jdbc.update("DELETE FROM homepage_revisions WHERE id = ?", revId);
        }
    }
}
