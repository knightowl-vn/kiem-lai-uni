-- ============================================================================
-- V114__add_incremental_hls_job_intent_and_audio_binding_history.sql
-- ============================================================================
-- MS08-VIDEO-OPTIMIZATION04B — Incremental HLS Rendition Publication,
-- Durable Job Intent, Storage Layout Discrimination, and Rollback-Safe
-- Audio Binding History:
--   1. Extends `media_video_packaging_jobs` with strictly additive nullable
--      columns (`job_intent`, `expected_active_video_package_id`,
--      `expected_active_video_package_version`, `incremental_intent_json`,
--      `request_idempotency_key`) plus unique `(source_version_id,
--      request_idempotency_key)` fencing (multiple NULLs permitted in MySQL).
--   2. Extends `media_hls_track_packages` with nullable `storage_layout`
--      discriminating `EXCLUSIVE_PACKAGE_PREFIX` (legacy) from
--      `SHARED_IMMUTABLE_RENDITIONS` (04B immutable rendition references).
--   3. Creates `media_hls_audio_binding_history` recording transactional
--      AUDIO_ONLY target-video rebinding and rollback restorations.
--
-- Hard Safety Invariants:
--   - Strictly additive schema only; V1..V113 remain byte-for-byte untouched.
--   - Zero backfill, zero data rewrite, zero DROP TABLE / DROP COLUMN / TRUNCATE.
--   - Zero cross-module foreign keys (pure Media bounded context).
--   - Historical rows keep NULL in new nullable columns (interpreted safely as
--     INITIAL_OR_FULL and EXCLUSIVE_PACKAGE_PREFIX at runtime).
-- ============================================================================

ALTER TABLE media_video_packaging_jobs
    ADD COLUMN job_intent VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL AFTER effective_x264_preset,
    ADD COLUMN expected_active_video_package_id CHAR(36) NULL AFTER job_intent,
    ADD COLUMN expected_active_video_package_version BIGINT NULL AFTER expected_active_video_package_id,
    ADD COLUMN incremental_intent_json VARCHAR(2000) NULL AFTER expected_active_video_package_version,
    ADD COLUMN request_idempotency_key VARCHAR(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL AFTER incremental_intent_json,
    ADD CONSTRAINT uq_hls_job_source_idemp_v114 UNIQUE (source_version_id, request_idempotency_key),
    ADD CONSTRAINT chk_hls_job_intent_v114
        CHECK (
            job_intent IS NULL
            OR job_intent IN (
                'INITIAL_OR_FULL',
                'INCREMENTAL_ADD_RENDITIONS',
                'EXPLICIT_DELIVERY_RECOVERY'
            )
        ),
    ADD CONSTRAINT chk_hls_job_expected_pkg_ver_v114
        CHECK (
            expected_active_video_package_version IS NULL
            OR expected_active_video_package_version >= 0
        ),
    ADD CONSTRAINT chk_hls_job_idemp_key_v114
        CHECK (
            request_idempotency_key IS NULL
            OR TRIM(request_idempotency_key) <> ''
        );

ALTER TABLE media_hls_track_packages
    ADD COLUMN storage_layout VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL AFTER effective_x264_preset,
    ADD CONSTRAINT chk_hls_track_pkg_storage_layout_v114
        CHECK (
            storage_layout IS NULL
            OR storage_layout IN (
                'EXCLUSIVE_PACKAGE_PREFIX',
                'SHARED_IMMUTABLE_RENDITIONS'
            )
        );

CREATE TABLE media_hls_audio_binding_history (
    id CHAR(36) NOT NULL,
    audio_package_id CHAR(36) NOT NULL,
    from_video_package_id CHAR(36) NOT NULL,
    to_video_package_id CHAR(36) NOT NULL,
    transition_type VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    job_id CHAR(36) NULL,
    transitioned_at DATETIME(6) NOT NULL,

    CONSTRAINT pk_media_hls_audio_binding_history PRIMARY KEY (id),
    CONSTRAINT fk_hls_aud_bind_hist_audio FOREIGN KEY (audio_package_id)
        REFERENCES media_hls_track_packages (id) ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT fk_hls_aud_bind_hist_from FOREIGN KEY (from_video_package_id)
        REFERENCES media_hls_track_packages (id) ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT fk_hls_aud_bind_hist_to FOREIGN KEY (to_video_package_id)
        REFERENCES media_hls_track_packages (id) ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT chk_hls_aud_bind_hist_diff_pkg CHECK (from_video_package_id <> to_video_package_id),
    CONSTRAINT chk_hls_aud_bind_hist_type CHECK (
        transition_type IN ('INCREMENTAL_ACTIVATION', 'ROLLBACK_RESTORE')
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_hls_aud_bind_hist_to
    ON media_hls_audio_binding_history (to_video_package_id, transitioned_at);

CREATE INDEX idx_hls_aud_bind_hist_audio
    ON media_hls_audio_binding_history (audio_package_id, transitioned_at);
