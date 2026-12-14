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
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real MySQL 8 Flyway migration acceptance suite for Hybrid HLS V100 -> V104 (MS08-HLS-HYBRID-MYSQL-ACCEPTANCE01).
 *
 * <p>Strictly confined to the allowlisted disposable schema {@code kiemlai_screen_schema_test}
 * on local loopback port 3306 via {@link TestDatabaseSupport}. Never touches production or unrelated schemas.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("MS08 Hybrid HLS Flyway Migration Acceptance (V1->V104, V100->V104 Upgrade, Incremental V102->V104)")
class HybridHlsFlywayMigrationMySQLAcceptanceTest {

    private static final String DISPOSABLE_DB = "kiemlai_screen_schema_test";
    private static final String SHA256_SAMPLE = "a".repeat(64);
    private static final Instant T0 = Instant.parse("2026-12-01T10:00:00Z");

    private static DataSource resetAndOpenDisposableSchema() throws Exception {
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
    @DisplayName("B1. Fresh installation V1 -> V104 executes cleanly, validates, and exposes expected metadata")
    void freshInstallThroughV104ValidatesAndExposesExpectedMetadata() throws Exception {
        DataSource ds = resetAndOpenDisposableSchema();
        Flyway flyway = flywayFor(ds, null);
        MigrateResult initial = flyway.migrate();
        flyway.validate();

        MigrationInfo[] all = flyway.info().all();
        assertThat(all).hasSizeGreaterThanOrEqualTo(104);
        assertThat(initial.migrationsExecuted).isEqualTo(all.length);
        for (MigrationInfo info : all) {
            assertThat(info.getState())
                    .as("Migration V%s (%s) must be SUCCESS", info.getVersion(), info.getDescription())
                    .isEqualTo(MigrationState.SUCCESS);
        }

        // Verify V100..V104 specifically present and successful
        List<String> tailVersions = List.of("100", "101", "102", "103", "104");
        for (String ver : tailVersions) {
            assertThat(all).anySatisfy(mi -> {
                assertThat(mi.getVersion().getVersion()).isEqualTo(ver);
                assertThat(mi.getState()).isEqualTo(MigrationState.SUCCESS);
            });
        }

        // Subsequent migrate/validate is strictly idempotent
        MigrateResult second = flyway.migrate();
        assertThat(second.migrationsExecuted).isZero();
        flyway.validate();

        JdbcTemplate jdbc = new JdbcTemplate(ds);
        List<String> newTables = jdbc.queryForList(
                """
                SELECT table_name FROM information_schema.tables
                 WHERE table_schema = ?
                   AND table_name IN (
                       'screen_entry_audio_tracks',
                       'screen_entry_subtitles',
                       'media_hls_track_packages',
                       'media_hls_track_revocation_outbox',
                       'screen_track_visibility_transitions'
                   )
                 ORDER BY table_name
                """,
                String.class,
                DISPOSABLE_DB
        );
        assertThat(newTables).containsExactly(
                "media_hls_track_packages",
                "media_hls_track_revocation_outbox",
                "screen_entry_audio_tracks",
                "screen_entry_subtitles",
                "screen_track_visibility_transitions"
        );

        // Print sanitized SHOW CREATE TABLE and migration tail for acceptance evidence
        for (String table : newTables) {
            Map<String, Object> createRow = jdbc.queryForMap("SHOW CREATE TABLE `" + table + "`");
            String ddl = String.valueOf(createRow.get("Create Table"));
            assertThat(ddl).contains("ENGINE=InnoDB");
            System.out.println("=== SHOW CREATE TABLE " + table + " ===");
            System.out.println(ddl);
        }

        // Verify generated STORED columns & V103/V104 columns exist
        List<Map<String, Object>> genCols = jdbc.queryForList(
                """
                SELECT table_name, column_name, extra
                  FROM information_schema.columns
                 WHERE table_schema = ?
                   AND column_name IN ('default_public_flag', 'active_ready_dest_flag', 'active_inflight_flag', 'claim_generation')
                 ORDER BY table_name, column_name
                """,
                DISPOSABLE_DB
        );
        assertThat(genCols).hasSize(4);
    }

    @Test
    @Order(2)
    @DisplayName("B2. V100 -> V104 upgrade preserves existing Screen, Media, and V100 HLS fixtures intact")
    void upgradeV100ToV104PreservesExistingFixturesIntact() throws Exception {
        DataSource ds = resetAndOpenDisposableSchema();
        Flyway flywayV100 = flywayFor(ds, "100");
        flywayV100.migrate();
        flywayV100.validate();

        JdbcTemplate jdbc = new JdbcTemplate(ds);
        Timestamp ts0 = Timestamp.from(T0);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID videoVersionId = UUID.randomUUID();
        UUID v100PkgId = UUID.randomUUID();
        UUID v100PkgUuid = UUID.randomUUID();
        UUID v100JobId = UUID.randomUUID();

        jdbc.update(
                """
                INSERT INTO media_assets (id, media_type, visibility, status, current_version_number, created_at, updated_at, persistence_version)
                VALUES (?, 'VIDEO', 'PUBLIC', 'ACTIVE', 1, ?, ?, 0)
                """,
                videoAssetId.toString(), ts0, ts0
        );
        jdbc.update(
                """
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, storage_provider_id, storage_key,
                    public_url, content_hash, mime_type, size_bytes, original_filename, created_at
                ) VALUES (?, ?, 1, 'r2-movie', ?, ?, ?, 'video/mp4', 1048576, 'ep1.mp4', ?)
                """,
                videoVersionId.toString(), videoAssetId.toString(),
                "videos/" + videoAssetId + "/v1.mp4",
                "https://cdn.kiemlai.test/videos/" + videoAssetId + "/v1.mp4",
                SHA256_SAMPLE, ts0
        );
        jdbc.update(
                """
                INSERT INTO screen_titles (id, slug, title, structure, presentation, status, published_at, created_at, updated_at)
                VALUES (?, ?, 'Pre-Upgrade Title', 'SERIES', 'ANIMATION_3D', 'PUBLISHED', ?, ?, ?)
                """,
                titleId.toString(), "pre-upgrade-" + titleId.toString().substring(0, 8), ts0, ts0, ts0
        );
        jdbc.update(
                """
                INSERT INTO screen_entries (
                    id, title_id, slug, type, number, title, video_media_asset_id,
                    duration_seconds, intro_mode, outro_mode, status, published_at, created_at, updated_at
                ) VALUES (?, ?, 'ep-1', 'EPISODE', 1, 'Episode 1', ?, 1200, 'INHERIT', 'INHERIT', 'PUBLISHED', ?, ?, ?)
                """,
                entryId.toString(), titleId.toString(), videoAssetId.toString(), ts0, ts0, ts0
        );
        jdbc.update(
                """
                INSERT INTO media_video_hls_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid, attempt_number,
                    storage_provider_id, storage_bucket_name, base_prefix, master_manifest_key,
                    hls_version, segment_format, segment_duration_seconds, master_manifest_sha256,
                    total_size_bytes, object_count, status, created_at, verified_at, ready_at, updated_at, persistence_version
                ) VALUES (
                    ?, ?, ?, 1, ?, 1,
                    'r2-hls', 'kiemlai-pub', ?, ?,
                    7, 'FMP4', 6, ?,
                    4096, 5, 'READY', ?, ?, ?, ?, 0
                )
                """,
                v100PkgId.toString(), videoAssetId.toString(), videoVersionId.toString(), v100PkgUuid.toString(),
                "objects/hls/video/" + videoAssetId + "/v1/" + v100PkgUuid + "/",
                "objects/hls/video/" + videoAssetId + "/v1/" + v100PkgUuid + "/master.m3u8",
                SHA256_SAMPLE, ts0, ts0, ts0, ts0
        );
        jdbc.update(
                """
                INSERT INTO media_video_packaging_jobs (
                    id, asset_id, source_version_id, source_version_number, status, lease_generation,
                    current_package_id, attempt_count, max_attempts, next_attempt_at,
                    created_at, updated_at, completed_at, persistence_version
                ) VALUES (?, ?, ?, 1, 'SUCCEEDED', 1, ?, 1, 3, ?, ?, ?, ?, 0)
                """,
                v100JobId.toString(), videoAssetId.toString(), videoVersionId.toString(),
                v100PkgId.toString(), ts0, ts0, ts0, ts0
        );

        // Upgrade V100 -> V104 (explicitly pinned so future V105+ migrations do not break exact count)
        Flyway flywayV104 = flywayFor(ds, "104");
        MigrateResult upgrade = flywayV104.migrate();
        flywayV104.validate();
        assertThat(upgrade.migrationsExecuted).isEqualTo(4); // V101, V102, V103, V104

        // Verify all pre-upgrade fixtures intact
        assertThat(jdbc.queryForObject("SELECT title FROM screen_titles WHERE id = ?", String.class, titleId.toString()))
                .isEqualTo("Pre-Upgrade Title");
        assertThat(jdbc.queryForObject("SELECT video_media_asset_id FROM screen_entries WHERE id = ?", String.class, entryId.toString()))
                .isEqualTo(videoAssetId.toString());
        assertThat(jdbc.queryForObject("SELECT status FROM media_video_hls_packages WHERE id = ?", String.class, v100PkgId.toString()))
                .isEqualTo("READY");
        assertThat(jdbc.queryForObject("SELECT status FROM media_video_packaging_jobs WHERE id = ?", String.class, v100JobId.toString()))
                .isEqualTo("SUCCEEDED");

        // Subsequent migrate/validate at pinned target V104 is clean no-op
        assertThat(flywayV104.migrate().migrationsExecuted).isZero();
        flywayV104.validate();
    }

    @Test
    @Order(3)
    @DisplayName("B3. Incremental V102 -> V103 -> V104 compatibility preserves existing transitions and defaults claim_generation=1")
    void incrementalV102ToV103ToV104CompatibilityPreservesRowsAndDefaultsClaimGeneration() throws Exception {
        DataSource ds = resetAndOpenDisposableSchema();
        flywayFor(ds, "102").migrate();

        JdbcTemplate jdbc = new JdbcTemplate(ds);
        Timestamp ts0 = Timestamp.from(T0);

        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID track1Id = UUID.randomUUID();
        UUID track2Id = UUID.randomUUID();
        UUID audio1AssetId = UUID.randomUUID();
        UUID audio2AssetId = UUID.randomUUID();
        UUID v102TransId = UUID.randomUUID();
        UUID v103TransId = UUID.randomUUID();

        jdbc.update(
                "INSERT INTO screen_titles (id, slug, title, structure, presentation, status, published_at, created_at, updated_at) VALUES (?, ?, 'Inc Title', 'SERIES', 'ANIMATION_3D', 'PUBLISHED', ?, ?, ?)",
                titleId.toString(), "inc-" + titleId.toString().substring(0, 8), ts0, ts0, ts0
        );
        jdbc.update(
                "INSERT INTO screen_entries (id, title_id, slug, type, number, title, intro_mode, outro_mode, status, published_at, created_at, updated_at) VALUES (?, ?, 'ep-1', 'EPISODE', 1, 'Ep 1', 'INHERIT', 'INHERIT', 'PUBLISHED', ?, ?, ?)",
                entryId.toString(), titleId.toString(), ts0, ts0, ts0
        );
        jdbc.update(
                "INSERT INTO screen_entry_audio_tracks (id, screen_entry_id, audio_media_asset_id, track_kind, language_code, display_label, access_mode, publication_status, is_default, display_order, revocation_epoch, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 'DUBBED', 'vi', 'Dub 1', 'PRIVATE', 'PUBLISHED', 0, 1, 1, ?, ?, 0)",
                track1Id.toString(), entryId.toString(), audio1AssetId.toString(), ts0, ts0
        );
        jdbc.update(
                "INSERT INTO screen_entry_audio_tracks (id, screen_entry_id, audio_media_asset_id, track_kind, language_code, display_label, access_mode, publication_status, is_default, display_order, revocation_epoch, created_at, updated_at, persistence_version) VALUES (?, ?, ?, 'VOICE_OVER', 'vi', 'VO 2', 'PRIVATE', 'PUBLISHED', 0, 2, 1, ?, ?, 0)",
                track2Id.toString(), entryId.toString(), audio2AssetId.toString(), ts0, ts0
        );

        // Insert a V102 transition row before V103 exists
        jdbc.update(
                """
                INSERT INTO screen_track_visibility_transitions (
                    transition_id, idempotency_key, title_id, entry_id, track_id, audio_media_asset_id,
                    source_version_number, requested_access_mode, phase, created_at, updated_at, persistence_version
                ) VALUES (?, 'v102-idemp-1', ?, ?, ?, ?, 1, 'PUBLIC', 'STAGED_COPY', ?, ?, 0)
                """,
                v102TransId.toString(), titleId.toString(), entryId.toString(), track1Id.toString(), audio1AssetId.toString(), ts0, ts0
        );

        // Apply V103
        Flyway flyway103 = flywayFor(ds, "103");
        assertThat(flyway103.migrate().migrationsExecuted).isEqualTo(1);
        flyway103.validate();

        Map<String, Object> v102AfterV103 = jdbc.queryForMap(
                "SELECT phase, owner_instance_id, lease_expires_at, target_destination, recovery_note FROM screen_track_visibility_transitions WHERE transition_id = ?",
                v102TransId.toString()
        );
        assertThat(v102AfterV103.get("phase")).isEqualTo("STAGED_COPY");
        assertThat(v102AfterV103.get("owner_instance_id")).isNull();
        assertThat(v102AfterV103.get("lease_expires_at")).isNull();
        assertThat(v102AfterV103.get("target_destination")).isNull();
        assertThat(v102AfterV103.get("recovery_note")).isNull();

        // Insert a V103 transition row with lease & destination metadata
        jdbc.update(
                """
                INSERT INTO screen_track_visibility_transitions (
                    transition_id, idempotency_key, title_id, entry_id, track_id, audio_media_asset_id,
                    source_version_number, requested_access_mode, phase, owner_instance_id, lease_expires_at,
                    target_destination, created_at, updated_at, persistence_version
                ) VALUES (?, 'v103-idemp-1', ?, ?, ?, ?, 1, 'PUBLIC', 'STAGED_COPY', 'worker-v103', ?, 'PUBLIC_HLS', ?, ?, 0)
                """,
                v103TransId.toString(), titleId.toString(), entryId.toString(), track2Id.toString(), audio2AssetId.toString(),
                Timestamp.from(T0.plusSeconds(120)), ts0, ts0
        );

        // Apply V104 (explicitly pinned so future V105+ migrations do not break exact count)
        Flyway flyway104 = flywayFor(ds, "104");
        assertThat(flyway104.migrate().migrationsExecuted).isEqualTo(1);
        flyway104.validate();

        Map<String, Object> r1 = jdbc.queryForMap(
                "SELECT phase, claim_generation FROM screen_track_visibility_transitions WHERE transition_id = ?",
                v102TransId.toString()
        );
        Map<String, Object> r2 = jdbc.queryForMap(
                "SELECT phase, owner_instance_id, claim_generation FROM screen_track_visibility_transitions WHERE transition_id = ?",
                v103TransId.toString()
        );
        assertThat(r1.get("phase")).isEqualTo("STAGED_COPY");
        assertThat(((Number) r1.get("claim_generation")).longValue()).isEqualTo(1L);
        assertThat(r2.get("phase")).isEqualTo("STAGED_COPY");
        assertThat(r2.get("owner_instance_id")).isEqualTo("worker-v103");
        assertThat(((Number) r2.get("claim_generation")).longValue()).isEqualTo(1L);
    }
}
