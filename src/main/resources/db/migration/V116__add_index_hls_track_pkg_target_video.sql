-- V116 (AUD-FIN-05): Add composite covering index for target_video_package_id lookups
-- used by atomic incremental activation (READY AUDIO_ONLY rebinding) and abandoned
-- staged audio candidate cleanup (PROCESSING AUDIO_ONLY targeting abandoned video).
-- Strictly additive; does not alter any existing table columns or V1..V115 migrations.
ALTER TABLE media_hls_track_packages
    ADD INDEX idx_hls_track_pkg_target_video (target_video_package_id, package_mode, status);
