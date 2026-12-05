-- ============================================================================
-- V101: Screen Multi-Audio & WebVTT Subtitle Tracks + Typed Media HLS Track Packages
-- Additive schema only; V100 and earlier applied migrations remain unmodified.
-- Requires explicit owner migration execution against target MySQL 8.x instance.
-- ============================================================================

CREATE TABLE screen_entry_audio_tracks (
    id CHAR(36) NOT NULL,
    screen_entry_id CHAR(36) NOT NULL,
    audio_media_asset_id CHAR(36) NOT NULL,
    track_kind VARCHAR(20) NOT NULL,
    language_code VARCHAR(16) NOT NULL,
    display_label VARCHAR(100) NOT NULL,
    access_mode VARCHAR(16) NOT NULL,
    publication_status VARCHAR(20) NOT NULL,
    is_default TINYINT(1) NOT NULL DEFAULT 0,
    default_public_flag TINYINT GENERATED ALWAYS AS (
        CASE
            WHEN is_default = 1 AND publication_status = 'PUBLISHED' AND access_mode = 'PUBLIC' THEN 1
            ELSE NULL
        END
    ) STORED,
    display_order INT NOT NULL DEFAULT 0,
    revocation_epoch BIGINT NOT NULL DEFAULT 1,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    persistence_version BIGINT NOT NULL DEFAULT 0,

    CONSTRAINT pk_screen_entry_audio_tracks PRIMARY KEY (id),
    CONSTRAINT fk_screen_audio_track_entry FOREIGN KEY (screen_entry_id)
        REFERENCES screen_entries (id) ON UPDATE RESTRICT ON DELETE CASCADE,
    CONSTRAINT uq_screen_audio_track_entry_asset UNIQUE (screen_entry_id, audio_media_asset_id),
    CONSTRAINT uq_screen_audio_track_one_default_public UNIQUE (screen_entry_id, default_public_flag),
    CONSTRAINT chk_screen_audio_track_kind CHECK (track_kind IN ('ORIGINAL', 'VOICE_OVER', 'DUBBED')),
    CONSTRAINT chk_screen_audio_track_access CHECK (access_mode IN ('PUBLIC', 'PRIVATE')),
    CONSTRAINT chk_screen_audio_track_pub CHECK (publication_status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
    CONSTRAINT chk_screen_audio_track_default CHECK (is_default IN (0, 1)),
    CONSTRAINT chk_screen_audio_track_revocation CHECK (revocation_epoch >= 1),
    CONSTRAINT chk_screen_audio_track_persistence CHECK (persistence_version >= 0),
    CONSTRAINT chk_screen_audio_track_timestamps CHECK (updated_at >= created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_screen_audio_track_entry_pub_order
    ON screen_entry_audio_tracks (screen_entry_id, publication_status, display_order, created_at);

CREATE TABLE screen_entry_subtitles (
    id CHAR(36) NOT NULL,
    screen_entry_id CHAR(36) NOT NULL,
    subtitle_media_asset_id CHAR(36) NOT NULL,
    language_code VARCHAR(16) NOT NULL,
    display_label VARCHAR(100) NOT NULL,
    format VARCHAR(16) NOT NULL DEFAULT 'WEBVTT',
    access_mode VARCHAR(16) NOT NULL DEFAULT 'PUBLIC',
    publication_status VARCHAR(20) NOT NULL,
    is_default TINYINT(1) NOT NULL DEFAULT 0,
    display_order INT NOT NULL DEFAULT 0,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    persistence_version BIGINT NOT NULL DEFAULT 0,

    CONSTRAINT pk_screen_entry_subtitles PRIMARY KEY (id),
    CONSTRAINT fk_screen_subtitle_entry FOREIGN KEY (screen_entry_id)
        REFERENCES screen_entries (id) ON UPDATE RESTRICT ON DELETE CASCADE,
    CONSTRAINT uq_screen_subtitle_entry_asset UNIQUE (screen_entry_id, subtitle_media_asset_id),
    CONSTRAINT chk_screen_subtitle_format CHECK (format = 'WEBVTT'),
    CONSTRAINT chk_screen_subtitle_access CHECK (access_mode IN ('PUBLIC', 'PRIVATE')),
    CONSTRAINT chk_screen_subtitle_pub CHECK (publication_status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),
    CONSTRAINT chk_screen_subtitle_default CHECK (is_default IN (0, 1)),
    CONSTRAINT chk_screen_subtitle_persistence CHECK (persistence_version >= 0),
    CONSTRAINT chk_screen_subtitle_timestamps CHECK (updated_at >= created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_screen_subtitle_entry_pub_order
    ON screen_entry_subtitles (screen_entry_id, publication_status, display_order, created_at);

CREATE TABLE media_hls_track_packages (
    id CHAR(36) NOT NULL,
    asset_id CHAR(36) NOT NULL,
    source_version_id CHAR(36) NOT NULL,
    source_version_number INT NOT NULL,
    package_uuid CHAR(36) NOT NULL,
    package_mode VARCHAR(20) NOT NULL,
    storage_destination VARCHAR(20) NOT NULL,
    storage_provider_id VARCHAR(50) NOT NULL,
    storage_bucket_name VARCHAR(100) NOT NULL,
    base_prefix VARCHAR(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    entry_manifest_key VARCHAR(500) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL,
    entry_manifest_sha256 CHAR(64) NULL,
    target_video_package_id CHAR(36) NULL,
    segment_duration_seconds INT NOT NULL,
    duration_seconds DOUBLE NULL,
    sample_rate_hz INT NULL,
    channels INT NULL,
    renditions_json VARCHAR(2000) NULL,
    artifacts_manifest_json MEDIUMTEXT NULL,
    total_size_bytes BIGINT NULL,
    object_count INT NULL,
    status VARCHAR(20) NOT NULL,
    active_ready_dest_flag TINYINT GENERATED ALWAYS AS (
        CASE WHEN status = 'READY' THEN 1 ELSE NULL END
    ) STORED,
    failure_reason VARCHAR(1000) NULL,
    created_at DATETIME(6) NOT NULL,
    verified_at DATETIME(6) NULL,
    ready_at DATETIME(6) NULL,
    superseded_at DATETIME(6) NULL,
    purge_after DATETIME(6) NULL,
    updated_at DATETIME(6) NOT NULL,
    persistence_version BIGINT NOT NULL DEFAULT 0,

    CONSTRAINT pk_media_hls_track_packages PRIMARY KEY (id),
    CONSTRAINT fk_hls_track_pkg_asset FOREIGN KEY (asset_id)
        REFERENCES media_assets (id) ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT fk_hls_track_pkg_version_triplet FOREIGN KEY (source_version_id, asset_id, source_version_number)
        REFERENCES media_asset_versions (id, asset_id, version_number) ON UPDATE RESTRICT ON DELETE RESTRICT,
    CONSTRAINT uq_hls_track_pkg_uuid UNIQUE (package_uuid),
    CONSTRAINT uq_hls_track_pkg_prefix UNIQUE (storage_destination, storage_bucket_name, base_prefix),
    CONSTRAINT uq_hls_track_pkg_one_ready UNIQUE (source_version_id, package_mode, storage_destination, active_ready_dest_flag),
    CONSTRAINT chk_hls_track_pkg_mode CHECK (package_mode IN ('VIDEO_ONLY', 'AUDIO_ONLY')),
    CONSTRAINT chk_hls_track_pkg_dest CHECK (storage_destination IN ('PUBLIC_HLS', 'PRIVATE_HLS')),
    CONSTRAINT chk_hls_track_pkg_status CHECK (status IN ('PROCESSING', 'READY', 'FAILED', 'ABANDONED', 'SUPERSEDED', 'PURGING', 'PURGED')),
    CONSTRAINT chk_hls_track_pkg_seg_dur CHECK (segment_duration_seconds BETWEEN 2 AND 10),
    CONSTRAINT chk_hls_track_pkg_bucket CHECK (storage_bucket_name != ''),
    CONSTRAINT chk_hls_track_pkg_ready_evidence CHECK (
        status != 'READY'
        OR (
            verified_at IS NOT NULL
            AND ready_at IS NOT NULL
            AND entry_manifest_sha256 IS NOT NULL
            AND total_size_bytes > 0
            AND object_count >= 3
        )
    ),
    CONSTRAINT chk_hls_track_pkg_persistence CHECK (persistence_version >= 0),
    CONSTRAINT chk_hls_track_pkg_updated_at CHECK (updated_at >= created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_hls_track_pkg_asset_mode_status
    ON media_hls_track_packages (asset_id, package_mode, status);

CREATE TABLE media_hls_track_revocation_outbox (
    event_id CHAR(36) NOT NULL,
    idempotency_key VARCHAR(160) NOT NULL,
    scope_type VARCHAR(24) NOT NULL,
    scope_key VARCHAR(160) NOT NULL,
    scope_sequence BIGINT NOT NULL,
    revoked_before_epoch BIGINT NOT NULL,
    status VARCHAR(20) NOT NULL,
    attempt_count INT NOT NULL DEFAULT 0,
    next_attempt_at DATETIME(6) NOT NULL,
    acknowledged_at DATETIME(6) NULL,
    last_error VARCHAR(1000) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    persistence_version BIGINT NOT NULL DEFAULT 0,

    CONSTRAINT pk_media_hls_track_rev_outbox PRIMARY KEY (event_id),
    CONSTRAINT uq_hls_track_rev_idemp UNIQUE (idempotency_key),
    CONSTRAINT uq_hls_track_rev_scope_seq UNIQUE (scope_key, scope_sequence),
    CONSTRAINT chk_hls_track_rev_scope CHECK (scope_type IN ('TRACK', 'AUDIO_PACKAGE', 'VIDEO_PACKAGE', 'ENTRY', 'TITLE')),
    CONSTRAINT chk_hls_track_rev_status CHECK (status IN ('PENDING', 'ACKNOWLEDGED', 'FAILED')),
    CONSTRAINT chk_hls_track_rev_seq CHECK (scope_sequence >= 1 AND revoked_before_epoch >= 1),
    CONSTRAINT chk_hls_track_rev_attempts CHECK (attempt_count >= 0 AND persistence_version >= 0),
    CONSTRAINT chk_hls_track_rev_timestamps CHECK (updated_at >= created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE INDEX idx_hls_track_rev_dispatch
    ON media_hls_track_revocation_outbox (status, next_attempt_at, created_at);
