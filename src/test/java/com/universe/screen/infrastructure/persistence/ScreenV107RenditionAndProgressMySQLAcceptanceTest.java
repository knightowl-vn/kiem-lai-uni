package com.universe.screen.infrastructure.persistence;

import com.universe.media.domain.HlsPackagingProgressPhase;
import com.universe.media.domain.HlsPackagingProgressSnapshot;
import com.universe.media.domain.HlsPackagingProgressSnapshot.TierProgress;
import com.universe.media.domain.HlsRequestedRenditions;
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
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Isolated real MySQL 8 Flyway V106 -&gt; V107 upgrade, exact 7-value binary CHECK constraint,
 * progress bounds, and fenced heartbeat/progress update acceptance test (MS08 CP06-A).
 *
 * <p><b>DESTRUCTIVE RESET GUARD:</b> Executes strictly on the allowlisted disposable loopback
 * schema {@code kiemlai_screen_schema_test} when explicitly opted in via:
 * {@code -Dscreen.mysql.allowDestructiveSchemaReset=true -Dscreen.mysql.destructiveResetDb=kiemlai_screen_schema_test}
 * and explicit {@code TEST_MYSQL_PASS}.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@DisplayName("MS08 CP06-A — V106->V107 Real MySQL 8 Migration, 7-Value Binary CHECK & Fenced Progress Acceptance")
class ScreenV107RenditionAndProgressMySQLAcceptanceTest {

    private static final String DISPOSABLE_DB = "kiemlai_screen_schema_test";
    private static final String ALLOW_DESTRUCTIVE_PROP = "screen.mysql.allowDestructiveSchemaReset";
    private static final String DESTRUCTIVE_DB_PROP = "screen.mysql.destructiveResetDb";
    private static final String SHA_A = "a".repeat(64);
    private static final Instant T0 = Instant.parse("2026-12-09T12:00:00Z");

    private static DataSource resetAndOpenDisposableSchema() throws Exception {
        if (!"true".equalsIgnoreCase(System.getProperty(ALLOW_DESTRUCTIVE_PROP))) {
            throw new IllegalStateException(
                    "SAFETY BLOCK: Destructive V106->V107 schema reset on '" + DISPOSABLE_DB
                            + "' requires explicit opt-in -D" + ALLOW_DESTRUCTIVE_PROP + "=true "
                            + "and -D" + DESTRUCTIVE_DB_PROP + "=" + DISPOSABLE_DB + "."
            );
        }
        String requestedResetDb = System.getProperty(DESTRUCTIVE_DB_PROP);
        if (!DISPOSABLE_DB.equals(requestedResetDb)) {
            throw new IllegalStateException(
                    "SAFETY BLOCK: -D" + DESTRUCTIVE_DB_PROP + " must equal '" + DISPOSABLE_DB
                            + "' (got '" + requestedResetDb + "'); refusing destructive reset."
            );
        }
        String resolvedHost = TestDatabaseSupport.resolveHost();
        TestDatabaseSupport.validateDestructiveResetTarget(resolvedHost, DISPOSABLE_DB);

        String explicitPass = System.getProperty("test.mysql.pass");
        if (explicitPass == null || explicitPass.isBlank()) {
            explicitPass = System.getenv("TEST_MYSQL_PASS");
        }
        if (explicitPass == null || explicitPass.isBlank()) {
            throw new IllegalStateException(
                    "SAFETY BLOCK: Explicit 'TEST_MYSQL_PASS' (or -Dtest.mysql.pass) is required before resetting "
                            + DISPOSABLE_DB + "."
            );
        }

        TestDatabaseSupport.resetTestDatabase(DISPOSABLE_DB);
        DataSource ds = TestDatabaseSupport.createTestDataSource(DISPOSABLE_DB);
        try (var conn = ds.getConnection();
             var st = conn.createStatement();
             var rs = st.executeQuery("SELECT DATABASE()")) {
            rs.next();
            assertThat(rs.getString(1)).isEqualTo(DISPOSABLE_DB);
        }
        return ds;
    }

    @Test
    @Order(1)
    @DisplayName("V106 -> V107 incremental upgrade preserves legacy NULL rows, enforces exact 7-value binary CHECKs & fenced progress")
    void v106ToV107UpgradeEnforcesConstraintsAndFencedProgress() throws Exception {
        DataSource ds = resetAndOpenDisposableSchema();
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        // 1. Migrate to V106 baseline
        Flyway toV106 = Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .target("106")
                .load();
        MigrateResult pre = toV106.migrate();
        assertThat(pre.targetSchemaVersion).isEqualTo("106");

        // 2. Seed pre-V107 job and staged replacement rows
        String videoAssetId = UUID.randomUUID().toString();
        String videoVerId = UUID.randomUUID().toString();
        seedMediaAssetAndVersion(jdbc, videoAssetId, videoVerId, "VIDEO");

        String legacyJobId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO media_video_packaging_jobs
                    (id, asset_id, source_version_id, source_version_number, packaging_mode, status,
                     lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version)
                VALUES (?, ?, ?, 1, 'HYBRID', 'SUCCEEDED', 1, 1, 3, ?, ?, ?, 0)
                """, legacyJobId, videoAssetId, videoVerId, Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0));

        String titleId = UUID.randomUUID().toString();
        String entryId = UUID.randomUUID().toString();
        seedTitleAndEntry(jdbc, titleId, entryId, videoAssetId);

        String legacyReplId = UUID.randomUUID().toString();
        insertReplacementRow(jdbc, legacyReplId, entryId, "legacy-idemp-1", videoAssetId, null);

        // 3. Upgrade V106 -> V107
        Flyway toV107 = Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .target("107")
                .load();
        MigrateResult v107Result = toV107.migrate();
        assertThat(v107Result.migrationsExecuted).isEqualTo(1);
        assertThat(v107Result.targetSchemaVersion).isEqualTo("107");
        MigrationInfo v107Info = toV107.info().current();
        assertThat(v107Info).isNotNull();
        assertThat(v107Info.getVersion().getVersion()).isEqualTo("107");
        assertThat(v107Info.getState()).isEqualTo(MigrationState.SUCCESS);

        // 4. Verify pre-existing rows survive with NULL requested_renditions and NULL progress_*
        Map<String, Object> legacyJobRow = jdbc.queryForMap(
                "SELECT requested_renditions, progress_phase, progress_percent, progress_json FROM media_video_packaging_jobs WHERE id = ?",
                legacyJobId
        );
        assertThat(legacyJobRow.get("requested_renditions")).isNull();
        assertThat(legacyJobRow.get("progress_phase")).isNull();
        assertThat(legacyJobRow.get("progress_percent")).isNull();
        assertThat(legacyJobRow.get("progress_json")).isNull();

        Map<String, Object> legacyReplRow = jdbc.queryForMap(
                "SELECT requested_renditions FROM screen_entry_video_replacements WHERE id = ?",
                legacyReplId
        );
        assertThat(legacyReplRow.get("requested_renditions")).isNull();

        // 5. Verify all 7 canonical values succeed on BOTH tables
        for (String canonical : HlsRequestedRenditions.CANONICAL_CSV_VALUES) {
            String jobId = UUID.randomUUID().toString();
            jdbc.update("""
                    INSERT INTO media_video_packaging_jobs
                        (id, asset_id, source_version_id, source_version_number, packaging_mode, requested_renditions,
                         status, lease_generation, attempt_count, max_attempts, next_attempt_at,
                         progress_phase, progress_percent, progress_json, created_at, updated_at, persistence_version)
                    VALUES (?, ?, ?, 1, 'HYBRID', ?, 'SUCCEEDED', 1, 1, 3, ?, 'COMPLETED', 100, '{}', ?, ?, 0)
                    """, jobId, videoAssetId, videoVerId, canonical, Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0));

            String replId = UUID.randomUUID().toString();
            insertReplacementRowWithRenditions(jdbc, replId, entryId, "idemp-" + canonical, videoAssetId, canonical);
        }

        // 6. Verify invalid rendition values (case, whitespace, separator, duplicate, unknown, order) are rejected by exact V107 CHECK constraint on BOTH tables
        List<String> invalidRenditions = List.of(
                "1080P", "2160P,1080p", "720p,1080p", "720p,2160p",
                "1080p,1080p", "", "480p", "1080p ", " 1080p", "2160p, 1080p", "1080p;720p"
        );
        for (String bad : invalidRenditions) {
            assertThatThrownBy(() -> jdbc.update("""
                    INSERT INTO media_video_packaging_jobs
                        (id, asset_id, source_version_id, source_version_number, packaging_mode, requested_renditions,
                         status, lease_generation, attempt_count, max_attempts, next_attempt_at, created_at, updated_at, persistence_version)
                    VALUES (?, ?, ?, 1, 'HYBRID', ?, 'SUCCEEDED', 1, 1, 3, ?, ?, ?, 0)
                    """, UUID.randomUUID().toString(), videoAssetId, videoVerId, bad, Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0)))
                    .isInstanceOf(DataAccessException.class)
                    .hasMessageContaining("chk_hls_job_requested_renditions_v107");

            assertThatThrownBy(() -> insertReplacementRowWithRenditions(
                    jdbc, UUID.randomUUID().toString(), entryId, "bad-" + UUID.randomUUID(), videoAssetId, bad))
                    .isInstanceOf(DataAccessException.class)
                    .hasMessageContaining("chk_screen_vid_repl_requested_renditions_v107");
        }

        // 7. Verify progress_percent (> 100) and invalid progress_phase rejected by exact CHECKs
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO media_video_packaging_jobs
                    (id, asset_id, source_version_id, source_version_number, packaging_mode,
                     status, lease_generation, attempt_count, max_attempts, next_attempt_at,
                     progress_phase, progress_percent, created_at, updated_at, persistence_version)
                VALUES (?, ?, ?, 1, 'HYBRID', 'SUCCEEDED', 1, 1, 3, ?, 'ENCODING_VIDEO', 101, ?, ?, 0)
                """, UUID.randomUUID().toString(), videoAssetId, videoVerId, Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0)))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_job_progress_percent_v107");

        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO media_video_packaging_jobs
                    (id, asset_id, source_version_id, source_version_number, packaging_mode,
                     status, lease_generation, attempt_count, max_attempts, next_attempt_at,
                     progress_phase, progress_percent, created_at, updated_at, persistence_version)
                VALUES (?, ?, ?, 1, 'HYBRID', 'SUCCEEDED', 1, 1, 3, ?, 'INVALID_PHASE', 50, ?, ?, 0)
                """, UUID.randomUUID().toString(), videoAssetId, videoVerId, Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0)))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_job_progress_phase_v107");

        // 8. Verify fenced single-row heartbeat+progress UPDATE accepts active lease and rejects stale generation
        String activeAssetId = UUID.randomUUID().toString();
        String activeVerId = UUID.randomUUID().toString();
        seedMediaAssetAndVersion(jdbc, activeAssetId, activeVerId, "VIDEO");
        String pkgId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO media_video_hls_packages
                    (id, asset_id, source_version_id, source_version_number, package_uuid, attempt_number,
                     storage_provider_id, storage_bucket_name, base_prefix, master_manifest_key,
                     segment_duration_seconds, status, created_at, updated_at, persistence_version)
                VALUES (?, ?, ?, 1, ?, 1, 'r2_hls_public', 'kiemlai-hls-public', ?, ?, 6, 'PROCESSING', ?, ?, 0)
                """, pkgId, activeAssetId, activeVerId, UUID.randomUUID().toString(),
                "objects/hls/" + activeAssetId + "/v1/p/", "objects/hls/" + activeAssetId + "/v1/p/master.m3u8",
                Timestamp.from(T0), Timestamp.from(T0));

        String leasedJobId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO media_video_packaging_jobs
                    (id, asset_id, source_version_id, source_version_number, packaging_mode, requested_renditions,
                     status, lease_generation, current_package_id, attempt_count, max_attempts,
                     lease_owner, lease_expires_at, heartbeat_at, next_attempt_at, created_at, updated_at, persistence_version)
                VALUES (?, ?, ?, 1, 'HYBRID', '2160p,1080p', 'LEASED', 2, ?, 2, 3, 'worker-1', ?, ?, ?, ?, ?, 0)
                """, leasedJobId, activeAssetId, activeVerId, pkgId,
                Timestamp.from(T0.plusSeconds(120)), Timestamp.from(T0), Timestamp.from(T0),
                Timestamp.from(T0), Timestamp.from(T0));

        HlsPackagingProgressSnapshot snap = new HlsPackagingProgressSnapshot(
                1, HlsPackagingProgressPhase.ENCODING_VIDEO, 55, 62, 600.0, 960.0, 1.5, 36.0, 240L,
                List.of("2160p", "1080p"),
                List.of(new TierProgress("2160p", 100, 98, "ENCODING"), new TierProgress("1080p", 100, 100, "ENCODING")),
                198, 500_000_000L, 2, 10_000_000L, 1, false, T0.plusSeconds(10).toEpochMilli()
        );
        String json = snap.toBoundedJson();

        String fencedUpdateSql = """
                UPDATE media_video_packaging_jobs
                SET heartbeat_at = ?, lease_expires_at = ?, progress_phase = ?, progress_percent = ?,
                    progress_json = ?, updated_at = ?, persistence_version = persistence_version + 1
                WHERE id = ? AND packaging_mode = ? AND status = 'LEASED'
                  AND lease_owner = ? AND lease_generation = ? AND lease_expires_at IS NOT NULL AND lease_expires_at > ?
                """;
        // Stale generation 1 -> 0 rows updated
        int staleRows = jdbc.update(fencedUpdateSql,
                Timestamp.from(T0.plusSeconds(10)), Timestamp.from(T0.plusSeconds(130)),
                "ENCODING_VIDEO", 55, json, Timestamp.from(T0.plusSeconds(10)),
                leasedJobId, "HYBRID", "worker-1", 1L, Timestamp.from(T0.plusSeconds(10)));
        assertThat(staleRows).isZero();

        // Active generation 2 -> 1 row updated
        int activeRows = jdbc.update(fencedUpdateSql,
                Timestamp.from(T0.plusSeconds(10)), Timestamp.from(T0.plusSeconds(130)),
                "ENCODING_VIDEO", 55, json, Timestamp.from(T0.plusSeconds(10)),
                leasedJobId, "HYBRID", "worker-1", 2L, Timestamp.from(T0.plusSeconds(10)));
        assertThat(activeRows).isEqualTo(1);

        Map<String, Object> updatedJob = jdbc.queryForMap(
                "SELECT progress_phase, progress_percent, progress_json, persistence_version FROM media_video_packaging_jobs WHERE id = ?",
                leasedJobId
        );
        assertThat(updatedJob.get("progress_phase")).isEqualTo("ENCODING_VIDEO");
        assertThat(((Number) updatedJob.get("progress_percent")).intValue()).isEqualTo(55);
        assertThat(updatedJob.get("progress_json")).isEqualTo(json);
        assertThat(((Number) updatedJob.get("persistence_version")).longValue()).isEqualTo(1L);
    }

    @Test
    @Order(2)
    @DisplayName("Fresh V1 -> V107 installation succeeds cleanly with zero migration errors")
    void freshInstallToV107SucceedsCleanly() throws Exception {
        DataSource ds = resetAndOpenDisposableSchema();
        Flyway flyway = Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .target("107")
                .load();
        MigrateResult res = flyway.migrate();
        assertThat(res.targetSchemaVersion).isEqualTo("107");
        assertThat(flyway.info().pending()).isEmpty();
    }

    private static void seedMediaAssetAndVersion(JdbcTemplate jdbc, String assetId, String versionId, String mediaType) {
        jdbc.update("""
                INSERT INTO media_assets
                    (id, media_type, visibility, status, current_version_number, client_tag, created_at, updated_at, persistence_version)
                VALUES (?, ?, 'PRIVATE', 'ACTIVE', 1, ?, ?, ?, 0)
                """, assetId, mediaType, "screen.v107:" + assetId.substring(0, 8), Timestamp.from(T0), Timestamp.from(T0));
        jdbc.update("""
                INSERT INTO media_asset_versions
                    (id, asset_id, version_number, storage_provider_id, storage_key, mime_type, size_bytes,
                     content_hash, content_hash_status, original_filename, created_at)
                VALUES (?, ?, 1, 'local-source', ?, 'video/mp4', 1048576, ?, 'SERVER_COMPUTED', 'source.mp4', ?)
                """, versionId, assetId, "ref/" + assetId + "/source.mp4", SHA_A, Timestamp.from(T0));
    }

    private static void seedTitleAndEntry(JdbcTemplate jdbc, String titleId, String entryId, String videoAssetId) {
        jdbc.update("""
                INSERT INTO screen_titles
                    (id, slug, title, structure, presentation, status, published_at, created_at, updated_at)
                VALUES (?, ?, 'Kiem Lai V107', 'SERIES', 'ANIMATION_3D', 'PUBLISHED', ?, ?, ?)
                """, titleId, "kiem-lai-v107-" + titleId.substring(0, 8),
                Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0));
        jdbc.update("""
                INSERT INTO screen_entries
                    (id, title_id, slug, type, number, title, video_media_asset_id, duration_seconds, status,
                     published_at, created_at, updated_at)
                VALUES (?, ?, 'tap-1', 'EPISODE', 1, 'Tap 1', ?, 1200, 'PUBLISHED', ?, ?, ?)
                """, entryId, titleId, videoAssetId, Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0));
    }

    private static void insertReplacementRow(
            JdbcTemplate jdbc, String replId, String entryId, String idempKey, String baseVideoId, String ignored
    ) {
        jdbc.update("""
                INSERT INTO screen_entry_video_replacements
                    (id, screen_entry_id, idempotency_key, request_semantic_fingerprint_sha256, candidate_generation,
                     preparation_attempt, base_live_video_media_asset_id, base_live_video_version_number,
                     candidate_video_media_asset_id, candidate_video_relative_path, candidate_video_source_size_bytes,
                     candidate_video_source_mtime_epoch_ms, candidate_video_source_mtime_subms_nanos,
                     candidate_original_audio_media_asset_id, candidate_original_audio_language, candidate_original_audio_label,
                     optional_dub_status, archive_superseded_original_audio, update_duration_on_cutover,
                     packaging_job_id, status, cancelled_at, created_at, updated_at, persistence_version)
                VALUES (?, ?, ?, ?, 1, 1, ?, 1, ?, 'ep1.mp4', 1000, 1000, 0, ?, 'zh', 'Orig',
                        'NONE', 1, 0, ?, 'CANCELLED', ?, ?, ?, 0)
                """, replId, entryId, idempKey, SHA_A, baseVideoId, UUID.randomUUID().toString(),
                UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0));
    }

    private static void insertReplacementRowWithRenditions(
            JdbcTemplate jdbc, String replId, String entryId, String idempKey, String baseVideoId, String renditions
    ) {
        jdbc.update("""
                INSERT INTO screen_entry_video_replacements
                    (id, screen_entry_id, idempotency_key, request_semantic_fingerprint_sha256, candidate_generation,
                     preparation_attempt, base_live_video_media_asset_id, base_live_video_version_number,
                     candidate_video_media_asset_id, candidate_video_relative_path, candidate_video_source_size_bytes,
                     candidate_video_source_mtime_epoch_ms, candidate_video_source_mtime_subms_nanos,
                     requested_renditions,
                     candidate_original_audio_media_asset_id, candidate_original_audio_language, candidate_original_audio_label,
                     optional_dub_status, archive_superseded_original_audio, update_duration_on_cutover,
                     packaging_job_id, status, cancelled_at, created_at, updated_at, persistence_version)
                VALUES (?, ?, ?, ?, 1, 1, ?, 1, ?, 'ep1.mp4', 1000, 1000, 0, ?, ?, 'zh', 'Orig',
                        'NONE', 1, 0, ?, 'CANCELLED', ?, ?, ?, 0)
                """, replId, entryId, idempKey, SHA_A, baseVideoId, UUID.randomUUID().toString(),
                renditions, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0));
    }
}
