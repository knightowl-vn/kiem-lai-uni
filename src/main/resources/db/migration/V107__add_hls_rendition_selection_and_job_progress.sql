-- ============================================================================
-- V107__add_hls_rendition_selection_and_job_progress.sql
-- ============================================================================
-- MS08 CP06-A — Additive Durable Rendition Selection and Job Progress Contract:
--   1. Adds nullable `requested_renditions`, `progress_phase`, `progress_percent`,
--      and `progress_json` to `media_video_packaging_jobs`.
--   2. Adds nullable `requested_renditions` to `screen_entry_video_replacements`.
--   3. Enforces exact 7-value binary/case-sensitive canonical descending CSV
--      membership (`2160p,1080p,720p`) via utf8mb4_0900_bin CHECK constraints.
--   4. Enforces `progress_percent IS NULL OR progress_percent <= 100` (TINYINT
--      UNSIGNED; NULL means unavailable/unmeasurable, never fabricated 0).
--   5. Enforces bounded progress phase enum membership on `progress_phase`.
--
-- Hard Safety Invariants:
--   - Strictly additive nullable columns only; zero data rewrite.
--   - V1..V106 remain byte-for-byte untouched.
--   - Zero DROP TABLE / DROP COLUMN / TRUNCATE / cross-module foreign keys.
--   - Historical rows keep NULL `requested_renditions` (legacy auto-ladder).
-- ============================================================================

ALTER TABLE media_video_packaging_jobs
    ADD COLUMN requested_renditions VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL AFTER packaging_mode,
    ADD COLUMN progress_phase VARCHAR(32) NULL AFTER heartbeat_at,
    ADD COLUMN progress_percent TINYINT UNSIGNED NULL AFTER progress_phase,
    ADD COLUMN progress_json VARCHAR(1500) NULL AFTER progress_percent,
    ADD CONSTRAINT chk_hls_job_requested_renditions_v107
        CHECK (
            requested_renditions IS NULL
            OR requested_renditions IN (
                '2160p',
                '1080p',
                '720p',
                '2160p,1080p',
                '2160p,720p',
                '1080p,720p',
                '2160p,1080p,720p'
            )
        ),
    ADD CONSTRAINT chk_hls_job_progress_phase_v107
        CHECK (
            progress_phase IS NULL
            OR progress_phase IN (
                'QUEUED',
                'PROBING_SOURCE',
                'ENCODING_VIDEO',
                'UPLOADING_VIDEO',
                'VERIFYING_VIDEO',
                'PROCESSING_AUDIO',
                'FINALIZING',
                'COMPLETED',
                'FAILED',
                'CANCELLED'
            )
        ),
    ADD CONSTRAINT chk_hls_job_progress_percent_v107
        CHECK (
            progress_percent IS NULL
            OR progress_percent <= 100
        );

ALTER TABLE screen_entry_video_replacements
    ADD COLUMN requested_renditions VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NULL AFTER candidate_video_duration_seconds,
    ADD CONSTRAINT chk_screen_vid_repl_requested_renditions_v107
        CHECK (
            requested_renditions IS NULL
            OR requested_renditions IN (
                '2160p',
                '1080p',
                '720p',
                '2160p,1080p',
                '2160p,720p',
                '1080p,720p',
                '2160p,1080p,720p'
            )
        );
