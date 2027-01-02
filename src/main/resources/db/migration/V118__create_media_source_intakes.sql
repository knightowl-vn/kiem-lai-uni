-- ============================================================================
-- V118: Durable Background Source Intake & Resumable Direct Upload Sessions
--       Separates source intake & tus transfer state from packaging jobs
--       while linking cleanly via media_asset_id and packaging_job_id.
-- ============================================================================

CREATE TABLE media_source_intakes (
    id CHAR(36) NOT NULL,
    batch_id CHAR(36) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    actor_principal VARCHAR(120) NOT NULL,
    consumer_module VARCHAR(32) NOT NULL DEFAULT 'SCREEN',
    consumer_title_id CHAR(36) NULL,
    consumer_target_id CHAR(36) NULL,
    consumer_target_label VARCHAR(200) NULL,
    consumer_episode_number INT NULL,
    source_mode VARCHAR(24) NOT NULL,
    target_worker_id VARCHAR(100) NULL,
    target_storage_root_id VARCHAR(64) NOT NULL DEFAULT 'primary-library',
    source_relative_path VARCHAR(500) NULL,
    original_filename VARCHAR(255) NOT NULL,
    declared_size_bytes BIGINT NOT NULL,
    uploaded_offset_bytes BIGINT NOT NULL DEFAULT 0,
    requested_renditions VARCHAR(32) NULL,
    encoding_profile VARCHAR(40) NOT NULL DEFAULT 'efficient-h264-v1',
    confirm_staged_replacement TINYINT(1) NOT NULL DEFAULT 0,
    status VARCHAR(32) NOT NULL,
    expected_content_sha256 CHAR(64) NULL,
    verified_sha256 CHAR(64) NULL,
    probed_duration_seconds DOUBLE NULL,
    probed_width INT NULL,
    probed_height INT NULL,
    probed_video_codec VARCHAR(32) NULL,
    media_asset_id CHAR(36) NULL,
    media_asset_version_id CHAR(36) NULL,
    packaging_job_id CHAR(36) NULL,
    failure_code VARCHAR(64) NULL,
    failure_reason VARCHAR(1000) NULL,
    retry_eligible TINYINT(1) NOT NULL DEFAULT 0,
    attempt_count INT NOT NULL DEFAULT 0,
    lease_generation BIGINT NOT NULL DEFAULT 0,
    lease_owner VARCHAR(100) NULL,
    lease_expires_at DATETIME(6) NULL,
    upload_expires_at DATETIME(6) NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    completed_at DATETIME(6) NULL,
    persistence_version BIGINT NOT NULL DEFAULT 0,

    CONSTRAINT pk_media_source_intakes PRIMARY KEY (id),
    CONSTRAINT uq_media_source_intakes_idempotency UNIQUE (idempotency_key),
    CONSTRAINT chk_media_source_intakes_mode CHECK (source_mode IN ('WORKER_LIBRARY', 'REMOTE_UPLOAD')),
    CONSTRAINT chk_media_source_intakes_status CHECK (
        status IN (
            'REQUEST_ACCEPTED',
            'WAITING_FOR_TRANSFER',
            'RECEIVING_SOURCE',
            'SOURCE_RECEIVED',
            'VALIDATING_SOURCE',
            'SOURCE_VERIFIED',
            'READY_FOR_PACKAGING',
            'PACKAGING_JOB_CREATED',
            'INTAKE_FAILED',
            'CANCELLED'
        )
    ),
    CONSTRAINT chk_media_source_intakes_sizes CHECK (
        declared_size_bytes > 0
        AND uploaded_offset_bytes >= 0
        AND uploaded_offset_bytes <= declared_size_bytes
    ),
    CONSTRAINT chk_media_source_intakes_attempts CHECK (attempt_count >= 0 AND lease_generation >= 0)
)
ENGINE = InnoDB
DEFAULT CHARACTER SET = utf8mb4
COLLATE = utf8mb4_unicode_ci;

CREATE INDEX idx_media_source_intakes_batch
    ON media_source_intakes (batch_id, created_at);

CREATE INDEX idx_media_source_intakes_status_root
    ON media_source_intakes (status, target_storage_root_id, updated_at);

CREATE INDEX idx_media_source_intakes_target
    ON media_source_intakes (consumer_target_id, status);

CREATE INDEX idx_media_source_intakes_title
    ON media_source_intakes (consumer_title_id, created_at);

CREATE INDEX idx_media_source_intakes_packaging_job
    ON media_source_intakes (packaging_job_id);
