-- ============================================================================
-- V102: Durable Screen Track Visibility Transition & Idempotency Journal
-- Additive schema only; V101 and earlier migrations remain unmodified.
-- Requires explicit owner migration execution against target MySQL 8.x instance.
-- ============================================================================

CREATE TABLE screen_track_visibility_transitions (
    transition_id CHAR(36) NOT NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    title_id CHAR(36) NOT NULL,
    entry_id CHAR(36) NOT NULL,
    track_id CHAR(36) NOT NULL,
    audio_media_asset_id CHAR(36) NOT NULL,
    source_version_number INT NOT NULL,
    requested_access_mode VARCHAR(16) NOT NULL,
    phase VARCHAR(24) NOT NULL,
    active_inflight_flag TINYINT GENERATED ALWAYS AS (
        CASE
            WHEN phase IN ('STAGED_COPY', 'SCREEN_COMMITTED') THEN 1
            ELSE NULL
        END
    ) STORED,
    source_package_id CHAR(36) NULL,
    target_package_uuid CHAR(36) NULL,
    target_base_prefix VARCHAR(500) NULL,
    error_code VARCHAR(64) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    persistence_version BIGINT NOT NULL DEFAULT 0,

    CONSTRAINT pk_screen_track_vis_trans PRIMARY KEY (transition_id),
    CONSTRAINT fk_screen_track_vis_trans_entry FOREIGN KEY (entry_id)
        REFERENCES screen_entries (id) ON UPDATE RESTRICT ON DELETE CASCADE,
    CONSTRAINT fk_screen_track_vis_trans_track FOREIGN KEY (track_id)
        REFERENCES screen_entry_audio_tracks (id) ON UPDATE RESTRICT ON DELETE CASCADE,
    CONSTRAINT uq_screen_track_vis_trans_idemp UNIQUE (idempotency_key),
    CONSTRAINT uq_screen_track_vis_trans_one_inflight UNIQUE (track_id, active_inflight_flag),
    CONSTRAINT chk_screen_track_vis_trans_ver CHECK (source_version_number >= 1),
    CONSTRAINT chk_screen_track_vis_trans_mode CHECK (requested_access_mode IN ('PUBLIC', 'PRIVATE')),
    CONSTRAINT chk_screen_track_vis_trans_phase CHECK (phase IN ('STAGED_COPY', 'SCREEN_COMMITTED', 'COMPLETED', 'BLOCKED')),
    CONSTRAINT chk_screen_track_vis_trans_persistence CHECK (persistence_version >= 0),
    CONSTRAINT chk_screen_track_vis_trans_timestamps CHECK (updated_at >= created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_screen_track_vis_trans_track_phase
    ON screen_track_visibility_transitions (track_id, phase, updated_at);
