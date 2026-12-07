-- =========================================================
-- V105__add_packaging_mode_to_media_video_packaging_jobs.sql
--
-- Additive persisted packaging-mode discriminator for media_video_packaging_jobs
-- (MS08-HLS-HYBRID-RUNTIME-INTEGRATION01-CORRECTIVE01 / RI-02).
-- Prevents cross-process, restart, retry, and rollback mixing between LEGACY
-- and HYBRID workers while preserving V100 uq_hls_job_one_active across modes.
-- Existing rows default to 'LEGACY'.
-- =========================================================

ALTER TABLE media_video_packaging_jobs
    ADD COLUMN packaging_mode VARCHAR(20) NOT NULL DEFAULT 'LEGACY',
    ADD CONSTRAINT chk_hls_job_packaging_mode
        CHECK (packaging_mode IN ('LEGACY', 'HYBRID'));

CREATE INDEX idx_hls_job_mode_claimable
    ON media_video_packaging_jobs (packaging_mode, status, next_attempt_at, lease_expires_at, created_at);
