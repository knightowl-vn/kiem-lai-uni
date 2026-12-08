-- ============================================================================
-- V106__create_screen_staged_video_replacements_and_hardening.sql
-- ============================================================================
-- MS08 CP04-B — Approved V106 Schema:
--   1. Mandatory Database Hardening (IDX-01, AUD-33, mode-accurate SQL-01).
--   2. Explicit nullable audio provenance on screen_entry_audio_tracks (KL-05).
--   3. Screen-owned staged published video replacement aggregate
--      (screen_entry_video_replacements) with preallocated candidate &
--      packaging job identities, durable preparation lease, binary
--      case-sensitive idempotency, and 3VL-safe CHECK invariants (KL-01/03/B4).
--
-- Hard Safety Invariants:
--   - V1..V105 remain strictly untouched.
--   - Zero DROP TABLE / TRUNCATE / destructive data mutation.
--   - V100 `media_hls_revocation_outbox` is EXPLICITLY RETAINED.
--   - Zero cross-module foreign keys to Media tables.
--   - Historical audio provenance remains NULL (zero speculative backfill).
-- ============================================================================

-- ----------------------------------------------------------------------------
-- 1A. IDX-01: Leading secondary indexes for MediaAsset reference checks,
-- worker audio-target locking, and AUD-26 subtitle delivery authorization.
-- ----------------------------------------------------------------------------
CREATE INDEX idx_screen_audio_track_media_asset
    ON screen_entry_audio_tracks (audio_media_asset_id);

CREATE INDEX idx_screen_subtitle_media_asset
    ON screen_entry_subtitles (subtitle_media_asset_id);

-- ----------------------------------------------------------------------------
-- 1B. AUD-33: Public Screen catalog ordering & future track-package purge
-- readiness index (purge execution remains disabled).
-- ----------------------------------------------------------------------------
CREATE INDEX idx_screen_titles_status_published_id
    ON screen_titles (status, published_at DESC, id);

CREATE INDEX idx_hls_track_pkg_purge
    ON media_hls_track_packages (status, purge_after);

-- ----------------------------------------------------------------------------
-- 1C. SQL-01: Tighten READY evidence CHECK constraints against MySQL 3VL
-- NULL/UNKNOWN bypass with mode-accurate object_count thresholds:
--   - media_video_hls_packages (legacy combined): object_count >= 4
--   - media_hls_track_packages VIDEO_ONLY:        object_count >= 4
--   - media_hls_track_packages AUDIO_ONLY:        object_count >= 3
-- Each DROP CHECK + ADD CONSTRAINT runs in a single ALTER TABLE statement.
-- ----------------------------------------------------------------------------
ALTER TABLE media_video_hls_packages
    DROP CHECK chk_hls_pkg_ready_evidence,
    ADD CONSTRAINT chk_hls_pkg_ready_evidence_v106
        CHECK (
            status != 'READY'
            OR (
                verified_at IS NOT NULL
                AND ready_at IS NOT NULL
                AND master_manifest_sha256 IS NOT NULL
                AND total_size_bytes IS NOT NULL
                AND total_size_bytes > 0
                AND object_count IS NOT NULL
                AND object_count >= 4
            )
        );

ALTER TABLE media_hls_track_packages
    DROP CHECK chk_hls_track_pkg_ready_evidence,
    ADD CONSTRAINT chk_hls_track_pkg_ready_evidence_v106
        CHECK (
            status != 'READY'
            OR (
                verified_at IS NOT NULL
                AND ready_at IS NOT NULL
                AND entry_manifest_sha256 IS NOT NULL
                AND total_size_bytes IS NOT NULL
                AND total_size_bytes > 0
                AND object_count IS NOT NULL
                AND package_mode IS NOT NULL
                AND (
                    (package_mode = 'VIDEO_ONLY' AND object_count >= 4)
                    OR (package_mode = 'AUDIO_ONLY' AND object_count >= 3)
                )
            )
        );

-- ----------------------------------------------------------------------------
-- 2. KL-05: Explicit nullable audio provenance on screen_entry_audio_tracks.
-- Legacy rows remain NULL (unknown provenance — zero speculative backfill).
-- Every branch guards nullable columns explicitly against MySQL 8 3VL UNKNOWN.
-- ----------------------------------------------------------------------------
ALTER TABLE screen_entry_audio_tracks
    ADD COLUMN source_origin VARCHAR(30) NULL AFTER track_kind,
    ADD COLUMN derived_from_video_media_asset_id CHAR(36) NULL AFTER source_origin,
    ADD COLUMN derived_from_video_version_number INT NULL AFTER derived_from_video_media_asset_id,
    ADD CONSTRAINT chk_screen_audio_track_provenance_v106
        CHECK (
            (
                source_origin IS NULL
                AND derived_from_video_media_asset_id IS NULL
                AND derived_from_video_version_number IS NULL
            )
            OR (
                source_origin IS NOT NULL
                AND source_origin = 'EMBEDDED_VIDEO_EXTRACTION'
                AND derived_from_video_media_asset_id IS NOT NULL
                AND derived_from_video_version_number IS NOT NULL
                AND derived_from_video_version_number >= 1
            )
            OR (
                source_origin IS NOT NULL
                AND source_origin IN ('STANDALONE_LOCAL', 'CLOUD_UPLOAD')
                AND derived_from_video_media_asset_id IS NULL
                AND derived_from_video_version_number IS NULL
            )
        );

CREATE INDEX idx_screen_audio_track_derived_video
    ON screen_entry_audio_tracks (derived_from_video_media_asset_id);

-- ----------------------------------------------------------------------------
-- 3. KL-01 / KL-03 / B4: Screen-owned staged published video replacements.
-- Zero cross-module foreign keys to Media tables.
-- ----------------------------------------------------------------------------
CREATE TABLE screen_entry_video_replacements (
    id CHAR(36) NOT NULL,
    screen_entry_id CHAR(36) NOT NULL,

    -- Durable per-entry request idempotency (case-sensitive binary collation)
    idempotency_key VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,

    -- Canonical SHA-256 of caller request semantics ONLY (excludes base_live_video
    -- so equivalent retries after CUTOVER_COMMITTED converge cleanly)
    request_semantic_fingerprint_sha256 CHAR(64) NOT NULL,

    -- Immutable retry lineage & monotonic fencing generation
    supersedes_replacement_id CHAR(36) NULL,
    candidate_generation BIGINT NOT NULL DEFAULT 1,

    -- Durable preparation ownership lease (exclusive STAGED execution owner)
    preparation_owner_id VARCHAR(100) NULL,
    preparation_lease_expires_at DATETIME(6) NULL,
    preparation_attempt BIGINT NOT NULL DEFAULT 1,

    -- Fenced live base video identity captured at TX1 reservation
    base_live_video_media_asset_id CHAR(36) NOT NULL,
    base_live_video_version_number INT NOT NULL,

    -- Preallocated candidate video identity (1:1 immutable mapping across all states;
    -- version_number is NULL in STAGED until bound in TX2)
    candidate_video_media_asset_id CHAR(36) NOT NULL,
    candidate_video_version_number INT NULL,
    candidate_video_relative_path VARCHAR(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    candidate_video_source_size_bytes BIGINT NOT NULL,
    candidate_video_source_mtime_epoch_ms BIGINT NOT NULL,
    candidate_video_source_mtime_subms_nanos INT NOT NULL DEFAULT 0,
    candidate_video_source_file_key VARCHAR(255) NULL,
    candidate_video_sha256 CHAR(64) NULL,
    candidate_video_duration_seconds BIGINT NULL,

    -- Preallocated mandatory candidate embedded original PUBLIC audio identity
    candidate_original_audio_media_asset_id CHAR(36) NOT NULL,
    candidate_original_audio_version_number INT NULL,
    candidate_original_audio_language VARCHAR(16) NOT NULL,
    candidate_original_audio_label VARCHAR(100) NOT NULL,

    -- Optional preallocated candidate PRIVATE dubbed audio identity
    candidate_dubbed_audio_media_asset_id CHAR(36) NULL,
    candidate_dubbed_audio_version_number INT NULL,
    candidate_dubbed_audio_relative_path VARCHAR(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL,
    candidate_dubbed_audio_source_size_bytes BIGINT NULL,
    candidate_dubbed_audio_source_mtime_epoch_ms BIGINT NULL,
    candidate_dubbed_audio_source_mtime_subms_nanos INT NULL,
    candidate_dubbed_audio_source_file_key VARCHAR(255) NULL,
    candidate_dubbed_audio_sha256 CHAR(64) NULL,
    candidate_dubbed_audio_language VARCHAR(16) NULL,
    candidate_dubbed_audio_label VARCHAR(100) NULL,
    optional_dub_status VARCHAR(20) NOT NULL DEFAULT 'NONE',
    dub_failure_reason VARCHAR(1000) NULL,

    -- Safe explicit Admin cutover options (mandatory PUBLIC audio has no bypass)
    archive_superseded_original_audio TINYINT(1) NOT NULL DEFAULT 1,
    update_duration_on_cutover TINYINT(1) NOT NULL DEFAULT 0,

    -- B4: Preallocated durable Media packaging job identity (zero cross-module FK;
    -- packaging_job_created_at distinguishes reserved UUID vs actually created job)
    packaging_job_id CHAR(36) NOT NULL,
    packaging_job_created_at DATETIME(6) NULL,

    -- Lifecycle state machine + generated active uniqueness discriminator
    status VARCHAR(24) NOT NULL,
    active_candidate_flag TINYINT GENERATED ALWAYS AS (
        CASE
            WHEN status IN ('STAGED', 'PACKAGING', 'READY_FOR_CUTOVER') THEN 1
            ELSE NULL
        END
    ) STORED,
    failure_code VARCHAR(64) NULL,
    failure_reason VARCHAR(1000) NULL,

    -- Audit & timestamps
    initiated_by_principal_id VARCHAR(100) NULL,
    confirmed_by_principal_id VARCHAR(100) NULL,
    cancelled_by_principal_id VARCHAR(100) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    ready_at DATETIME(6) NULL,
    cutover_at DATETIME(6) NULL,
    cancelled_at DATETIME(6) NULL,
    failed_at DATETIME(6) NULL,
    superseded_at DATETIME(6) NULL,
    persistence_version BIGINT NOT NULL DEFAULT 0,

    CONSTRAINT pk_screen_entry_video_replacements
        PRIMARY KEY (id),

    CONSTRAINT fk_screen_vid_repl_entry
        FOREIGN KEY (screen_entry_id)
        REFERENCES screen_entries (id)
        ON UPDATE RESTRICT
        ON DELETE CASCADE,

    CONSTRAINT fk_screen_vid_repl_supersedes
        FOREIGN KEY (supersedes_replacement_id)
        REFERENCES screen_entry_video_replacements (id)
        ON UPDATE RESTRICT
        ON DELETE SET NULL,

    CONSTRAINT uq_screen_vid_repl_entry_idemp
        UNIQUE (screen_entry_id, idempotency_key),

    CONSTRAINT uq_screen_vid_repl_one_active
        UNIQUE (screen_entry_id, active_candidate_flag),

    CONSTRAINT uq_screen_vid_repl_cand_video
        UNIQUE (candidate_video_media_asset_id),

    CONSTRAINT uq_screen_vid_repl_cand_orig_audio
        UNIQUE (candidate_original_audio_media_asset_id),

    CONSTRAINT uq_screen_vid_repl_cand_dub_audio
        UNIQUE (candidate_dubbed_audio_media_asset_id),

    CONSTRAINT uq_screen_vid_repl_packaging_job
        UNIQUE (packaging_job_id),

    CONSTRAINT chk_screen_vid_repl_status
        CHECK (
            status IN (
                'STAGED',
                'PACKAGING',
                'READY_FOR_CUTOVER',
                'CUTOVER_COMMITTED',
                'CANCELLED',
                'FAILED',
                'SUPERSEDED'
            )
        ),

    CONSTRAINT chk_screen_vid_repl_optional_dub_status
        CHECK (optional_dub_status IN ('NONE', 'PENDING', 'READY', 'FAILED')),

    CONSTRAINT chk_screen_vid_repl_generation
        CHECK (candidate_generation >= 1 AND preparation_attempt >= 1),

    CONSTRAINT chk_screen_vid_repl_base_version
        CHECK (base_live_video_version_number >= 1),

    CONSTRAINT chk_screen_vid_repl_video_source_meta
        CHECK (
            candidate_video_relative_path <> ''
            AND candidate_video_source_size_bytes > 0
            AND candidate_video_source_mtime_subms_nanos BETWEEN 0 AND 999999
            AND candidate_original_audio_language <> ''
            AND candidate_original_audio_label <> ''
        ),

    CONSTRAINT chk_screen_vid_repl_distinct_assets
        CHECK (
            base_live_video_media_asset_id <> candidate_video_media_asset_id
            AND base_live_video_media_asset_id <> candidate_original_audio_media_asset_id
            AND candidate_video_media_asset_id <> candidate_original_audio_media_asset_id
            AND (
                candidate_dubbed_audio_media_asset_id IS NULL
                OR (
                    candidate_dubbed_audio_media_asset_id <> base_live_video_media_asset_id
                    AND candidate_dubbed_audio_media_asset_id <> candidate_video_media_asset_id
                    AND candidate_dubbed_audio_media_asset_id <> candidate_original_audio_media_asset_id
                )
            )
        ),

    CONSTRAINT chk_screen_vid_repl_cand_video_ver
        CHECK (
            candidate_video_version_number IS NULL
            OR candidate_video_version_number >= 1
        ),

    CONSTRAINT chk_screen_vid_repl_cand_orig_audio_ver
        CHECK (
            candidate_original_audio_version_number IS NULL
            OR candidate_original_audio_version_number >= 1
        ),

    CONSTRAINT chk_screen_vid_repl_cand_dub_bundle
        CHECK (
            (
                candidate_dubbed_audio_media_asset_id IS NULL
                AND candidate_dubbed_audio_version_number IS NULL
                AND candidate_dubbed_audio_relative_path IS NULL
                AND candidate_dubbed_audio_source_size_bytes IS NULL
                AND candidate_dubbed_audio_source_mtime_epoch_ms IS NULL
                AND candidate_dubbed_audio_source_mtime_subms_nanos IS NULL
                AND candidate_dubbed_audio_source_file_key IS NULL
                AND candidate_dubbed_audio_sha256 IS NULL
                AND candidate_dubbed_audio_language IS NULL
                AND candidate_dubbed_audio_label IS NULL
                AND optional_dub_status = 'NONE'
                AND dub_failure_reason IS NULL
            )
            OR (
                candidate_dubbed_audio_media_asset_id IS NOT NULL
                AND candidate_dubbed_audio_relative_path IS NOT NULL
                AND candidate_dubbed_audio_relative_path <> ''
                AND candidate_dubbed_audio_source_size_bytes IS NOT NULL
                AND candidate_dubbed_audio_source_size_bytes > 0
                AND candidate_dubbed_audio_source_mtime_epoch_ms IS NOT NULL
                AND candidate_dubbed_audio_source_mtime_subms_nanos IS NOT NULL
                AND candidate_dubbed_audio_source_mtime_subms_nanos BETWEEN 0 AND 999999
                AND candidate_dubbed_audio_language IS NOT NULL
                AND candidate_dubbed_audio_language <> ''
                AND candidate_dubbed_audio_label IS NOT NULL
                AND candidate_dubbed_audio_label <> ''
                AND optional_dub_status IN ('PENDING', 'READY', 'FAILED')
                AND (
                    candidate_dubbed_audio_version_number IS NULL
                    OR candidate_dubbed_audio_version_number >= 1
                )
            )
        ),

    CONSTRAINT chk_screen_vid_repl_bound_required_after_staged
        CHECK (
            status IN ('STAGED', 'CANCELLED', 'FAILED', 'SUPERSEDED')
            OR (
                candidate_video_version_number IS NOT NULL
                AND candidate_video_version_number >= 1
                AND candidate_video_sha256 IS NOT NULL
                AND candidate_original_audio_version_number IS NOT NULL
                AND candidate_original_audio_version_number >= 1
                AND (
                    candidate_dubbed_audio_media_asset_id IS NULL
                    OR (
                        candidate_dubbed_audio_version_number IS NOT NULL
                        AND candidate_dubbed_audio_version_number >= 1
                        AND candidate_dubbed_audio_sha256 IS NOT NULL
                    )
                )
            )
        ),

    CONSTRAINT chk_screen_vid_repl_staged_owner
        CHECK (
            status != 'STAGED'
            OR (
                preparation_owner_id IS NOT NULL
                AND preparation_owner_id <> ''
                AND preparation_lease_expires_at IS NOT NULL
            )
        ),

    CONSTRAINT chk_screen_vid_repl_dub_terminal_before_ready
        CHECK (
            status NOT IN ('READY_FOR_CUTOVER', 'CUTOVER_COMMITTED')
            OR optional_dub_status IN ('NONE', 'READY', 'FAILED')
        ),

    CONSTRAINT chk_screen_vid_repl_duration
        CHECK (
            candidate_video_duration_seconds IS NULL
            OR candidate_video_duration_seconds > 0
        ),

    CONSTRAINT chk_screen_vid_repl_flags
        CHECK (
            archive_superseded_original_audio IN (0, 1)
            AND update_duration_on_cutover IN (0, 1)
        ),

    CONSTRAINT chk_screen_vid_repl_ready_timestamp
        CHECK (
            status NOT IN ('READY_FOR_CUTOVER', 'CUTOVER_COMMITTED')
            OR (
                ready_at IS NOT NULL
                AND packaging_job_created_at IS NOT NULL
            )
        ),

    CONSTRAINT chk_screen_vid_repl_cutover_timestamp
        CHECK (
            status != 'CUTOVER_COMMITTED'
            OR (
                cutover_at IS NOT NULL
                AND confirmed_by_principal_id IS NOT NULL
                AND confirmed_by_principal_id <> ''
            )
        ),

    CONSTRAINT chk_screen_vid_repl_cancelled_timestamp
        CHECK (status != 'CANCELLED' OR cancelled_at IS NOT NULL),

    CONSTRAINT chk_screen_vid_repl_failed_timestamp
        CHECK (
            status != 'FAILED'
            OR (
                failed_at IS NOT NULL
                AND failure_code IS NOT NULL
                AND failure_code <> ''
            )
        ),

    CONSTRAINT chk_screen_vid_repl_superseded_timestamp
        CHECK (status != 'SUPERSEDED' OR superseded_at IS NOT NULL),

    CONSTRAINT chk_screen_vid_repl_persistence_version
        CHECK (persistence_version >= 0),

    CONSTRAINT chk_screen_vid_repl_timestamps
        CHECK (updated_at >= created_at)
) ENGINE = InnoDB
  DEFAULT CHARACTER SET = utf8mb4
  COLLATE = utf8mb4_unicode_ci;

CREATE INDEX idx_screen_vid_repl_entry_status_updated
    ON screen_entry_video_replacements (screen_entry_id, status, updated_at DESC);

CREATE INDEX idx_screen_vid_repl_supersedes
    ON screen_entry_video_replacements (supersedes_replacement_id);
