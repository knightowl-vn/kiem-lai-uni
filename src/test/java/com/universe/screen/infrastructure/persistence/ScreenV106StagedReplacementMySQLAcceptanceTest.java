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
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Isolated real MySQL 8 Flyway V105 -&gt; V106 destructive-schema upgrade, CHECK/UNIQUE/binary-collation,
 * EXPLAIN query-plan, and InnoDB concurrency acceptance suite (CP04-B).
 *
 * <p><b>DESTRUCTIVE RESET GUARD (R2):</b> This suite executes {@code DROP DATABASE IF EXISTS} +
 * {@code CREATE DATABASE} strictly on the allowlisted disposable loopback schema
 * {@code kiemlai_screen_schema_test}. It refuses to run unless ALL of the following are explicitly provided:
 * <ul>
 *   <li>{@code -Dscreen.mysql.allowDestructiveSchemaReset=true}</li>
 *   <li>{@code -Dscreen.mysql.destructiveResetDb=kiemlai_screen_schema_test}</li>
 *   <li>{@code TEST_MYSQL_PASS} (or {@code -Dtest.mysql.pass})</li>
 *   <li>Loopback host on port 3306 ({@code localhost:3306} or {@code 127.0.0.1:3306})</li>
 * </ul>
 * Setting {@code TEST_MYSQL_DB=kiemlai_test} alone NEVER authorizes resetting any schema.
 * For non-destructive production-path MySQL verification on {@code kiemlai_test}, run
 * {@link ScreenV106ProductionPathsMySQLIntegrationTest}.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 120, unit = TimeUnit.SECONDS)
@DisplayName("MS08 CP04-B V105->V106 Real MySQL 8 Migration, Constraints, EXPLAIN & InnoDB Concurrency Acceptance")
class ScreenV106StagedReplacementMySQLAcceptanceTest {

    private static final String DISPOSABLE_DB = "kiemlai_screen_schema_test";
    private static final String ALLOW_DESTRUCTIVE_PROP = "screen.mysql.allowDestructiveSchemaReset";
    private static final String DESTRUCTIVE_DB_PROP = "screen.mysql.destructiveResetDb";
    private static final String SHA_A = "a".repeat(64);
    private static final String SHA_B = "b".repeat(64);
    private static final Instant T0 = Instant.parse("2026-12-08T12:00:00Z");

    private static DataSource resetAndOpenDisposableSchema() throws Exception {
        if (!"true".equalsIgnoreCase(System.getProperty(ALLOW_DESTRUCTIVE_PROP))) {
            throw new IllegalStateException(
                    "SAFETY BLOCK: Destructive V105->V106 schema reset on '" + DISPOSABLE_DB
                            + "' requires explicit opt-in -D" + ALLOW_DESTRUCTIVE_PROP + "=true "
                            + "and -D" + DESTRUCTIVE_DB_PROP + "=" + DISPOSABLE_DB
                            + ". For non-destructive kiemlai_test verification, run ScreenV106ProductionPathsMySQLIntegrationTest."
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
    @DisplayName("V105 -> V106 upgrade preserves pre-existing rows & V100 outbox, enforces SQL-01/KL-05/DESIGN-R2/R4 CHECKs, binary idempotency, active uniqueness, and real EXPLAIN indexes")
    void v105ToV106UpgradeEnforcesConstraintsIndexesAndBinaryIdempotency() throws Exception {
        DataSource ds = resetAndOpenDisposableSchema();
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        // 1. Migrate strictly to V105 baseline (exact 105 migrations V1..V105)
        Flyway v105 = flywayFor(ds, "105");
        MigrateResult preResult = v105.migrate();
        assertThat(preResult.migrationsExecuted).isEqualTo(105);
        v105.validate();

        // Seed pre-V106 rows using EXACT V31/V87/V89/V100/V101 columns:
        // title, entry, video/audio/subtitle assets, legacy audio track (NULL provenance),
        // valid READY AUDIO_ONLY track package with object_count=3 (must survive V106 SQL-01!)
        Timestamp ts = Timestamp.from(T0);
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID videoVerId = UUID.randomUUID();
        UUID videoAsset2Id = UUID.randomUUID();
        UUID videoVer2Id = UUID.randomUUID();
        UUID audioAssetId = UUID.randomUUID();
        UUID audioVerId = UUID.randomUUID();
        UUID audioAsset2Id = UUID.randomUUID();
        UUID audioVer2Id = UUID.randomUUID();
        UUID audioAsset3Id = UUID.randomUUID();
        UUID audioVer3Id = UUID.randomUUID();
        UUID subAssetId = UUID.randomUUID();
        UUID subVerId = UUID.randomUUID();
        UUID subAsset2Id = UUID.randomUUID();
        UUID subVer2Id = UUID.randomUUID();
        UUID legacyAudioTrackId = UUID.randomUUID();

        seedAssetAndVersion(jdbc, videoAssetId, videoVerId, "VIDEO", "PRIVATE", "local-source", "ref/" + videoAssetId + "/ep1.mp4", "video/mp4", "screen.local-vid:" + entryId, ts);
        seedAssetAndVersion(jdbc, videoAsset2Id, videoVer2Id, "VIDEO", "PRIVATE", "local-source", "ref/" + videoAsset2Id + "/ep2.mp4", "video/mp4", "screen.local-vid:other", ts);
        seedAssetAndVersion(jdbc, audioAssetId, audioVerId, "AUDIO", "PRIVATE", "local-source", "ref/" + audioAssetId + "/ep1-orig.m4a", "audio/mp4", "screen.local-orig:" + entryId, ts);
        seedAssetAndVersion(jdbc, audioAsset2Id, audioVer2Id, "AUDIO", "PRIVATE", "local-source", "ref/" + audioAsset2Id + "/ep1-alt.m4a", "audio/mp4", "screen.local-alt:" + entryId, ts);
        seedAssetAndVersion(jdbc, audioAsset3Id, audioVer3Id, "AUDIO", "PRIVATE", "local-source", "ref/" + audioAsset3Id + "/ep1-dub.m4a", "audio/mp4", "screen.local-dub:" + entryId, ts);
        seedAssetAndVersion(jdbc, subAssetId, subVerId, "DOCUMENT", "PRIVATE", "r2", "objects/screen/subtitles/ep1.vtt", "text/vtt", "screen.subtitle:" + entryId, ts);
        seedAssetAndVersion(jdbc, subAsset2Id, subVer2Id, "DOCUMENT", "PRIVATE", "r2", "objects/screen/subtitles/ep1-en.vtt", "text/vtt", "screen.subtitle:en:" + entryId, ts);

        jdbc.update("""
                INSERT INTO screen_titles (id, slug, title, structure, presentation, status, published_at, created_at, updated_at)
                VALUES (?, 'kiem-lai-v106', 'Kiếm Lai', 'SERIES', 'ANIMATION_3D', 'PUBLISHED', ?, ?, ?)
                """, titleId.toString(), ts, ts, ts);
        jdbc.update("""
                INSERT INTO screen_titles (id, slug, title, structure, presentation, status, published_at, created_at, updated_at)
                VALUES (?, 'kiem-lai-v106-draft', 'Kiếm Lai Draft', 'SERIES', 'ANIMATION_3D', 'DRAFT', NULL, ?, ?)
                """, UUID.randomUUID().toString(), ts, ts);
        jdbc.update("""
                INSERT INTO screen_entries (id, title_id, slug, type, number, title, video_media_asset_id, duration_seconds, status, published_at, created_at, updated_at)
                VALUES (?, ?, 'tap-1', 'EPISODE', 1, 'Tập 1', ?, 1200, 'PUBLISHED', ?, ?, ?)
                """, entryId.toString(), titleId.toString(), videoAssetId.toString(), ts, ts, ts);
        jdbc.update("""
                INSERT INTO screen_entry_audio_tracks (
                    id, screen_entry_id, audio_media_asset_id, track_kind, language_code, display_label,
                    access_mode, publication_status, is_default, display_order, created_at, updated_at
                ) VALUES (?, ?, ?, 'ORIGINAL', 'zh', 'Gốc cũ', 'PUBLIC', 'PUBLISHED', 1, 0, ?, ?)
                """, legacyAudioTrackId.toString(), entryId.toString(), audioAssetId.toString(), ts, ts);
        jdbc.update("""
                INSERT INTO screen_entry_subtitles (
                    id, screen_entry_id, subtitle_media_asset_id, language_code, display_label,
                    format, access_mode, publication_status, is_default, display_order, created_at, updated_at
                ) VALUES (?, ?, ?, 'vi', 'Tiếng Việt', 'WEBVTT', 'PUBLIC', 'PUBLISHED', 1, 0, ?, ?)
                """, UUID.randomUUID().toString(), entryId.toString(), subAssetId.toString(), ts, ts);
        jdbc.update("""
                INSERT INTO screen_entry_subtitles (
                    id, screen_entry_id, subtitle_media_asset_id, language_code, display_label,
                    format, access_mode, publication_status, is_default, display_order, created_at, updated_at
                ) VALUES (?, ?, ?, 'en', 'English', 'WEBVTT', 'PUBLIC', 'PUBLISHED', 0, 1, ?, ?)
                """, UUID.randomUUID().toString(), entryId.toString(), subAsset2Id.toString(), ts, ts);

        // Pre-V106 READY AUDIO_ONLY track package with object_count=3 (must survive V106 SQL-01!)
        UUID preAudioPkgId = UUID.randomUUID();
        insertTrackPackage(
                jdbc, preAudioPkgId, audioAssetId, audioVerId, "AUDIO_ONLY", "PUBLIC_HLS",
                "r2-hls", "hls-pub", "hls/audio/pre-v106/", "hls/audio/pre-v106/audio.m3u8",
                SHA_A, null, 1024L, 3, "READY", ts, ts, ts
        );

        // 2. Apply V106 migration & verify exact count (105 + 1 = 106), idempotency, V100 outbox retention, and legacy NULL provenance
        Flyway v106 = flywayFor(ds, "106");
        MigrateResult upgradeResult = v106.migrate();
        assertThat(upgradeResult.migrationsExecuted).isEqualTo(1);
        v106.validate();
        assertThat(v106.migrate().migrationsExecuted).isZero();

        MigrationInfo[] applied = v106.info().applied();
        assertThat(applied).hasSize(106);
        assertThat(applied).anySatisfy(mi -> {
            assertThat(mi.getVersion().getVersion()).isEqualTo("106");
            assertThat(mi.getState()).isEqualTo(MigrationState.SUCCESS);
        });

        Integer outboxExists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = 'media_hls_revocation_outbox'",
                Integer.class, DISPOSABLE_DB
        );
        assertThat(outboxExists).isEqualTo(1);

        Map<String, Object> legacyTrackProv = jdbc.queryForMap(
                "SELECT source_origin, derived_from_video_media_asset_id, derived_from_video_version_number FROM screen_entry_audio_tracks WHERE id = ?",
                legacyAudioTrackId.toString()
        );
        assertThat(legacyTrackProv.get("source_origin")).isNull();
        assertThat(legacyTrackProv.get("derived_from_video_media_asset_id")).isNull();
        assertThat(legacyTrackProv.get("derived_from_video_version_number")).isNull();

        // 3. SQL-01 CHECK verification (valid controls FIRST, then exact-constraint invalid rejections)
        // 3A. media_video_hls_packages (chk_hls_pkg_ready_evidence_v106)
        insertLegacyHlsPackage(
                jdbc, UUID.randomUUID(), videoAssetId, videoVerId, 1,
                "hls/legacy/ok-ready/", "hls/legacy/ok-ready/master.m3u8",
                SHA_A, 4096L, 4, "READY", ts, ts, ts
        );
        insertLegacyHlsPackage(
                jdbc, UUID.randomUUID(), videoAssetId, videoVerId, 2,
                "hls/legacy/ok-proc/", "hls/legacy/ok-proc/master.m3u8",
                null, null, null, "PROCESSING", null, null, ts
        );
        assertThatThrownBy(() -> insertLegacyHlsPackage(
                jdbc, UUID.randomUUID(), videoAsset2Id, videoVer2Id, 1,
                "hls/legacy/bad-obj3/", "hls/legacy/bad-obj3/master.m3u8",
                SHA_A, 4096L, 3, "READY", ts, ts, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_pkg_ready_evidence_v106");

        assertThatThrownBy(() -> insertLegacyHlsPackage(
                jdbc, UUID.randomUUID(), videoAsset2Id, videoVer2Id, 2,
                "hls/legacy/bad-null-obj/", "hls/legacy/bad-null-obj/master.m3u8",
                SHA_A, 4096L, null, "READY", ts, ts, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_pkg_ready_evidence_v106");

        assertThatThrownBy(() -> insertLegacyHlsPackage(
                jdbc, UUID.randomUUID(), videoAsset2Id, videoVer2Id, 3,
                "hls/legacy/bad-null-size/", "hls/legacy/bad-null-size/master.m3u8",
                SHA_A, null, 4, "READY", ts, ts, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_pkg_ready_evidence_v106");

        // 3B. media_hls_track_packages (chk_hls_track_pkg_ready_evidence_v106)
        // Valid control: VIDEO_ONLY READY object_count=4 + PROCESSING with NULL evidence
        UUID validVideoTrackPkgId = UUID.randomUUID();
        insertTrackPackage(
                jdbc, validVideoTrackPkgId, videoAssetId, videoVerId, "VIDEO_ONLY", "PUBLIC_HLS",
                "r2-hls", "hls-pub", "hls/video/ok-ready/", "hls/video/ok-ready/video.m3u8",
                SHA_A, null, 8192L, 4, "READY", ts, ts, ts
        );
        insertTrackPackage(
                jdbc, UUID.randomUUID(), videoAsset2Id, videoVer2Id, "VIDEO_ONLY", "PUBLIC_HLS",
                "r2-hls", "hls-pub", "hls/video/ok-proc/", "hls/video/ok-proc/video.m3u8",
                null, null, null, null, "PROCESSING", null, null, ts
        );
        // Invalid: AUDIO_ONLY READY object_count=2 -> rejected
        assertThatThrownBy(() -> insertTrackPackage(
                jdbc, UUID.randomUUID(), audioAsset2Id, audioVer2Id, "AUDIO_ONLY", "PRIVATE_HLS",
                "b2-hls", "hls-priv", "hls/audio/bad-obj2/", "hls/audio/bad-obj2/audio.m3u8",
                SHA_A, validVideoTrackPkgId, 1024L, 2, "READY", ts, ts, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_track_pkg_ready_evidence_v106");
        // Invalid: VIDEO_ONLY READY object_count=3 -> rejected
        assertThatThrownBy(() -> insertTrackPackage(
                jdbc, UUID.randomUUID(), videoAsset2Id, videoVer2Id, "VIDEO_ONLY", "PUBLIC_HLS",
                "r2-hls", "hls-pub", "hls/video/bad-obj3/", "hls/video/bad-obj3/video.m3u8",
                SHA_A, null, 4096L, 3, "READY", ts, ts, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_track_pkg_ready_evidence_v106");
        // Invalid: VIDEO_ONLY READY with NULL object_count (3VL trap) -> rejected
        assertThatThrownBy(() -> insertTrackPackage(
                jdbc, UUID.randomUUID(), videoAsset2Id, videoVer2Id, "VIDEO_ONLY", "PUBLIC_HLS",
                "r2-hls", "hls-pub", "hls/video/bad-null/", "hls/video/bad-null/video.m3u8",
                SHA_A, null, 4096L, null, "READY", ts, ts, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_hls_track_pkg_ready_evidence_v106");

        // 4. KL-05 provenance CHECK verification (valid controls FIRST, then invalid variants)
        jdbc.update("""
                INSERT INTO screen_entry_audio_tracks (
                    id, screen_entry_id, audio_media_asset_id, track_kind, source_origin,
                    derived_from_video_media_asset_id, derived_from_video_version_number,
                    language_code, display_label, access_mode, publication_status, is_default, display_order, created_at, updated_at
                ) VALUES (?, ?, ?, 'ORIGINAL', 'EMBEDDED_VIDEO_EXTRACTION', ?, 1, 'zh', 'Embedded OK', 'PUBLIC', 'DRAFT', 0, 1, ?, ?)
                """, UUID.randomUUID().toString(), entryId.toString(), audioAsset2Id.toString(), videoAssetId.toString(), ts, ts);

        jdbc.update("""
                INSERT INTO screen_entry_audio_tracks (
                    id, screen_entry_id, audio_media_asset_id, track_kind, source_origin,
                    derived_from_video_media_asset_id, derived_from_video_version_number,
                    language_code, display_label, access_mode, publication_status, is_default, display_order, created_at, updated_at
                ) VALUES (?, ?, ?, 'DUBBED', 'STANDALONE_LOCAL', NULL, NULL, 'vi', 'Dub OK', 'PRIVATE', 'DRAFT', 0, 2, ?, ?)
                """, UUID.randomUUID().toString(), entryId.toString(), audioAsset3Id.toString(), ts, ts);

        // Invalid: EMBEDDED_VIDEO_EXTRACTION without derived_from_video_media_asset_id -> rejected
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO screen_entry_audio_tracks (
                    id, screen_entry_id, audio_media_asset_id, track_kind, source_origin,
                    derived_from_video_media_asset_id, derived_from_video_version_number,
                    language_code, display_label, access_mode, publication_status, is_default, display_order, created_at, updated_at
                ) VALUES (?, ?, ?, 'ORIGINAL', 'EMBEDDED_VIDEO_EXTRACTION', NULL, NULL, 'en', 'Bad Prov', 'PUBLIC', 'DRAFT', 0, 3, ?, ?)
                """, UUID.randomUUID().toString(), entryId.toString(), UUID.randomUUID().toString(), ts, ts))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_screen_audio_track_provenance_v106");

        // Invalid: STANDALONE_LOCAL with non-NULL derived video -> rejected
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO screen_entry_audio_tracks (
                    id, screen_entry_id, audio_media_asset_id, track_kind, source_origin,
                    derived_from_video_media_asset_id, derived_from_video_version_number,
                    language_code, display_label, access_mode, publication_status, is_default, display_order, created_at, updated_at
                ) VALUES (?, ?, ?, 'DUBBED', 'STANDALONE_LOCAL', ?, 1, 'en', 'Bad Standalone', 'PRIVATE', 'DRAFT', 0, 4, ?, ?)
                """, UUID.randomUUID().toString(), entryId.toString(), UUID.randomUUID().toString(), videoAssetId.toString(), ts, ts))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_screen_audio_track_provenance_v106");

        // 5. screen_entry_video_replacements: binary collation idempotency, active uniqueness, optional dub terminal CHECK, sub-ms nanos CHECK
        UUID repl1 = UUID.randomUUID();
        insertReplacementRow(
                jdbc, repl1, entryId, "CaseKeyA", 1, videoAssetId,
                UUID.randomUUID(), UUID.randomUUID(), null, "NONE",
                UUID.randomUUID(), null, "STAGED", 123_456, null, ts
        );

        // Second active row on same entry -> rejected by uq_screen_vid_repl_one_active
        assertThatThrownBy(() -> insertReplacementRow(
                jdbc, UUID.randomUUID(), entryId, "casekeya", 2, videoAssetId,
                UUID.randomUUID(), UUID.randomUUID(), null, "NONE",
                UUID.randomUUID(), null, "STAGED", 0, null, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("uq_screen_vid_repl_one_active");

        // Mark repl1 CANCELLED -> now lowercase "casekeya" is ACCEPTED (proving utf8mb4_0900_bin case sensitivity + terminal release!)
        jdbc.update("""
                UPDATE screen_entry_video_replacements
                SET status = 'CANCELLED', preparation_owner_id = NULL, preparation_lease_expires_at = NULL, cancelled_at = ?
                WHERE id = ?
                """, ts, repl1.toString());

        UUID repl2 = UUID.randomUUID();
        insertReplacementRow(
                jdbc, repl2, entryId, "casekeya", 2, videoAssetId,
                UUID.randomUUID(), UUID.randomUUID(), null, "NONE",
                UUID.randomUUID(), null, "STAGED", 999_999, null, ts
        );

        // Exact duplicate idempotency key "CaseKeyA" -> rejected by uq_screen_vid_repl_entry_idemp
        jdbc.update("UPDATE screen_entry_video_replacements SET status = 'CANCELLED', preparation_owner_id = NULL, preparation_lease_expires_at = NULL, cancelled_at = ? WHERE id = ?", ts, repl2.toString());
        assertThatThrownBy(() -> insertReplacementRow(
                jdbc, UUID.randomUUID(), entryId, "CaseKeyA", 3, videoAssetId,
                UUID.randomUUID(), UUID.randomUUID(), null, "NONE",
                UUID.randomUUID(), null, "STAGED", 0, null, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("uq_screen_vid_repl_entry_idemp");

        // R4 sub-ms nanos bounds check: >= 1_000_000 rejected by chk_screen_vid_repl_video_source_meta
        assertThatThrownBy(() -> insertReplacementRow(
                jdbc, UUID.randomUUID(), entryId, "bad-subms", 4, videoAssetId,
                UUID.randomUUID(), UUID.randomUUID(), null, "NONE",
                UUID.randomUUID(), null, "STAGED", 1_000_000, null, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_screen_vid_repl_video_source_meta");

        // DESIGN-R2 valid control: READY_FOR_CUTOVER with optional_dub_status='READY' and dub sub-ms nanos succeeds
        UUID replReadyControl = UUID.randomUUID();
        insertReplacementRow(
                jdbc, replReadyControl, entryId, "ready-dub-ok", 5, videoAssetId,
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "READY",
                UUID.randomUUID(), ts, "READY_FOR_CUTOVER", 250_000, 750_000, ts
        );
        jdbc.update("UPDATE screen_entry_video_replacements SET status = 'CANCELLED', cancelled_at = ? WHERE id = ?", ts, replReadyControl.toString());

        // DESIGN-R2 invalid variant: READY_FOR_CUTOVER with optional_dub_status='PENDING' -> rejected by chk_screen_vid_repl_dub_terminal_before_ready
        assertThatThrownBy(() -> insertReplacementRow(
                jdbc, UUID.randomUUID(), entryId, "bad-dub-pending", 6, videoAssetId,
                UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "PENDING",
                UUID.randomUUID(), ts, "READY_FOR_CUTOVER", 250_000, 750_000, ts
        )).isInstanceOf(DataAccessException.class)
                .hasMessageContaining("chk_screen_vid_repl_dub_terminal_before_ready");

        // 6. Verify ALL actual V106 indexes exist in information_schema and appear in real MySQL 8 EXPLAIN plans
        assertIndexExists(jdbc, "screen_entry_audio_tracks", "idx_screen_audio_track_media_asset");
        assertIndexExists(jdbc, "screen_entry_audio_tracks", "idx_screen_audio_track_derived_video");
        assertIndexExists(jdbc, "screen_entry_subtitles", "idx_screen_subtitle_media_asset");
        assertIndexExists(jdbc, "screen_titles", "idx_screen_titles_status_published_id");
        assertIndexExists(jdbc, "media_hls_track_packages", "idx_hls_track_pkg_purge");
        assertIndexExists(jdbc, "screen_entry_video_replacements", "idx_screen_vid_repl_entry_status_updated");
        assertIndexExists(jdbc, "screen_entry_video_replacements", "idx_screen_vid_repl_supersedes");

        // Seed a valid SUPERSEDED track package with purge_after so EXPLAIN on idx_hls_track_pkg_purge matches a real row
        jdbc.update("""
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                    segment_duration_seconds, total_size_bytes, object_count, status,
                    created_at, verified_at, ready_at, superseded_at, purge_after, updated_at
                ) VALUES (?, ?, ?, 1, ?, 'VIDEO_ONLY', 'PUBLIC_HLS', 'r2-hls', 'hls-pub',
                          'hls/video/superseded-1/', 'hls/video/superseded-1/video.m3u8', ?, NULL,
                          4, 2048, 4, 'SUPERSEDED', ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID().toString(), videoAsset2Id.toString(), videoVer2Id.toString(),
                UUID.randomUUID().toString(), SHA_A, ts, ts, ts, ts, ts, ts);

        // Refresh InnoDB statistics and verify real EXPLAIN possible_keys / key selection
        jdbc.execute("ANALYZE TABLE screen_entry_subtitles, screen_entry_audio_tracks, screen_titles, media_hls_track_packages");

        assertExplainOffersIndex(
                jdbc,
                "EXPLAIN SELECT id FROM screen_entry_subtitles WHERE subtitle_media_asset_id = ?",
                "idx_screen_subtitle_media_asset",
                subAssetId.toString()
        );
        assertExplainOffersIndex(
                jdbc,
                "EXPLAIN SELECT id FROM screen_entry_audio_tracks WHERE audio_media_asset_id = ?",
                "idx_screen_audio_track_media_asset",
                audioAssetId.toString()
        );
        assertExplainOffersIndex(
                jdbc,
                "EXPLAIN SELECT id FROM screen_titles WHERE status = 'PUBLISHED' ORDER BY published_at DESC, id ASC LIMIT 20",
                "idx_screen_titles_status_published_id"
        );
        assertExplainOffersIndex(
                jdbc,
                "EXPLAIN SELECT id FROM media_hls_track_packages WHERE status = 'SUPERSEDED' AND purge_after <= ?",
                "idx_hls_track_pkg_purge",
                ts
        );
    }

    @Test
    @Order(2)
    @DisplayName("Real 2-TX InnoDB concurrency: simultaneous active replacement inserts yield exactly 1 winner and 1 unique constraint rejection with zero deadlock")
    void concurrentActiveReplacementInsertsHaveExactlyOneWinnerAndZeroDeadlocks() throws Exception {
        DataSource ds = resetAndOpenDisposableSchema();
        flywayFor(ds, null).migrate();
        JdbcTemplate jdbc = new JdbcTemplate(ds);

        Timestamp ts = Timestamp.from(T0);
        UUID titleId = UUID.randomUUID();
        UUID entryId = UUID.randomUUID();
        UUID videoAssetId = UUID.randomUUID();
        UUID videoVerId = UUID.randomUUID();
        seedAssetAndVersion(jdbc, videoAssetId, videoVerId, "VIDEO", "PRIVATE", "local-source", "ref/" + videoAssetId + "/c1.mp4", "video/mp4", "screen.local-vid:" + entryId, ts);
        jdbc.update("""
                INSERT INTO screen_titles (id, slug, title, structure, presentation, status, published_at, created_at, updated_at)
                VALUES (?, 'conc-title', 'Conc Title', 'SERIES', 'ANIMATION_3D', 'PUBLISHED', ?, ?, ?)
                """, titleId.toString(), ts, ts, ts);
        jdbc.update("""
                INSERT INTO screen_entries (id, title_id, slug, type, number, title, video_media_asset_id, duration_seconds, status, published_at, created_at, updated_at)
                VALUES (?, ?, 'conc-ep1', 'EPISODE', 1, 'Tập 1', ?, 1200, 'PUBLISHED', ?, ?, ?)
                """, entryId.toString(), titleId.toString(), videoAssetId.toString(), ts, ts, ts);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        AtomicInteger duplicateRejections = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> f1 = pool.submit(() -> runConcurrentActiveInsert(ds, entryId, videoAssetId, "conc-key-1", 1, ready, go, winners, duplicateRejections, ts));
            Future<?> f2 = pool.submit(() -> runConcurrentActiveInsert(ds, entryId, videoAssetId, "conc-key-2", 2, ready, go, winners, duplicateRejections, ts));
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            f1.get(30, TimeUnit.SECONDS);
            f2.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(winners.get()).isEqualTo(1);
        assertThat(duplicateRejections.get()).isEqualTo(1);
    }

    private static void assertIndexExists(JdbcTemplate jdbc, String tableName, String indexName) {
        List<String> indexes = jdbc.queryForList(
                "SELECT DISTINCT index_name FROM information_schema.statistics WHERE table_schema = ? AND table_name = ?",
                String.class, DISPOSABLE_DB, tableName
        );
        assertThat(indexes).as("Expected index %s on table %s", indexName, tableName).contains(indexName);
    }

    private static void assertExplainOffersIndex(JdbcTemplate jdbc, String explainSql, String expectedIndex, Object... args) {
        List<Map<String, Object>> plan = jdbc.queryForList(explainSql, args);
        assertThat(plan).isNotEmpty();
        assertThat(plan).anySatisfy(row -> {
            String possibleKeys = row.get("possible_keys") != null ? String.valueOf(row.get("possible_keys")) : "";
            String selectedKey = row.get("key") != null ? String.valueOf(row.get("key")) : "";
            assertThat(possibleKeys + "," + selectedKey)
                    .as("Expected MySQL 8 EXPLAIN for [%s] to expose/select index %s (row=%s)", explainSql, expectedIndex, row)
                    .contains(expectedIndex);
        });
    }

    private static void runConcurrentActiveInsert(
            DataSource ds, UUID entryId, UUID baseVideoId, String idemKey, long gen,
            CountDownLatch ready, CountDownLatch go, AtomicInteger winners, AtomicInteger dupRejects, Timestamp ts
    ) {
        try (Connection conn = ds.getConnection()) {
            conn.setAutoCommit(false);
            ready.countDown();
            go.await(15, TimeUnit.SECONDS);
            try (PreparedStatement ps = conn.prepareStatement("""
                    INSERT INTO screen_entry_video_replacements (
                        id, screen_entry_id, idempotency_key, request_semantic_fingerprint_sha256,
                        candidate_generation, preparation_owner_id, preparation_lease_expires_at, preparation_attempt,
                        base_live_video_media_asset_id, base_live_video_version_number,
                        candidate_video_media_asset_id, candidate_video_relative_path,
                        candidate_video_source_size_bytes, candidate_video_source_mtime_epoch_ms,
                        candidate_video_source_mtime_subms_nanos,
                        candidate_original_audio_media_asset_id, candidate_original_audio_language, candidate_original_audio_label,
                        optional_dub_status, archive_superseded_original_audio, update_duration_on_cutover,
                        packaging_job_id, status, created_at, updated_at, persistence_version
                    ) VALUES (?, ?, ?, ?, ?, 'prep-owner', ?, 1, ?, 1, ?, 'ep1-v2.mp4', 1000, 1700000000, 123456, ?, 'zh', 'Gốc', 'NONE', 1, 0, ?, 'STAGED', ?, ?, 0)
                    """)) {
                ps.setString(1, UUID.randomUUID().toString());
                ps.setString(2, entryId.toString());
                ps.setString(3, idemKey);
                ps.setString(4, SHA_A);
                ps.setLong(5, gen);
                ps.setTimestamp(6, Timestamp.from(T0.plusSeconds(120)));
                ps.setString(7, baseVideoId.toString());
                ps.setString(8, UUID.randomUUID().toString());
                ps.setString(9, UUID.randomUUID().toString());
                ps.setString(10, UUID.randomUUID().toString());
                ps.setTimestamp(11, ts);
                ps.setTimestamp(12, ts);
                ps.executeUpdate();
                conn.commit();
                winners.incrementAndGet();
            } catch (Exception ex) {
                conn.rollback();
                if (ex.getMessage() != null && (ex.getMessage().contains("Duplicate entry") || ex.getMessage().contains("uq_screen_vid_repl_one_active"))) {
                    dupRejects.incrementAndGet();
                } else {
                    throw new RuntimeException("Unexpected concurrency error: " + ex.getMessage(), ex);
                }
            }
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    private static void insertLegacyHlsPackage(
            JdbcTemplate jdbc, UUID id, UUID assetId, UUID verId, int attemptNumber,
            String basePrefix, String manifestKey, String manifestSha, Long totalSizeBytes, Integer objectCount,
            String status, Timestamp verifiedAt, Timestamp readyAt, Timestamp ts
    ) {
        jdbc.update("""
                INSERT INTO media_video_hls_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid, attempt_number,
                    storage_provider_id, storage_bucket_name, base_prefix, master_manifest_key,
                    hls_version, segment_format, segment_duration_seconds, master_manifest_sha256,
                    total_size_bytes, object_count, status, created_at, verified_at, ready_at, updated_at
                ) VALUES (?, ?, ?, 1, ?, ?, 'r2-hls', 'hls-pub', ?, ?, 7, 'FMP4', 4, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                id.toString(), assetId.toString(), verId.toString(), UUID.randomUUID().toString(), attemptNumber,
                basePrefix, manifestKey, manifestSha, totalSizeBytes, objectCount, status, ts, verifiedAt, readyAt, ts
        );
    }

    private static void insertTrackPackage(
            JdbcTemplate jdbc, UUID id, UUID assetId, UUID verId, String packageMode, String destination,
            String providerId, String bucketName, String basePrefix, String entryManifestKey,
            String manifestSha, UUID targetVideoPkgId, Long totalSizeBytes, Integer objectCount,
            String status, Timestamp verifiedAt, Timestamp readyAt, Timestamp ts
    ) {
        jdbc.update("""
                INSERT INTO media_hls_track_packages (
                    id, asset_id, source_version_id, source_version_number, package_uuid,
                    package_mode, storage_destination, storage_provider_id, storage_bucket_name,
                    base_prefix, entry_manifest_key, entry_manifest_sha256, target_video_package_id,
                    segment_duration_seconds, total_size_bytes, object_count, status,
                    created_at, verified_at, ready_at, updated_at
                ) VALUES (?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?, ?, 4, ?, ?, ?, ?, ?, ?, ?)
                """,
                id.toString(), assetId.toString(), verId.toString(), UUID.randomUUID().toString(),
                packageMode, destination, providerId, bucketName,
                basePrefix, entryManifestKey, manifestSha, targetVideoPkgId != null ? targetVideoPkgId.toString() : null,
                totalSizeBytes, objectCount, status, ts, verifiedAt, readyAt, ts
        );
    }

    private static void insertReplacementRow(
            JdbcTemplate jdbc, UUID id, UUID entryId, String idemKey, long gen,
            UUID baseVidId, UUID candVidId, UUID candOrigId, UUID candDubId, String dubStatus,
            UUID jobId, Timestamp jobCreatedAt, String status, int videoSubmsNanos, Integer dubSubmsNanos, Timestamp ts
    ) {
        boolean isStaged = "STAGED".equals(status);
        boolean isReady = "READY_FOR_CUTOVER".equals(status);
        jdbc.update("""
                INSERT INTO screen_entry_video_replacements (
                    id, screen_entry_id, idempotency_key, request_semantic_fingerprint_sha256,
                    candidate_generation, preparation_owner_id, preparation_lease_expires_at, preparation_attempt,
                    base_live_video_media_asset_id, base_live_video_version_number,
                    candidate_video_media_asset_id, candidate_video_version_number, candidate_video_relative_path,
                    candidate_video_source_size_bytes, candidate_video_source_mtime_epoch_ms,
                    candidate_video_source_mtime_subms_nanos, candidate_video_sha256,
                    candidate_original_audio_media_asset_id, candidate_original_audio_version_number,
                    candidate_original_audio_language, candidate_original_audio_label,
                    candidate_dubbed_audio_media_asset_id, candidate_dubbed_audio_version_number,
                    candidate_dubbed_audio_relative_path, candidate_dubbed_audio_source_size_bytes,
                    candidate_dubbed_audio_source_mtime_epoch_ms, candidate_dubbed_audio_source_mtime_subms_nanos,
                    candidate_dubbed_audio_sha256,
                    candidate_dubbed_audio_language, candidate_dubbed_audio_label,
                    optional_dub_status, archive_superseded_original_audio, update_duration_on_cutover,
                    packaging_job_id, packaging_job_created_at, status, created_at, updated_at, ready_at, persistence_version
                ) VALUES (?, ?, ?, ?, ?, ?, ?, 1, ?, 1, ?, ?, 'ep1-v2.mp4', 1000, 1700000000, ?, ?, ?, ?, 'zh', 'Gốc',
                          ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0, ?, ?, ?, ?, ?, ?, 0)
                """,
                id.toString(), entryId.toString(), idemKey, SHA_A, gen,
                isStaged ? "prep-owner" : null,
                isStaged ? Timestamp.from(T0.plusSeconds(120)) : null,
                baseVidId.toString(),
                candVidId.toString(), isStaged ? null : 1, videoSubmsNanos, isStaged ? null : SHA_B,
                candOrigId.toString(), isStaged ? null : 1,
                candDubId != null ? candDubId.toString() : null,
                candDubId != null && !isStaged ? 1 : null,
                candDubId != null ? "ep1-v2-vi.m4a" : null,
                candDubId != null ? 500L : null,
                candDubId != null ? 1700000001L : null,
                candDubId != null ? (dubSubmsNanos != null ? dubSubmsNanos : 0) : null,
                candDubId != null && !isStaged ? SHA_A : null,
                candDubId != null ? "vi" : null,
                candDubId != null ? "Lồng tiếng" : null,
                dubStatus,
                jobId.toString(), jobCreatedAt, status, ts, ts, isReady ? ts : null
        );
    }

    private static void seedAssetAndVersion(
            JdbcTemplate jdbc, UUID assetId, UUID verId, String mediaType, String visibility,
            String provider, String storageKey, String mimeType, String clientTag, Timestamp ts
    ) {
        jdbc.update("""
                INSERT INTO media_assets (id, media_type, status, visibility, current_version_number, client_tag, created_at, updated_at, persistence_version)
                VALUES (?, ?, 'ACTIVE', ?, 1, ?, ?, ?, 0)
                """, assetId.toString(), mediaType, visibility, clientTag, ts, ts);
        jdbc.update("""
                INSERT INTO media_asset_versions (
                    id, asset_id, version_number, storage_provider_id, storage_key,
                    content_hash, content_hash_status, mime_type, size_bytes, original_filename, created_at
                ) VALUES (?, ?, 1, ?, ?, ?, 'SERVER_COMPUTED', ?, 1024, 'sample.bin', ?)
                """, verId.toString(), assetId.toString(), provider, storageKey, SHA_A, mimeType, ts);
    }
}
