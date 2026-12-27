-- ============================================================================
-- STATUS: COMPLETED ONE-TIME V115 CUTOVER (DO NOT RE-EXECUTE)
--   The 15-row legacy retirement transition completed successfully in
--   MS08-VIDEO-LEGACY-RETIREMENT03-FINAL-CUTOVER on live Aiven.
--   Retained strictly as historical audit evidence with all fail-closed
--   safety guards intact. Do NOT re-run this procedure.
-- ============================================================================
-- MS08-VIDEO-LEGACY-RETIREMENT02-FINAL01
-- CHECKED ONE-TIME LEGACY VIDEO RETIREMENT TRANSITION (T1-T5)
-- ============================================================================
-- TRACKED LOCATION:
--   tools/db/ms08-legacy-video-retirement-transition.sql
--
-- PURPOSE:
--   Safely retire legacy Gen 2 (NULL or EXCLUSIVE_PACKAGE_PREFIX layout, and
--   non-hls/% prefixes) READY video/audio track packages, stale pre-cutover
--   staged replacements, retired Screen multipart upload sessions, and
--   RESERVED legacy key allocations BEFORE enabling the canonical Gen 3
--   immutable HLS runtime.
--
-- HARD SAFETY GUARANTEES:
--   1. NO unconditional COMMIT. All mutations execute inside stored procedure
--      `sp_ms08_legacy_video_retirement_transition` with an EXIT HANDLER for
--      SQLEXCEPTION that issues ROLLBACK, drops temporary tables, and resignals.
--   2. Exact database identity verification (`DATABASE() = p_expected_schema`).
--   3. Flyway V115 verification (`version='115'`, `success=1`, max=115, failed=0).
--   4. Writer quiescence precondition (active PENDING/LEASED jobs = 0) and
--      Screen-only ownership isolation (`non-Screen` assets on retired/local = 0).
--   5. Exact target-ID capture into 5 session TEMPORARY TABLEs with FOR UPDATE
--      locking inside the transaction (NOT aggregate counts alone).
--   6. Explicit NULL `storage_layout` handling INCLUDING legacy V2 (`hls/v/...`)
--      rows whose `storage_layout` is NULL or `EXCLUSIVE_PACKAGE_PREFIX`.
--   7. Sets `purge_after = NULL` on retired legacy SUPERSEDED packages so no
--      canonical worker or retention clearance can treat unverified legacy
--      objects as purge-eligible.
--   8. NEVER fabricates `cleanup_status = 'COMPLETED'` on `media_upload_sessions`;
--      preserves `'PENDING'` when `provider_upload_id IS NOT NULL` or
--      `cleanup_status = 'PENDING'`, otherwise `'NONE'`.
--   9. Preserves ALL business data AND all valid Gen 3
--      `SHARED_IMMUTABLE_RENDITIONS` + V2 (`hls/v/...`, `hls/a/...`) packages,
--      verifying pre-vs-post counts AND `V1..V7 = 0` BEFORE issuing `COMMIT`.
--  10. Safe dry-run mode (`p_dry_run = 1`) and idempotent repeat mode
--      (`p_allow_idempotent_zero = 1`).
--  11. Separate phase from Flyway V115 DDL. MySQL DDL implicitly commits;
--      DO NOT assume DDL and this DML share one rollback unit.
--
-- EXPECTED AIVEN BASELINE (RESUME01 live read-only inventory, total = 15 rows):
--   - video packages   (T1a): 2 (1 V1_LEGACY + 1 V2_COMPACT, both NULL layout)
--   - audio packages   (T1b): 2 (1 V1_LEGACY + 1 V2_COMPACT)
--   - replacement      (T2):  1 (READY_FOR_CUTOVER)
--   - upload sessions  (T3):  7 (1 COMPLETING + 2 ALLOCATED + 4 ABORTED/PENDING)
--   - key allocations  (T4):  3 (2 r2-movie + 1 b2 RESERVED UPLOAD_SESSION)
--
-- USAGE (execute in mysql client / JDBC during maintenance window AFTER V115):
--   1. SOURCE tools/db/ms08-legacy-video-retirement-transition.sql;
--   2. Dry-run (0 mutations, lists exact target IDs):
--      CALL sp_ms08_legacy_video_retirement_transition('kiemlai_universe', 2, 2, 1, 7, 3, 0, 1);
--   3. Checked cutover (rolls back automatically on ANY mismatch/error):
--      CALL sp_ms08_legacy_video_retirement_transition('kiemlai_universe', 2, 2, 1, 7, 3, 0, 0);
--   4. Optional idempotent repeat verification (must report 0/0/0/0/0):
--      CALL sp_ms08_legacy_video_retirement_transition('kiemlai_universe', 2, 2, 1, 7, 3, 1, 0);
--   5. Cleanup stored procedure after cutover verification:
--      DROP PROCEDURE IF EXISTS sp_ms08_legacy_video_retirement_transition;
-- ============================================================================

DROP PROCEDURE IF EXISTS sp_ms08_legacy_video_retirement_transition;

DELIMITER $$

CREATE PROCEDURE sp_ms08_legacy_video_retirement_transition(
    IN p_expected_schema VARCHAR(64),
    IN p_expected_video_pkg_count INT,
    IN p_expected_audio_pkg_count INT,
    IN p_expected_replacement_count INT,
    IN p_expected_upload_session_count INT,
    IN p_expected_key_allocation_count INT,
    IN p_allow_idempotent_zero TINYINT,
    IN p_dry_run TINYINT
)
BEGIN
    DECLARE v_actual_schema VARCHAR(64) DEFAULT NULL;
    DECLARE v_flyway_max INT DEFAULT 0;
    DECLARE v_flyway_v115_ok INT DEFAULT 0;
    DECLARE v_flyway_failed INT DEFAULT 0;
    DECLARE v_active_jobs INT DEFAULT 0;
    DECLARE v_non_screen_assets INT DEFAULT 0;

    DECLARE v_pre_titles BIGINT DEFAULT 0;
    DECLARE v_pre_entries BIGINT DEFAULT 0;
    DECLARE v_pre_pub_entries BIGINT DEFAULT 0;
    DECLARE v_pre_audio_tracks BIGINT DEFAULT 0;
    DECLARE v_pre_subtitles BIGINT DEFAULT 0;
    DECLARE v_pre_local_sources BIGINT DEFAULT 0;
    DECLARE v_pre_gen3_ready_vid BIGINT DEFAULT 0;
    DECLARE v_pre_gen3_ready_aud BIGINT DEFAULT 0;

    DECLARE v_cnt_vid INT DEFAULT 0;
    DECLARE v_cnt_aud INT DEFAULT 0;
    DECLARE v_cnt_repl INT DEFAULT 0;
    DECLARE v_cnt_sess INT DEFAULT 0;
    DECLARE v_cnt_alloc INT DEFAULT 0;

    DECLARE v_upd_vid INT DEFAULT 0;
    DECLARE v_upd_aud INT DEFAULT 0;
    DECLARE v_upd_repl INT DEFAULT 0;
    DECLARE v_upd_sess INT DEFAULT 0;
    DECLARE v_upd_alloc INT DEFAULT 0;

    DECLARE v_v1_rem_vid INT DEFAULT 0;
    DECLARE v_v2_rem_aud INT DEFAULT 0;
    DECLARE v_v3_rem_repl INT DEFAULT 0;
    DECLARE v_v4_rem_sess INT DEFAULT 0;
    DECLARE v_v5_fab_completed INT DEFAULT 0;
    DECLARE v_v6_rem_alloc INT DEFAULT 0;
    DECLARE v_v7_purge_eligible_legacy INT DEFAULT 0;

    DECLARE v_post_titles BIGINT DEFAULT 0;
    DECLARE v_post_entries BIGINT DEFAULT 0;
    DECLARE v_post_pub_entries BIGINT DEFAULT 0;
    DECLARE v_post_audio_tracks BIGINT DEFAULT 0;
    DECLARE v_post_subtitles BIGINT DEFAULT 0;
    DECLARE v_post_local_sources BIGINT DEFAULT 0;
    DECLARE v_post_gen3_ready_vid BIGINT DEFAULT 0;
    DECLARE v_post_gen3_ready_aud BIGINT DEFAULT 0;

    DECLARE v_exact_match TINYINT DEFAULT 0;
    DECLARE v_idemp_zero TINYINT DEFAULT 0;
    DECLARE v_err_msg VARCHAR(255) DEFAULT '';

    DECLARE EXIT HANDLER FOR SQLEXCEPTION
    BEGIN
        ROLLBACK;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_video_pkgs;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_audio_pkgs;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_replacements;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_upload_sessions;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_key_allocations;
        RESIGNAL;
    END;

    -- ------------------------------------------------------------------------
    -- 1. PRECONDITIONS (fail closed before opening mutation transaction)
    -- ------------------------------------------------------------------------
    SET v_actual_schema = DATABASE();
    IF p_expected_schema IS NULL OR p_expected_schema = '' OR v_actual_schema IS NULL OR v_actual_schema <> p_expected_schema THEN
        SET v_err_msg = CONCAT('MS08_RET02_ABORT: schema mismatch expected=', COALESCE(p_expected_schema, 'NULL'), ' actual=', COALESCE(v_actual_schema, 'NULL'));
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = v_err_msg;
    END IF;

    SELECT
        COALESCE(MAX(CAST(version AS UNSIGNED)), 0),
        COALESCE(SUM(CASE WHEN version = '115' AND success = 1 THEN 1 ELSE 0 END), 0),
        COALESCE(SUM(CASE WHEN success = 0 THEN 1 ELSE 0 END), 0)
    INTO v_flyway_max, v_flyway_v115_ok, v_flyway_failed
    FROM flyway_schema_history
    WHERE version REGEXP '^[0-9]+$';

    IF v_flyway_failed <> 0 OR v_flyway_v115_ok <> 1 OR v_flyway_max <> 115 THEN
        SET v_err_msg = CONCAT('MS08_RET02_ABORT: Flyway V115 gate failed max=', v_flyway_max, ' v115_ok=', v_flyway_v115_ok, ' failed=', v_flyway_failed);
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = v_err_msg;
    END IF;

    SELECT COUNT(*)
    INTO v_active_jobs
    FROM media_video_packaging_jobs
    WHERE status IN ('PENDING', 'LEASED');

    IF v_active_jobs <> 0 THEN
        SET v_err_msg = CONCAT('MS08_RET02_ABORT: writer quiescence violated, active_packaging_jobs=', v_active_jobs);
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = v_err_msg;
    END IF;

    -- P2: Strict Screen-only ownership isolation on retired/local providers.
    -- Recognizes Screen references, 'screen.%' tags, and historical Screen multipart
    -- upload-session registrations (NULL-safe correlated NOT EXISTS), while rejecting
    -- any cross-module reference so historical Screen ownership cannot conceal non-Screen usage.
    SELECT COUNT(DISTINCT a.id)
    INTO v_non_screen_assets
    FROM media_assets a
    JOIN media_asset_versions v ON v.asset_id = a.id
    WHERE v.storage_provider_id IN ('r2-movie', 'b2', 'local-source')
      AND (
          (
              NOT EXISTS (SELECT 1 FROM screen_entries se WHERE se.video_media_asset_id = a.id)
              AND NOT EXISTS (SELECT 1 FROM screen_entry_audio_tracks seat WHERE seat.audio_media_asset_id = a.id)
              AND NOT EXISTS (
                  SELECT 1 FROM screen_entry_video_replacements sevr
                  WHERE sevr.candidate_video_media_asset_id = a.id
                     OR sevr.candidate_original_audio_media_asset_id = a.id
                     OR sevr.candidate_dubbed_audio_media_asset_id = a.id
              )
              AND NOT EXISTS (
                  SELECT 1 FROM media_upload_sessions s
                  WHERE s.registered_asset_id = a.id
                    AND LOWER(s.consumer_context) = 'screen'
                    AND UPPER(s.target_entity_type) = 'SCREEN_ENTRY'
              )
              AND (a.client_tag IS NULL OR a.client_tag NOT LIKE 'screen.%')
          )
          OR EXISTS (
              SELECT 1 FROM media_upload_sessions s_other
              WHERE s_other.registered_asset_id = a.id
                AND (
                    LOWER(s_other.consumer_context) <> 'screen'
                    OR UPPER(s_other.target_entity_type) <> 'SCREEN_ENTRY'
                )
          )
          OR EXISTS (SELECT 1 FROM homepage_revision_asset_refs hrar WHERE hrar.media_asset_id = a.id)
          OR EXISTS (SELECT 1 FROM homepage_media_rights hmr WHERE hmr.media_asset_id = a.id)
          OR EXISTS (SELECT 1 FROM homepage_media_version_rights hmvr WHERE hmvr.media_asset_id = a.id)
          OR EXISTS (SELECT 1 FROM novel_profile np WHERE np.cover_media_asset_id COLLATE utf8mb4_unicode_ci = a.id)
          OR EXISTS (SELECT 1 FROM novel_chapter_narration_audio ncna WHERE ncna.media_asset_id = a.id)
          OR EXISTS (SELECT 1 FROM novel_narration_media_cleanup_tasks nnmct WHERE nnmct.media_asset_id = a.id)
          OR EXISTS (SELECT 1 FROM novel_chapter_narration_playback_artifacts ncnpa WHERE ncnpa.media_asset_id = a.id)
          OR EXISTS (SELECT 1 FROM wiki_images wi WHERE wi.media_asset_id COLLATE utf8mb4_unicode_ci = a.id)
          OR EXISTS (SELECT 1 FROM wiki_articles wa WHERE wa.cover_media_asset_id COLLATE utf8mb4_unicode_ci = a.id)
          OR EXISTS (SELECT 1 FROM wiki_cover_orphans wco WHERE wco.media_asset_id = a.id)
          OR EXISTS (SELECT 1 FROM identity_users iu WHERE iu.avatar_media_asset_id COLLATE utf8mb4_unicode_ci = a.id)
          OR EXISTS (SELECT 1 FROM community_posts cp WHERE cp.image_media_asset_id = a.id)
          OR EXISTS (SELECT 1 FROM interaction_reports ir WHERE ir.evidence_media_asset_id = a.id)
      );

    IF v_non_screen_assets <> 0 THEN
        SET v_err_msg = CONCAT('MS08_RET02_ABORT: non-Screen assets on retired/local providers count=', v_non_screen_assets);
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = v_err_msg;
    END IF;

    -- ------------------------------------------------------------------------
    -- 2. CREATE TARGET-ID TEMPORARY TABLES (before START TRANSACTION)
    -- ------------------------------------------------------------------------
    DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_video_pkgs;
    DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_audio_pkgs;
    DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_replacements;
    DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_upload_sessions;
    DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_key_allocations;

    CREATE TEMPORARY TABLE tmp_ret02_target_video_pkgs (id CHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci PRIMARY KEY) ENGINE=InnoDB;
    CREATE TEMPORARY TABLE tmp_ret02_target_audio_pkgs (id CHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci PRIMARY KEY) ENGINE=InnoDB;
    CREATE TEMPORARY TABLE tmp_ret02_target_replacements (id CHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci PRIMARY KEY) ENGINE=InnoDB;
    CREATE TEMPORARY TABLE tmp_ret02_target_upload_sessions (id CHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci PRIMARY KEY) ENGINE=InnoDB;
    CREATE TEMPORARY TABLE tmp_ret02_target_key_allocations (id CHAR(36) CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci PRIMARY KEY) ENGINE=InnoDB;

    -- ------------------------------------------------------------------------
    -- 3. SINGLE ATOMIC CHECKED TRANSACTION
    -- ------------------------------------------------------------------------
    START TRANSACTION;

    -- Capture pre-transition preservation baselines inside the transaction
    SELECT COUNT(*) INTO v_pre_titles FROM screen_titles;
    SELECT COUNT(*) INTO v_pre_entries FROM screen_entries;
    SELECT COUNT(*) INTO v_pre_pub_entries FROM screen_entries WHERE status = 'PUBLISHED';
    SELECT COUNT(*) INTO v_pre_audio_tracks FROM screen_entry_audio_tracks;
    SELECT COUNT(*) INTO v_pre_subtitles FROM screen_entry_subtitles;
    SELECT COUNT(*) INTO v_pre_local_sources
    FROM media_assets a
    JOIN media_asset_versions v
      ON v.asset_id = a.id AND v.version_number = a.current_version_number
    WHERE v.storage_provider_id = 'local-source' AND a.status = 'ACTIVE';

    SELECT COUNT(*) INTO v_pre_gen3_ready_vid
    FROM media_hls_track_packages
    WHERE status = 'READY'
      AND package_mode = 'VIDEO_ONLY'
      AND storage_layout = 'SHARED_IMMUTABLE_RENDITIONS'
      AND base_prefix LIKE 'hls/v/%';

    SELECT COUNT(*) INTO v_pre_gen3_ready_aud
    FROM media_hls_track_packages a
    JOIN media_hls_track_packages v ON v.id = a.target_video_package_id
    WHERE a.status = 'READY'
      AND a.package_mode = 'AUDIO_ONLY'
      AND a.base_prefix LIKE 'hls/a/%'
      AND v.status = 'READY'
      AND v.package_mode = 'VIDEO_ONLY'
      AND v.storage_layout = 'SHARED_IMMUTABLE_RENDITIONS'
      AND v.base_prefix LIKE 'hls/v/%';

    -- Lock & record exact target IDs (FOR UPDATE prevents concurrent state drift)
    -- T1a targets: READY VIDEO_ONLY with NULL layout (incl. legacy V2!), EXCLUSIVE_PACKAGE_PREFIX, or non-hls/% prefix
    INSERT INTO tmp_ret02_target_video_pkgs (id)
    SELECT id
    FROM media_hls_track_packages
    WHERE status = 'READY'
      AND package_mode = 'VIDEO_ONLY'
      AND (
          storage_layout IS NULL
          OR storage_layout = 'EXCLUSIVE_PACKAGE_PREFIX'
          OR base_prefix NOT LIKE 'hls/%'
      )
    ORDER BY id ASC
    FOR UPDATE;

    -- T1b targets: READY AUDIO_ONLY with non-hls/% prefix, NULL target_video_package_id, or targeting a legacy video package
    INSERT INTO tmp_ret02_target_audio_pkgs (id)
    SELECT a.id
    FROM media_hls_track_packages a
    WHERE a.status = 'READY'
      AND a.package_mode = 'AUDIO_ONLY'
      AND (
          a.base_prefix NOT LIKE 'hls/%'
          OR a.target_video_package_id IS NULL
          OR EXISTS (
              SELECT 1 FROM tmp_ret02_target_video_pkgs tv
              WHERE tv.id = a.target_video_package_id
          )
          OR EXISTS (
              SELECT 1 FROM media_hls_track_packages v
              WHERE v.id = a.target_video_package_id
                AND v.package_mode = 'VIDEO_ONLY'
                AND (
                    v.storage_layout IS NULL
                    OR v.storage_layout = 'EXCLUSIVE_PACKAGE_PREFIX'
                    OR v.base_prefix NOT LIKE 'hls/%'
                )
          )
      )
    ORDER BY a.id ASC
    FOR UPDATE;

    -- T2 targets: active staged replacements lacking a READY Gen 3 immutable V2 candidate video package
    INSERT INTO tmp_ret02_target_replacements (id)
    SELECT r.id
    FROM screen_entry_video_replacements r
    WHERE r.status IN ('STAGED', 'PACKAGING', 'READY_FOR_CUTOVER')
      AND NOT EXISTS (
          SELECT 1
          FROM media_hls_track_packages p
          WHERE p.asset_id = r.candidate_video_media_asset_id
            AND p.package_mode = 'VIDEO_ONLY'
            AND p.status = 'READY'
            AND p.storage_layout = 'SHARED_IMMUTABLE_RENDITIONS'
            AND p.base_prefix LIKE 'hls/v/%'
      )
    ORDER BY r.id ASC
    FOR UPDATE;

    -- T3 targets: retired Screen multipart upload sessions on b2 / r2-movie (case-normalized ownership predicate)
    INSERT INTO tmp_ret02_target_upload_sessions (id)
    SELECT id
    FROM media_upload_sessions
    WHERE LOWER(consumer_context) = 'screen'
      AND UPPER(target_entity_type) = 'SCREEN_ENTRY'
      AND media_type = 'VIDEO'
      AND storage_provider_id IN ('b2', 'r2-movie')
      AND status IN ('ALLOCATED', 'INITIATED', 'COMPLETING', 'EXPIRED', 'FAILED', 'ABORTED')
      AND (
          status <> 'ABORTED'
          OR cleanup_error_detail IS NULL
          OR cleanup_error_detail NOT LIKE 'RETIRED_UPLOAD_WORKFLOW%'
      )
    ORDER BY id ASC
    FOR UPDATE;

    -- T4 targets: RESERVED Screen UPLOAD_SESSION storage key allocations on b2 / r2-movie
    INSERT INTO tmp_ret02_target_key_allocations (id)
    SELECT k.id
    FROM media_storage_key_allocations k
    WHERE k.allocation_status = 'RESERVED'
      AND k.allocated_by_type = 'UPLOAD_SESSION'
      AND k.storage_provider_id IN ('b2', 'r2-movie')
      AND EXISTS (
          SELECT 1
          FROM media_upload_sessions s
          WHERE s.storage_allocation_id = k.id
            AND LOWER(s.consumer_context) = 'screen'
            AND UPPER(s.target_entity_type) = 'SCREEN_ENTRY'
            AND s.media_type = 'VIDEO'
      )
    ORDER BY k.id ASC
    FOR UPDATE;

    SELECT COUNT(*) INTO v_cnt_vid FROM tmp_ret02_target_video_pkgs;
    SELECT COUNT(*) INTO v_cnt_aud FROM tmp_ret02_target_audio_pkgs;
    SELECT COUNT(*) INTO v_cnt_repl FROM tmp_ret02_target_replacements;
    SELECT COUNT(*) INTO v_cnt_sess FROM tmp_ret02_target_upload_sessions;
    SELECT COUNT(*) INTO v_cnt_alloc FROM tmp_ret02_target_key_allocations;

    -- Dry-run mode outputs exact target IDs and rolls back with zero mutations
    IF p_dry_run = 1 THEN
        SELECT 'T1a_VIDEO_PKG' AS target_bucket, p.id AS target_id, p.status AS current_status, COALESCE(p.storage_layout, 'NULL') AS detail
        FROM tmp_ret02_target_video_pkgs t JOIN media_hls_track_packages p ON p.id = t.id
        UNION ALL
        SELECT 'T1b_AUDIO_PKG', p.id, p.status, COALESCE(p.storage_layout, 'NULL')
        FROM tmp_ret02_target_audio_pkgs t JOIN media_hls_track_packages p ON p.id = t.id
        UNION ALL
        SELECT 'T2_REPLACEMENT', r.id, r.status, COALESCE(r.candidate_video_relative_path, '')
        FROM tmp_ret02_target_replacements t JOIN screen_entry_video_replacements r ON r.id = t.id
        UNION ALL
        SELECT 'T3_UPLOAD_SESSION', s.id, s.status, CONCAT(s.storage_provider_id, ':', s.cleanup_status)
        FROM tmp_ret02_target_upload_sessions t JOIN media_upload_sessions s ON s.id = t.id
        UNION ALL
        SELECT 'T4_KEY_ALLOCATION', k.id, k.allocation_status, k.storage_provider_id
        FROM tmp_ret02_target_key_allocations t JOIN media_storage_key_allocations k ON k.id = t.id
        ORDER BY target_bucket, target_id;

        ROLLBACK;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_video_pkgs;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_audio_pkgs;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_replacements;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_upload_sessions;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_key_allocations;
    ELSE
        SET v_exact_match = (
            v_cnt_vid = p_expected_video_pkg_count
            AND v_cnt_aud = p_expected_audio_pkg_count
            AND v_cnt_repl = p_expected_replacement_count
            AND v_cnt_sess = p_expected_upload_session_count
            AND v_cnt_alloc = p_expected_key_allocation_count
        );
        SET v_idemp_zero = (
            p_allow_idempotent_zero = 1
            AND v_cnt_vid = 0
            AND v_cnt_aud = 0
            AND v_cnt_repl = 0
            AND v_cnt_sess = 0
            AND v_cnt_alloc = 0
        );

        IF NOT (v_exact_match OR v_idemp_zero) THEN
            SET v_err_msg = CONCAT(
                'MS08_RET02_ABORT: target count mismatch actual=(',
                v_cnt_vid, ',', v_cnt_aud, ',', v_cnt_repl, ',', v_cnt_sess, ',', v_cnt_alloc,
                ') expected=(',
                p_expected_video_pkg_count, ',', p_expected_audio_pkg_count, ',',
                p_expected_replacement_count, ',', p_expected_upload_session_count, ',',
                p_expected_key_allocation_count, ')'
            );
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = v_err_msg;
        END IF;

        -- T1a: Supersede legacy VIDEO_ONLY packages with purge_after = NULL (no accidental purge!)
        UPDATE media_hls_track_packages p
        JOIN tmp_ret02_target_video_pkgs t ON t.id = p.id
        SET p.status = 'SUPERSEDED',
            p.superseded_at = COALESCE(p.superseded_at, UTC_TIMESTAMP(6)),
            p.purge_after = NULL,
            p.failure_reason = COALESCE(p.failure_reason, 'RETIRED_LEGACY_EXCLUSIVE_PREFIX_LAYOUT'),
            p.updated_at = UTC_TIMESTAMP(6),
            p.persistence_version = p.persistence_version + 1;
        SET v_upd_vid = ROW_COUNT();

        -- T1b: Supersede legacy AUDIO_ONLY packages with purge_after = NULL (no accidental purge!)
        UPDATE media_hls_track_packages a
        JOIN tmp_ret02_target_audio_pkgs t ON t.id = a.id
        SET a.status = 'SUPERSEDED',
            a.superseded_at = COALESCE(a.superseded_at, UTC_TIMESTAMP(6)),
            a.purge_after = NULL,
            a.failure_reason = COALESCE(a.failure_reason, 'RETIRED_LEGACY_TARGET_VIDEO_LAYOUT'),
            a.updated_at = UTC_TIMESTAMP(6),
            a.persistence_version = a.persistence_version + 1;
        SET v_upd_aud = ROW_COUNT();

        -- T2: Cancel stale active staged replacements lacking a READY Gen 3 V2 video package
        UPDATE screen_entry_video_replacements r
        JOIN tmp_ret02_target_replacements t ON t.id = r.id
        SET r.status = 'CANCELLED',
            r.preparation_owner_id = NULL,
            r.preparation_lease_expires_at = NULL,
            r.cancelled_by_principal_id = 'SYSTEM_LEGACY_RETIREMENT',
            r.cancelled_at = COALESCE(r.cancelled_at, UTC_TIMESTAMP(6)),
            r.failure_code = 'RETIRED_LEGACY_DELIVERY_LAYOUT',
            r.failure_reason = 'Cancelled during MS08 legacy video pipeline retirement; re-initiate via canonical immutable HLS.',
            r.updated_at = UTC_TIMESTAMP(6),
            r.persistence_version = r.persistence_version + 1;
        SET v_upd_repl = ROW_COUNT();

        -- T3: Honestly close retired Screen multipart upload sessions (NEVER fabricate COMPLETED)
        UPDATE media_upload_sessions s
        JOIN tmp_ret02_target_upload_sessions t ON t.id = s.id
        SET s.status = 'ABORTED',
            s.lease_owner = NULL,
            s.lease_expires_at = NULL,
            s.cleanup_status = CASE
                WHEN s.provider_upload_id IS NOT NULL OR s.cleanup_status = 'PENDING' THEN 'PENDING'
                ELSE 'NONE'
            END,
            s.cleanup_error_detail = CASE
                WHEN s.provider_upload_id IS NOT NULL OR s.cleanup_status = 'PENDING'
                    THEN 'RETIRED_UPLOAD_WORKFLOW_PENDING_AUTHORIZED_CLOUD_CLEANUP'
                ELSE 'RETIRED_UPLOAD_WORKFLOW_NO_REMOTE_UPLOAD_INITIATED'
            END,
            s.updated_at = UTC_TIMESTAMP(6),
            s.persistence_version = s.persistence_version + 1;
        SET v_upd_sess = ROW_COUNT();

        -- T4: Tombstone retired RESERVED Screen upload-session storage key allocations
        UPDATE media_storage_key_allocations k
        JOIN tmp_ret02_target_key_allocations t ON t.id = k.id
        SET k.allocation_status = 'TOMBSTONE',
            k.updated_at = UTC_TIMESTAMP(6),
            k.persistence_version = k.persistence_version + 1;
        SET v_upd_alloc = ROW_COUNT();

        -- --------------------------------------------------------------------
        -- 4. PRE-COMMIT VERIFICATION GATE (INSIDE OPEN TRANSACTION)
        -- --------------------------------------------------------------------
        IF v_upd_vid <> v_cnt_vid
            OR v_upd_aud <> v_cnt_aud
            OR v_upd_repl <> v_cnt_repl
            OR v_upd_sess <> v_cnt_sess
            OR v_upd_alloc <> v_cnt_alloc THEN
            SET v_err_msg = CONCAT(
                'MS08_RET02_ABORT: updated row count mismatch updated=(',
                v_upd_vid, ',', v_upd_aud, ',', v_upd_repl, ',', v_upd_sess, ',', v_upd_alloc,
                ') captured=(',
                v_cnt_vid, ',', v_cnt_aud, ',', v_cnt_repl, ',', v_cnt_sess, ',', v_cnt_alloc, ')'
            );
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = v_err_msg;
        END IF;

        -- V1..V7 post-transition defect checks (all MUST equal 0)
        SELECT COUNT(*) INTO v_v1_rem_vid
        FROM media_hls_track_packages
        WHERE status = 'READY'
          AND package_mode = 'VIDEO_ONLY'
          AND (storage_layout IS NULL OR storage_layout = 'EXCLUSIVE_PACKAGE_PREFIX' OR base_prefix NOT LIKE 'hls/%');

        SELECT COUNT(*) INTO v_v2_rem_aud
        FROM media_hls_track_packages a
        WHERE a.status = 'READY'
          AND a.package_mode = 'AUDIO_ONLY'
          AND (
              a.base_prefix NOT LIKE 'hls/%'
              OR a.target_video_package_id IS NULL
              OR EXISTS (
                  SELECT 1 FROM media_hls_track_packages v
                  WHERE v.id = a.target_video_package_id
                    AND v.package_mode = 'VIDEO_ONLY'
                    AND (v.storage_layout IS NULL OR v.storage_layout = 'EXCLUSIVE_PACKAGE_PREFIX' OR v.base_prefix NOT LIKE 'hls/%')
              )
          );

        SELECT COUNT(*) INTO v_v3_rem_repl
        FROM screen_entry_video_replacements r
        WHERE r.status IN ('STAGED', 'PACKAGING', 'READY_FOR_CUTOVER')
          AND NOT EXISTS (
              SELECT 1 FROM media_hls_track_packages p
              WHERE p.asset_id = r.candidate_video_media_asset_id
                AND p.package_mode = 'VIDEO_ONLY'
                AND p.status = 'READY'
                AND p.storage_layout = 'SHARED_IMMUTABLE_RENDITIONS'
                AND p.base_prefix LIKE 'hls/v/%'
          );

        SELECT COUNT(*) INTO v_v4_rem_sess
        FROM media_upload_sessions
        WHERE LOWER(consumer_context) = 'screen'
          AND UPPER(target_entity_type) = 'SCREEN_ENTRY'
          AND media_type = 'VIDEO'
          AND storage_provider_id IN ('b2', 'r2-movie')
          AND status IN ('ALLOCATED', 'INITIATED', 'COMPLETING', 'EXPIRED', 'FAILED');

        SELECT COUNT(*) INTO v_v5_fab_completed
        FROM media_upload_sessions
        WHERE LOWER(consumer_context) = 'screen'
          AND UPPER(target_entity_type) = 'SCREEN_ENTRY'
          AND cleanup_error_detail LIKE 'RETIRED_UPLOAD_WORKFLOW%'
          AND cleanup_status = 'COMPLETED';

        SELECT COUNT(*) INTO v_v6_rem_alloc
        FROM media_storage_key_allocations k
        WHERE k.allocation_status = 'RESERVED'
          AND k.allocated_by_type = 'UPLOAD_SESSION'
          AND k.storage_provider_id IN ('b2', 'r2-movie')
          AND EXISTS (
              SELECT 1 FROM media_upload_sessions s
              WHERE s.storage_allocation_id = k.id
                AND LOWER(s.consumer_context) = 'screen'
                AND UPPER(s.target_entity_type) = 'SCREEN_ENTRY'
                AND s.media_type = 'VIDEO'
          );

        SELECT COUNT(*) INTO v_v7_purge_eligible_legacy
        FROM media_hls_track_packages p
        WHERE p.id IN (SELECT id FROM tmp_ret02_target_video_pkgs UNION ALL SELECT id FROM tmp_ret02_target_audio_pkgs)
          AND p.purge_after IS NOT NULL;

        IF v_v1_rem_vid <> 0 OR v_v2_rem_aud <> 0 OR v_v3_rem_repl <> 0
            OR v_v4_rem_sess <> 0 OR v_v5_fab_completed <> 0 OR v_v6_rem_alloc <> 0
            OR v_v7_purge_eligible_legacy <> 0 THEN
            SET v_err_msg = CONCAT(
                'MS08_RET02_ABORT: post-validation failed V1..V7=(',
                v_v1_rem_vid, ',', v_v2_rem_aud, ',', v_v3_rem_repl, ',',
                v_v4_rem_sess, ',', v_v5_fab_completed, ',', v_v6_rem_alloc, ',',
                v_v7_purge_eligible_legacy, ')'
            );
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = v_err_msg;
        END IF;

        -- Business data and valid Gen 3 package preservation check
        SELECT COUNT(*) INTO v_post_titles FROM screen_titles;
        SELECT COUNT(*) INTO v_post_entries FROM screen_entries;
        SELECT COUNT(*) INTO v_post_pub_entries FROM screen_entries WHERE status = 'PUBLISHED';
        SELECT COUNT(*) INTO v_post_audio_tracks FROM screen_entry_audio_tracks;
        SELECT COUNT(*) INTO v_post_subtitles FROM screen_entry_subtitles;
        SELECT COUNT(*) INTO v_post_local_sources
        FROM media_assets a
        JOIN media_asset_versions v
          ON v.asset_id = a.id AND v.version_number = a.current_version_number
        WHERE v.storage_provider_id = 'local-source' AND a.status = 'ACTIVE';

        SELECT COUNT(*) INTO v_post_gen3_ready_vid
        FROM media_hls_track_packages
        WHERE status = 'READY'
          AND package_mode = 'VIDEO_ONLY'
          AND storage_layout = 'SHARED_IMMUTABLE_RENDITIONS'
          AND base_prefix LIKE 'hls/v/%';

        SELECT COUNT(*) INTO v_post_gen3_ready_aud
        FROM media_hls_track_packages a
        JOIN media_hls_track_packages v ON v.id = a.target_video_package_id
        WHERE a.status = 'READY'
          AND a.package_mode = 'AUDIO_ONLY'
          AND a.base_prefix LIKE 'hls/a/%'
          AND v.status = 'READY'
          AND v.package_mode = 'VIDEO_ONLY'
          AND v.storage_layout = 'SHARED_IMMUTABLE_RENDITIONS'
          AND v.base_prefix LIKE 'hls/v/%';

        IF v_post_titles <> v_pre_titles
            OR v_post_entries <> v_pre_entries
            OR v_post_pub_entries <> v_pre_pub_entries
            OR v_post_audio_tracks <> v_pre_audio_tracks
            OR v_post_subtitles <> v_pre_subtitles
            OR v_post_local_sources <> v_pre_local_sources
            OR v_post_gen3_ready_vid <> v_pre_gen3_ready_vid
            OR v_post_gen3_ready_aud <> v_pre_gen3_ready_aud THEN
            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'MS08_RET02_ABORT: business data or valid Gen 3 package preservation check failed';
        END IF;

        COMMIT;

        SELECT
            v_actual_schema AS committed_schema,
            v_upd_vid AS video_pkgs_superseded,
            v_upd_aud AS audio_pkgs_superseded,
            v_upd_repl AS replacements_cancelled,
            v_upd_sess AS upload_sessions_aborted,
            v_upd_alloc AS key_allocations_tombstoned,
            (v_upd_vid + v_upd_aud + v_upd_repl + v_upd_sess + v_upd_alloc) AS total_rows_updated,
            v_post_titles AS preserved_titles,
            v_post_entries AS preserved_entries,
            v_post_pub_entries AS preserved_published_entries,
            v_post_audio_tracks AS preserved_audio_tracks,
            v_post_subtitles AS preserved_subtitles,
            v_post_local_sources AS preserved_local_sources,
            v_post_gen3_ready_vid AS preserved_gen3_video_pkgs,
            v_post_gen3_ready_aud AS preserved_gen3_audio_pkgs,
            UTC_TIMESTAMP(6) AS committed_utc;

        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_video_pkgs;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_audio_pkgs;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_replacements;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_upload_sessions;
        DROP TEMPORARY TABLE IF EXISTS tmp_ret02_target_key_allocations;
    END IF;
END$$

DELIMITER ;
