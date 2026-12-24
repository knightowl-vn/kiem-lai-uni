-- ============================================================================
-- V112__add_hls_encoding_profile_metadata.sql
-- ============================================================================
-- MS08-VIDEO-OPTIMIZATION03 (incl. ACCEPTANCE-FIX01) — Additive Deterministic
-- Encoding Profile & Effective Settings Metadata:
--   1. Adds nullable `encoding_profile`, `effective_segment_duration_seconds`,
--      and `effective_x264_preset` to `media_video_packaging_jobs` so queued
--      jobs, retries, and worker restarts execute with deterministic encoding
--      configuration even if mutable global config changes later.
--   2. Adds nullable `encoding_profile` and `effective_x264_preset` to
--      `media_hls_track_packages` for profile-aware package reuse, authoritative
--      candidate publication validation, and future OPTIMIZATION04 provenance.
--   3. Enforces closed, case-sensitive validated profile identifiers
--      ('compat-h264-v1', 'efficient-h264-v1'), closed x264 preset membership,
--      efficient-profile immutable 'slow' preset invariant, and segment duration
--      bounds (2..10s) aligned with V100/V101 via utf8mb4_0900_bin CHECKs.
--
-- Hard Safety Invariants:
--   - Strictly additive nullable columns only; zero data rewrite or backfill.
--   - V1..V111 remain byte-for-byte untouched.
--   - Zero DROP TABLE / DROP COLUMN / TRUNCATE / cross-module foreign keys.
--   - Historical rows keep NULL metadata (never fabricated provenance); runtime
--     treats NULL as legacy compatibility behavior.
-- ============================================================================

ALTER TABLE media_video_packaging_jobs
    ADD COLUMN encoding_profile VARCHAR(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL AFTER requested_renditions,
    ADD COLUMN effective_segment_duration_seconds INT NULL AFTER encoding_profile,
    ADD COLUMN effective_x264_preset VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL AFTER effective_segment_duration_seconds,
    ADD CONSTRAINT chk_hls_job_encoding_profile_v112
        CHECK (
            encoding_profile IS NULL
            OR encoding_profile IN ('compat-h264-v1', 'efficient-h264-v1')
        ),
    ADD CONSTRAINT chk_hls_job_effective_seg_dur_v112
        CHECK (
            effective_segment_duration_seconds IS NULL
            OR (effective_segment_duration_seconds BETWEEN 2 AND 10)
        ),
    ADD CONSTRAINT chk_hls_job_effective_x264_preset_v112
        CHECK (
            effective_x264_preset IS NULL
            OR effective_x264_preset IN (
                'ultrafast', 'superfast', 'veryfast', 'faster', 'fast', 'medium', 'slow'
            )
        ),
    ADD CONSTRAINT chk_hls_job_efficient_preset_immutable_v112
        CHECK (
            encoding_profile IS NULL
            OR encoding_profile <> 'efficient-h264-v1'
            OR effective_x264_preset IS NULL
            OR effective_x264_preset = 'slow'
        );

ALTER TABLE media_hls_track_packages
    ADD COLUMN encoding_profile VARCHAR(40) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL AFTER segment_duration_seconds,
    ADD COLUMN effective_x264_preset VARCHAR(16) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL AFTER encoding_profile,
    ADD CONSTRAINT chk_hls_track_pkg_encoding_profile_v112
        CHECK (
            encoding_profile IS NULL
            OR encoding_profile IN ('compat-h264-v1', 'efficient-h264-v1')
        ),
    ADD CONSTRAINT chk_hls_track_pkg_effective_x264_preset_v112
        CHECK (
            effective_x264_preset IS NULL
            OR effective_x264_preset IN (
                'ultrafast', 'superfast', 'veryfast', 'faster', 'fast', 'medium', 'slow'
            )
        ),
    ADD CONSTRAINT chk_hls_track_pkg_efficient_preset_immutable_v112
        CHECK (
            encoding_profile IS NULL
            OR encoding_profile <> 'efficient-h264-v1'
            OR effective_x264_preset IS NULL
            OR effective_x264_preset = 'slow'
        );
