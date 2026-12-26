-- V115: Decouple canonical HYBRID HLS packaging jobs from legacy media_video_hls_packages tracking rows.
-- Relaxes chk_hls_job_leased_fields so LEASED jobs no longer require a non-null current_package_id,
-- while preserving strict lease_owner + lease_expires_at fencing and fk_hls_job_current_pkg for historical rows.

ALTER TABLE media_video_packaging_jobs
    DROP CHECK chk_hls_job_leased_fields,
    ADD CONSTRAINT chk_hls_job_leased_fields_v115
        CHECK (
            status != 'LEASED'
            OR (
                lease_owner IS NOT NULL
                AND lease_expires_at IS NOT NULL
            )
        );
