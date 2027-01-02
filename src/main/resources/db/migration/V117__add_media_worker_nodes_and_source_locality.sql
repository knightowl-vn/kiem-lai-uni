-- ============================================================================
-- V117: Dedicated Media Worker Identity, Cross-Process Health, Source Locality,
--       Attempt Timing Separation, and Concurrent Episode Uniqueness Guard
-- ============================================================================

-- 1. Persistent Worker identity and bounded operational health/telemetry
CREATE TABLE media_worker_nodes (
    worker_id VARCHAR(100) NOT NULL,
    display_name VARCHAR(120) NOT NULL,
    runtime_role VARCHAR(32) NOT NULL,
    software_version VARCHAR(64) NOT NULL,
    protocol_version INT NOT NULL DEFAULT 1,
    storage_root_id VARCHAR(64) NULL,
    accepting_uploads TINYINT(1) NOT NULL DEFAULT 0,
    active_source_transfers INT NOT NULL DEFAULT 0,
    active_source_validations INT NOT NULL DEFAULT 0,
    active_packaging_jobs INT NOT NULL DEFAULT 0,
    max_packaging_concurrency INT NOT NULL DEFAULT 1,
    source_free_bytes BIGINT NULL,
    source_total_bytes BIGINT NULL,
    scratch_free_bytes BIGINT NULL,
    scratch_total_bytes BIGINT NULL,
    checkpoint_used_bytes BIGINT NULL,
    checkpoint_count INT NOT NULL DEFAULT 0,
    r2_health_state VARCHAR(24) NOT NULL DEFAULT 'UNKNOWN',
    r2_health_reason VARCHAR(500) NULL,
    r2_health_observed_at DATETIME(6) NULL,
    db_health_state VARCHAR(24) NOT NULL DEFAULT 'UNKNOWN',
    ffmpeg_ready TINYINT(1) NOT NULL DEFAULT 0,
    upload_listener_ready TINYINT(1) NOT NULL DEFAULT 0,
    capabilities_json VARCHAR(500) NULL,
    last_heartbeat_at DATETIME(6) NOT NULL,
    started_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,

    CONSTRAINT pk_media_worker_nodes PRIMARY KEY (worker_id),
    CONSTRAINT chk_media_worker_nodes_role CHECK (runtime_role IN ('LOCAL_DEV_INTEGRATED', 'MEDIA_WORKER', 'WEB_ONLY')),
    CONSTRAINT chk_media_worker_nodes_r2 CHECK (r2_health_state IN ('HEALTHY', 'DEGRADED_OPEN', 'UNKNOWN')),
    CONSTRAINT chk_media_worker_nodes_db CHECK (db_health_state IN ('HEALTHY', 'DEGRADED', 'UNKNOWN')),
    CONSTRAINT chk_media_worker_nodes_counts CHECK (
        active_source_transfers >= 0
        AND active_source_validations >= 0
        AND active_packaging_jobs >= 0
        AND max_packaging_concurrency >= 1
        AND checkpoint_count >= 0
    )
)
ENGINE = InnoDB
DEFAULT CHARACTER SET = utf8mb4
COLLATE = utf8mb4_unicode_ci;

CREATE INDEX idx_media_worker_nodes_heartbeat
    ON media_worker_nodes (last_heartbeat_at);

-- 2. Logical source storage root affinity on media_asset_versions (NULL = legacy 'primary-library')
ALTER TABLE media_asset_versions
    ADD COLUMN source_storage_root_id VARCHAR(64) NULL AFTER storage_key;

-- 3. Logical storage root affinity + explicit active attempt start timestamp on packaging jobs
ALTER TABLE media_video_packaging_jobs
    ADD COLUMN target_storage_root_id VARCHAR(64) NULL AFTER packaging_mode,
    ADD COLUMN attempt_started_at DATETIME(6) NULL AFTER heartbeat_at;

CREATE INDEX idx_mvp_jobs_mode_status_root
    ON media_video_packaging_jobs (packaging_mode, status, target_storage_root_id, next_attempt_at);

-- 4. Multi-JVM concurrent Admin episode creation uniqueness guard on active EPISODE entries
--    Preserves FEATURE, SPECIAL, TRAILER, and ARCHIVED entries (which evaluate to NULL).
ALTER TABLE screen_entries
    ADD COLUMN active_episode_number INT
        GENERATED ALWAYS AS (
            CASE WHEN type = 'EPISODE' AND status <> 'ARCHIVED' THEN number ELSE NULL END
        ) STORED;

CREATE UNIQUE INDEX uq_screen_entries_active_episode_number
    ON screen_entries (title_id, active_episode_number);
